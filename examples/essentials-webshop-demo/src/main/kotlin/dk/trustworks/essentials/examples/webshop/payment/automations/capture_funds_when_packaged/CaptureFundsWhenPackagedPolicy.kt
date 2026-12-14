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

package dk.trustworks.essentials.examples.webshop.payment.automations.capture_funds_when_packaged

import dk.trustworks.essentials.components.eventlog.processor.EventLogInboxProcessor
import dk.trustworks.essentials.components.eventlog.processor.EventLogProcessorDependencies
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWorkFactory
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage
import dk.trustworks.essentials.examples.webshop.payment.config.PaymentAggregateTypes
import dk.trustworks.essentials.examples.webshop.payment.events.CreditCardHoldPlaced
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptureFailed
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptureRequested
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptured
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.PaymentGateway
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.payment.use_cases.request_funds_capture.RequestFundsCapture
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.examples.webshop.shipping.config.ShippingAggregateTypes
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderPackagingRequested
import dk.trustworks.essentials.reactive.command.CommandBus
import dk.trustworks.essentials.examples.webshop.config.ProcessorOrderFlow
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Take the money when the parcel is packed, and not before.
 *
 * **Why here and not at checkout.** Authorizing reserves the money; capturing takes it. Retail captures at
 * dispatch, and that timing is not an accounting detail - it is what makes the failure case survivable. A
 * capture that fails here has cost nothing: the parcel is on a bench, not on a van, so the order simply stops
 * being dispatchable. Capture at checkout instead and the same refusal arrives after the warehouse has packed,
 * and the demo would have to model un-packing and refunding - compensation for work already done, which is
 * always more expensive than not starting it.
 *
 * **The order of the two steps below is the whole lesson.**
 *
 * 1. Send `RequestFundsCapture`, so `FundsCaptureRequested` - carrying the idempotency key - is committed to
 *    the stream.
 * 2. *Then* call the gateway.
 *
 * Never the other way round. Between those two steps the process can die, the call can time out, the answer can
 * be lost; in every one of those cases the recorded request is what lets us find the charge again and ask about
 * it. A call made before the request was recorded is a charge that may exist at the bank with nothing in our
 * system to match it against - the one state from which no reconciliation is possible.
 *
 * **Committed means committed - which is what `UnitOfWorkMode.NONE` is for.** By default a `@MessageHandler`
 * runs inside one `UnitOfWork` from start to finish, so "send the command, then call the gateway" would put
 * both inside the same open transaction: the request is not committed until the handler returns, *after* the
 * call. Step 1 would be written first and committed last, and the rule above would hold on paper only. It also
 * parks a pooled connection `idle in transaction` for the gateway's entire response time - one per parallel
 * consumer, writing nothing.
 *
 * The two handlers that can complete the work item therefore declare `UnitOfWorkMode.NONE` and draw the
 * transaction boundary themselves: the row update and `RequestFundsCapture` run in their own short
 * `withUnitOfWork { }`, which commits, and only then does the blocking call run - with no transaction and no
 * connection held. The two outcome handlers call no one and keep the default, `REQUIRED`; the mode is chosen per
 * method, not per processor.
 *
 * The mode moves two responsibilities onto the handler, and this one already meets both:
 *
 * - **Idempotency.** The call is no longer part of the transaction that acknowledges the message, so a failure
 *   after the request committed redelivers the event. The redelivery finds the request already recorded - the
 *   decider returns `null` - and does not call again. If the gateway call itself failed, the reconciler - not
 *   this policy - is what tries again, using the key already on the recorded event.
 * - **A bounded call.** The gateway must answer well inside the durable queues' message-handling timeout (30s by
 *   default), or the message is treated as stuck and delivered again while this attempt is still blocked. The
 *   simulated gateway's `capture-request-latency` is 800ms.
 */
