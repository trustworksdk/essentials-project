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

import dk.trustworks.essentials.components.workflows.activity.Activity
import dk.trustworks.essentials.components.workflows.activity.ActivityContext
import dk.trustworks.essentials.components.workflows.activity.WorkflowActivity
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.CaptureState
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.HoldResult
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.PaymentGateway
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.payment.use_cases.place_hold_on_credit_card.PlaceHoldOnCreditCard
import dk.trustworks.essentials.examples.webshop.payment.use_cases.record_capture_outcome.RecordCaptureOutcome
import dk.trustworks.essentials.examples.webshop.payment.use_cases.request_funds_capture.RequestFundsCapture
import dk.trustworks.essentials.examples.webshop.sales.types.PaymentMethod
import dk.trustworks.essentials.examples.webshop.sales.views.order_summary.OrderSummaryViewRepository
import dk.trustworks.essentials.reactive.command.CommandBus
import dk.trustworks.essentials.examples.webshop.config.WorkflowOrderFlow
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Component

/*
 * The activities of OrderFulfilment: every side effect of the flow, one class per step kind.
 *
 * Each one does what the matching part of the event-processor version does, through the same gateway port and the
 * same commands, so the same deciders record the same events. None is `transactional`: they run outside the
 * engine's transaction with no unit of work and no connection held - which is what `UnitOfWorkMode.NONE` buys the
 * capture policy, here by default. A command sent from an activity commits in its own unit of work.
 *
 * The gateway is injected `@Lazy`: the engine's registry creates every activity while the context starts, before
 * the web server has a port, and the simulated gateway resolves its webhook URL from `local.server.port` when it is
 * created. Created that early it would call back on port 0 and every webhook would be lost.
 *
 * An activity may run more than once (a crash after its effect and before its result was recorded, a retry after
 * an exception). Each one is therefore safe to repeat, for the same reasons the policies are: the deciders ignore
 * a fact they already hold, and the gateway recognises a capture by its derived idempotency key.
 */

private val logger = LoggerFactory.getLogger(OrderFulfilment::class.java)

/**
 * The order's total and payment method. `OrderPlaced` carries neither (see the module's CLAUDE.md), so this reads
 * the order summary view, which projects both; until it has caught up with the placement the attempt fails and the
 * engine retries it (1 s, doubling). Its answer is recorded in the history, so the view is read once, not on every
 * re-run - the event-processor version keeps its own state row for the same three facts instead.
 */
@Component
@WorkflowOrderFlow
@WorkflowActivity("Webshop.LookUpPaymentTerms")
class LookUpPaymentTermsActivity(private val orderSummaries: OrderSummaryViewRepository) :
    Activity<LookUpPaymentTerms, PaymentTerms> {

    override fun execute(request: LookUpPaymentTerms, ctx: ActivityContext): PaymentTerms {
        val summary = orderSummaries.findById(request.orderId.toString()).orElse(null)
        val total = summary?.total
        val method = summary?.paymentMethod
        if (summary == null || !summary.placed || total == null || method == null) {
            throw OrderNotProjectedYetException(request)
        }
        return PaymentTerms(total, method == PaymentMethod.CREDIT_CARD.name)
    }
}

/** A plain `RuntimeException`: the view catches up in a moment, so the engine retries it. */
class OrderNotProjectedYetException(request: LookUpPaymentTerms) :
    RuntimeException("The order summary of '${request.orderId}' has not caught up with its placement yet")

