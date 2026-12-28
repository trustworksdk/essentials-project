/*
 * Copyright 2021-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dk.trustworks.essentials.examples.webshop.fulfilment.workflow

import dk.trustworks.essentials.components.workflows.WorkflowType
import dk.trustworks.essentials.components.workflows.dsl.StepContext
import dk.trustworks.essentials.components.workflows.dsl.StepWorkflow

/** How many times the workflow asks the gateway about an unanswered capture before it gives up and fails. */
private const val MAX_RE_ASKS = 20

/**
 * One order, from placement to dispatch, as one durable workflow: the same flow that `HoldFundsOnOrderPlacedPolicy`,
 * `CaptureFundsWhenPackagedPolicy` and `CaptureReconciler` implement between them in the event-processor version.
 *
 * Read [run] top to bottom - it is the business flow. Each step is one named activity
 * ([OrderFulfilmentActivities]); the gateway calls, the commands, the idempotency key and the retries all live
 * there. The human steps and the webhook reach this workflow as signals ([OrderFulfilmentSignals]), translated from
 * the events the existing deciders record, so both versions record the same events and feed the same views.
 *
 * The engine re-runs [run] from the top on every transition; a step whose result is in the history returns it
 * at once, so only the code between steps must be deterministic.
 */
class OrderFulfilment : StepWorkflow<FulfilOrder, FulfilmentOutcome>() {

    override fun type(): WorkflowType = WorkflowType.of("OrderFulfilment", 1)

    @Suppress("ReturnCount") // each return is one outcome of the order, given at the step of the business flow that decides it
    override fun run(order: FulfilOrder, ctx: StepContext): FulfilmentOutcome {
        val payment = ctx.step("look-up-payment", LookUpPaymentTerms(order.orderId), PaymentTerms::class.java)

        // 1. Reserve the money when the order is placed - card orders only; an invoice needs no hold
        if (payment.byCard) {
            val hold = ctx.step("place-hold", PlaceHold(order.orderId, payment.total), HoldAnswer::class.java)
            if (!hold.authorized) {
                return FulfilmentOutcome.HOLD_DECLINED  // a person cancels the order from the shop page
            }
        }

        // 2. Wait for the warehouse: the order is packed, or a person cancels it first
        val decision = ctx.awaitSignal("warehouse", WarehouseDecision::class.java)
        if (decision is WarehouseDecision.Cancelled) {
            return FulfilmentOutcome.CANCELLED
        }

        // 3. Take the money now the parcel is packed: record the request first, then ask the gateway
        if (payment.byCard) {
            ctx.step("record-capture-request", RecordCaptureRequest(order.orderId, payment.total), Done::class.java)
            ctx.step("request-capture", RequestCapture(order.orderId, payment.total), Done::class.java)

            // 4. Wait for the gateway's answer; when none arrives in time, ask the gateway and wait again
            if (awaitCaptureOutcome(order, payment, ctx) is CaptureSettled.Failed) {
                return FulfilmentOutcome.CAPTURE_FAILED  // the parcel stays on the bench; nothing to undo
            }
        }

        // 5. The parcel leaves
        ctx.awaitSignal("shipped", Shipped::class.java)
        return FulfilmentOutcome.SHIPPED
    }

    private fun awaitCaptureOutcome(order: FulfilOrder, payment: PaymentTerms, ctx: StepContext): CaptureSettled {
        for (round in 1..MAX_RE_ASKS) {
            val outcome = ctx.awaitSignal("capture-outcome-$round", CaptureSettled::class.java, order.reAskCaptureAfter)
            if (outcome.isPresent) {
                return outcome.get()
            }
            ctx.step("ask-gateway-$round", AskGatewayAboutCapture(order.orderId, payment.total), Done::class.java)
        }
        throw ctx.failAndCompensate("No capture outcome for order '${order.orderId}' after $MAX_RE_ASKS re-asks")
    }
}