@Service
@ProcessorOrderFlow
class CaptureFundsWhenPackagedPolicy(
    dependencies: EventLogProcessorDependencies,
    inboxes: Inboxes,
    private val unitOfWorkFactory: EventStoreUnitOfWorkFactory<*>,
    private val paymentCommandBus: CommandBus,
    private val paymentGateway: PaymentGateway,
    private val awaitingCapture: OrderAwaitingCaptureRepository
) : EventLogInboxProcessor(
    "CaptureFundsWhenPackagedPolicy",
    listOf(PaymentAggregateTypes.CREDIT_CARD_HOLDS, ShippingAggregateTypes.SHIPPING_ORDERS).map { it.toString() },
    dependencies,
    inboxes,
    unitOfWorkFactory
) {

    companion object {
        private val logger = LoggerFactory.getLogger(CaptureFundsWhenPackagedPolicy::class.java)
    }

    /*
     * **A new automation must not act on history - and on the event log this is not yet enforced.**
     *
     * Subscriptions start at the beginning of the stream, which is right for a projection - a read model is
     * *supposed* to be rebuildable by replaying everything - and dangerous for a policy that touches the outside
     * world. On the classic engine, deployed with that default, this policy replayed every `CreditCardHoldPlaced`
     * and `OrderPackagingRequested` the store had ever seen and charged the card for orders that shipped weeks
     * ago; it therefore overrode `isStartSubscriptionFromLatestEvent()`.
     *
     * `EventLogInboxProcessor` has no such hook: it always reads from the beginning. That is harmless for this
     * demo today, because the event log keeps its events in its own `el_*` tables and starts empty, so the policy
     * exists from the first event on. It would matter the day a payment policy is added to a database that already
     * holds orders - see the module's CLAUDE.md. The decider's idempotency and the row's state still stop a
     * redelivered event from charging twice; they do not stop a first-time replay of history.
     */

    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
    fun on(e: CreditCardHoldPlaced, message: OrderedMessage) =
        updateThenCapture(e.id) { it.authorizedAmount = e.amount }

    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
    fun on(e: OrderPackagingRequested, message: OrderedMessage) =
        updateThenCapture(e.id) { it.packaged = true }

    @MessageHandler
    fun on(e: FundsCaptured, message: OrderedMessage) {
        update(e.id) { it.outcome = "CAPTURED" }
    }

    @MessageHandler
    fun on(e: FundsCaptureFailed, message: OrderedMessage) {
        update(e.id) { it.outcome = "FAILED" }
    }

    /**
     * Two phases with a commit between them. Everything that touches the database happens inside
     * [withUnitOfWork] and is committed when it returns; the gateway call happens after, outside any transaction.
     *
     * Nothing transactional may be touched between the two - with `UnitOfWorkMode.NONE` there is no ambient
     * `UnitOfWork` to join, so reading the row out here instead of inside the block is the mistake to avoid.
     */
    private fun updateThenCapture(orderId: OrderId, change: (OrderAwaitingCapture) -> Unit) {
        val requested: FundsCaptureRequested = unitOfWorkFactory.withUnitOfWork<FundsCaptureRequested?> { _ ->
            val row = update(orderId, change)
            if (row.needsCapture()) requestCapture(orderId, row) else null
        } ?: return

        callGateway(orderId, requested)
    }

    private fun update(orderId: OrderId, change: (OrderAwaitingCapture) -> Unit): OrderAwaitingCapture {
        val row = awaitingCapture.findById(orderId.toString())
            .orElseGet { OrderAwaitingCapture(id = orderId.toString()) }
        change(row)
        return awaitingCapture.save(row)
    }

    /** Record the request. `null` means it was already recorded, so there is nothing for this delivery to do. */
    private fun requestCapture(orderId: OrderId, row: OrderAwaitingCapture): FundsCaptureRequested? {
        // Derived, not random: every retry of this charge recomputes the same key. See IdempotencyKey.
        val idempotencyKey = IdempotencyKey.forOrderCapture(orderId)
        // Already asked when this returns null. The answer is outstanding and the reconciler owns it - asking the
        // gateway again here would be safe thanks to the key, but it would also be this policy quietly becoming
        // a retry loop with no backoff and no visibility.
        return paymentCommandBus.send(RequestFundsCapture(orderId, row.authorizedAmount!!, idempotencyKey))
    }

    /** The blocking call. By the time it runs, the request it answers is committed and the connection is back. */
    private fun callGateway(orderId: OrderId, requested: FundsCaptureRequested) {
        val amount = requested.amount
        val idempotencyKey = requested.idempotencyKey
        logger.info("Capturing {} for order '{}' under key '{}'", amount, orderId, idempotencyKey)
        val accepted = paymentGateway.requestCapture(idempotencyKey, orderId, amount)
        logger.info(
            "Gateway accepted the capture for order '{}' as '{}' - the outcome will arrive on the webhook",
            orderId,
            accepted.gatewayReference
        )
    }
}