/** Synchronous authorization, then `PlaceHoldOnCreditCard` carrying the answer - as `HoldFundsOnOrderPlacedPolicy` does. */
@Component
@WorkflowOrderFlow
@WorkflowActivity("Webshop.PlaceHold")
class PlaceHoldActivity(@param:Lazy private val paymentGateway: PaymentGateway, private val commandBus: CommandBus) :
    Activity<PlaceHold, HoldAnswer> {

    override fun execute(request: PlaceHold, ctx: ActivityContext): HoldAnswer {
        val command = when (val result = paymentGateway.placeHold(request.orderId, request.amount)) {
            is HoldResult.Authorized -> {
                logger.info("Hold of {} authorized for order '{}' ({})", request.amount, request.orderId, result.authorizationCode)
                PlaceHoldOnCreditCard(request.orderId, request.amount, authorizationCode = result.authorizationCode)
            }

            is HoldResult.Declined -> {
                logger.info("Hold of {} DECLINED for order '{}': {}", request.amount, request.orderId, result.reason)
                PlaceHoldOnCreditCard(request.orderId, request.amount, declineReason = result.reason)
            }
        }
        commandBus.send<Any?, PlaceHoldOnCreditCard>(command)
        return HoldAnswer(authorized = command.authorizationCode != null)
    }
}

/**
 * `RequestFundsCapture`, committed before the gateway is called: the step after this one makes the call. The key is
 * derived ([IdempotencyKey.forOrderCapture]), so every repeat of either step names the same charge.
 */
@Component
@WorkflowOrderFlow
@WorkflowActivity("Webshop.RecordCaptureRequest")
class RecordCaptureRequestActivity(private val commandBus: CommandBus) : Activity<RecordCaptureRequest, Done> {

    override fun execute(request: RecordCaptureRequest, ctx: ActivityContext): Done {
        commandBus.send<Any?, RequestFundsCapture>(
            RequestFundsCapture(request.orderId, request.amount, IdempotencyKey.forOrderCapture(request.orderId))
        )
        return Done()
    }
}

/** The blocking call; the gateway answers `202` now and the outcome later, on the webhook. */
@Component
@WorkflowOrderFlow
@WorkflowActivity("Webshop.RequestCapture")
class RequestCaptureActivity(@param:Lazy private val paymentGateway: PaymentGateway) : Activity<RequestCapture, Done> {

    override fun execute(request: RequestCapture, ctx: ActivityContext): Done {
        val key = IdempotencyKey.forOrderCapture(request.orderId)
        logger.info("Capturing {} for order '{}' under key '{}'", request.amount, request.orderId, key)
        val accepted = paymentGateway.requestCapture(key, request.orderId, request.amount)
        return Done(accepted.gatewayReference)
    }
}

/**
 * What `CaptureReconciler` does for one overdue capture: ask, and act on exactly what the gateway knows. A settled
 * outcome is recorded with `RecordCaptureOutcome` - the webhook's command, so the decider's idempotency covers a
 * webhook arriving at the same moment - and reaches the workflow as the same signal a webhook's outcome does.
 */
@Component
@WorkflowOrderFlow
@WorkflowActivity("Webshop.AskGatewayAboutCapture")
class AskGatewayAboutCaptureActivity(@param:Lazy private val paymentGateway: PaymentGateway, private val commandBus: CommandBus) :
    Activity<AskGatewayAboutCapture, Done> {

    override fun execute(request: AskGatewayAboutCapture, ctx: ActivityContext): Done {
        val orderId = request.orderId
        val key = IdempotencyKey.forOrderCapture(orderId)
        return when (val state = paymentGateway.outcomeFor(key)) {
            is CaptureState.Captured -> {
                logger.info("Order '{}' was captured after all - the callback was lost", orderId)
                commandBus.send<Any?, RecordCaptureOutcome>(RecordCaptureOutcome(orderId, key, gatewayReference = state.gatewayReference))
                Done("CAPTURED")
            }

            is CaptureState.Failed -> {
                logger.info("Order '{}' failed to capture: {} (callback was lost)", orderId, state.reason)
                commandBus.send<Any?, RecordCaptureOutcome>(RecordCaptureOutcome(orderId, key, failureReason = state.reason))
                Done("FAILED")
            }

            CaptureState.NeverReceived -> {
                logger.warn("The gateway never received the capture for order '{}' - asking again with key '{}'", orderId, key)
                paymentGateway.requestCapture(key, orderId, request.amount)
                Done("RE_REQUESTED")
            }

            CaptureState.Pending -> {
                logger.info("Order '{}' is still pending at the gateway - waiting rather than asking again", orderId)
                Done("PENDING")
            }
        }
    }
}
