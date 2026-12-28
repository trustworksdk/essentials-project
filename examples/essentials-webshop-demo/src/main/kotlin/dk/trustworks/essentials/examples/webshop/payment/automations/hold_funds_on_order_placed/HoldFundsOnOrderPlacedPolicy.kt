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

package dk.trustworks.essentials.examples.webshop.payment.automations.hold_funds_on_order_placed

import dk.trustworks.essentials.components.eventlog.StartFrom
import dk.trustworks.essentials.components.eventlog.processor.EventLogInboxProcessor
import dk.trustworks.essentials.components.eventlog.processor.EventLogProcessorDependencies
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWorkFactory
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler
import dk.trustworks.essentials.examples.webshop.payment.config.PaymentAggregateTypes
import dk.trustworks.essentials.examples.webshop.payment.events.CreditCardHoldPlaced
import dk.trustworks.essentials.examples.webshop.payment.events.CreditCardHoldRejected
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.HoldResult
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.PaymentGateway
import dk.trustworks.essentials.examples.webshop.payment.use_cases.place_hold_on_credit_card.PlaceHoldOnCreditCard
import dk.trustworks.essentials.examples.webshop.sales.config.SalesAggregateTypes
import dk.trustworks.essentials.examples.webshop.sales.events.CheckOutRequested
import dk.trustworks.essentials.examples.webshop.sales.events.OrderPlaced
import dk.trustworks.essentials.examples.webshop.sales.events.PaymentDetailsAdded
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.reactive.command.CommandBus
import dk.trustworks.essentials.examples.webshop.config.ProcessorOrderFlow
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * The automation pattern, end to end: **events -> the policy's own state -> automated trigger -> command ->
 * event**.
 *
 * `payment` decided on its own that a placed card order needs an authorization. `sales` did not ask it to, does
 * not know it happened, and would not change if this policy were deleted. That is the practical difference
 * between publishing an event and sending a command across a boundary.
 *
 * It needs three facts that arrive on three different streams - the total from `CheckOutRequested`, the method
 * from `PaymentDetailsAdded`, the go-ahead from `OrderPlaced` - so it keeps [OrderAwaitingHold] as its own
 * state and updates it from whichever event turns up first. **Each handler ends by asking the same question**:
 * is this row now complete work? Whichever event completes it triggers the authorization, so the policy never
 * depends on the events arriving in a particular order, and never depends on another processor having caught up.
 *
 * Then, and only then:
 *
 * 1. call the gateway, synchronously, because an authorization is a question to a third party;
 * 2. send a command carrying the answer, so a **decider** records the fact and the write side stays pure.
 *
 * Two things keep a redelivered event from charging a customer twice: [OrderAwaitingHold.outcome] here, and the
 * decider's own idempotency check. Neither alone would be enough - this row is a projection and could be rebuilt.
 */
@Service
@ProcessorOrderFlow
class HoldFundsOnOrderPlacedPolicy(
    dependencies: EventLogProcessorDependencies,
    inboxes: Inboxes,
    unitOfWorkFactory: EventStoreUnitOfWorkFactory<*>,
    // Named `paymentCommandBus`, not `commandBus`: the classic EventProcessor had a protected `commandBus` field
    // that a Kotlin property of the same name hid. EventLogInboxProcessor has none, but the name stays clear.
    private val paymentCommandBus: CommandBus,
    private val paymentGateway: PaymentGateway,
    private val awaitingHold: OrderAwaitingHoldRepository
) : EventLogInboxProcessor(
    "HoldFundsOnOrderPlacedPolicy",
    listOf(SalesAggregateTypes.SHOPPING_BASKETS, SalesAggregateTypes.ORDERS, PaymentAggregateTypes.CREDIT_CARD_HOLDS).map { it.toString() },
    dependencies,
    inboxes,
    unitOfWorkFactory
) {

    companion object {
        private val logger = LoggerFactory.getLogger(HoldFundsOnOrderPlacedPolicy::class.java)
        private const val CARD = "CREDIT_CARD"
    }

    // No start-from-latest here: see "A new automation must not act on history" in CaptureFundsWhenPackagedPolicy.

    /**
     * A new subscription starts at the head, never at the beginning: on a database that already holds orders, a
     * replay would place holds on the cards of orders placed long ago. An existing progress row keeps its position.
     * See `CaptureFundsWhenPackagedPolicy.startFrom` and the module's CLAUDE.md.
     */
    override fun startFrom(): StartFrom = StartFrom.head()

    @MessageHandler
    fun on(e: CheckOutRequested) =
        updateThenAct(e.orderId) { it.total = e.total }

    @MessageHandler
    fun on(e: PaymentDetailsAdded) =
        updateThenAct(e.id) { it.paymentMethod = e.paymentMethod.name }

    @MessageHandler
    fun on(e: OrderPlaced) =
        updateThenAct(e.id) { it.placed = true }

    @MessageHandler
    fun on(e: CreditCardHoldPlaced) =
        updateThenAct(e.id) { it.outcome = "HELD" }

    @MessageHandler
    fun on(e: CreditCardHoldRejected) =
        updateThenAct(e.id) { it.outcome = "REJECTED" }

    /**
     * Apply one fact, save, and then act if the row has become complete work.
     *
     * Every write here is an assignment rather than an increment, so applying the same event twice leaves the
     * same row - the cheapest form of idempotence, and the reason no handler compares event orders.
     *
     * That covers redelivery, not two handlers changing the same row at the same time: [OrderAwaitingHold.version]
     * does. The save is flushed because this handler is one transaction: without the flush, a conflict would only
     * show at commit, after [placeHold] had asked the gateway for a hold on the strength of a stale row.
     */
    private fun updateThenAct(orderId: OrderId, change: (OrderAwaitingHold) -> Unit) {
        val row = awaitingHold.findById(orderId.toString())
            .orElseGet { OrderAwaitingHold(id = orderId.toString()) }
        change(row)

        if (row.needsNoHold(CARD)) {
            // An invoice order needs no authorization. Recording that as an outcome closes the work item
            // instead of leaving it open forever.
            row.outcome = "NOT_REQUIRED"
            logger.info("Order '{}' pays by {} - no card hold is needed", orderId, row.paymentMethod)
        }
        awaitingHold.saveAndFlush(row)

        if (!row.needsHold(CARD)) {
            return
        }
        placeHold(orderId, row)
    }

    private fun placeHold(orderId: OrderId, row: OrderAwaitingHold) {
        val total = row.total!!
        logger.debug("Order '{}' is complete work: asking the gateway to hold {}", orderId, total)
        val command = when (val result = paymentGateway.placeHold(orderId, total)) {
            is HoldResult.Authorized -> {
                logger.info("Hold of {} authorized for order '{}' ({})", total, orderId, result.authorizationCode)
                PlaceHoldOnCreditCard(orderId, total, authorizationCode = result.authorizationCode)
            }

            is HoldResult.Declined -> {
                // The one outcome nothing else will shout about: no exception is thrown, no test fails, and the
                // order simply stops being fulfillable. Worth a line of its own in the server log.
                logger.info("Hold of {} DECLINED for order '{}': {}", total, orderId, result.reason)
                PlaceHoldOnCreditCard(orderId, total, declineReason = result.reason)
            }
        }
        paymentCommandBus.send<Any?, PlaceHoldOnCreditCard>(command)
    }
}
