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

import dk.trustworks.essentials.components.eventlog.processor.EventLogInboxProcessor
import dk.trustworks.essentials.components.eventlog.processor.EventLogProcessorDependencies
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWorkFactory
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage
import dk.trustworks.essentials.components.workflows.DurableWorkflows
import dk.trustworks.essentials.components.workflows.WorkflowId
import dk.trustworks.essentials.components.workflows.WorkflowInstanceStatus
import dk.trustworks.essentials.examples.webshop.payment.config.PaymentAggregateTypes
import dk.trustworks.essentials.examples.webshop.payment.config.WebshopPaymentProperties
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptureFailed
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptured
import dk.trustworks.essentials.examples.webshop.sales.config.SalesAggregateTypes
import dk.trustworks.essentials.examples.webshop.sales.events.OrderCancelled
import dk.trustworks.essentials.examples.webshop.sales.events.OrderPlaced
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.examples.webshop.shipping.config.ShippingAggregateTypes
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderPackagingRequested
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderShipped
import dk.trustworks.essentials.examples.webshop.config.WorkflowOrderFlow
import org.springframework.stereotype.Service

/**
 * The plumbing between the events the deciders record and the [OrderFulfilment] workflow: `OrderPlaced` starts an
 * instance (the order id is the workflow id), and each later fact the flow waits for is delivered as a signal.
 *
 * It is an inbox processor, as the policies are, so each event is put in the inbox exactly once and a failed hand-over
 * is retried. Three cases need care:
 *
 * - **An event that is handed over twice.** The inbox deletes its message only after the handler's transaction has
 *   committed, so a crash in between delivers the event again. Each signal therefore carries the event's id as its
 *   signal id: it is the same on every delivery, and a running workflow records a repeated one as ignored. Without it
 *   the repeat would be a signal of its own, free to satisfy a later wait for the same signal type.
 * - **A signal for an instance that is not there yet.** The four aggregate types are read by separate subscriptions
 *   with no order between them, so a packaging event can in principle be read before the placement that starts the
 *   workflow. [WorkflowNotStartedYetException] is a plain `RuntimeException`, so the inbox retries it.
 * - **A signal for an instance that has ended.** An order whose hold was declined ends its workflow there; the
 *   `OrderCancelled` a person records afterwards has nothing left to wake, and is dropped.
 */
@Service
@WorkflowOrderFlow
class OrderFulfilmentSignals(
    dependencies: EventLogProcessorDependencies,
    inboxes: Inboxes,
    unitOfWorkFactory: EventStoreUnitOfWorkFactory<*>,
    private val workflows: DurableWorkflows,
    private val paymentProperties: WebshopPaymentProperties
) : EventLogInboxProcessor(
    "OrderFulfilmentSignals",
    listOf(
        SalesAggregateTypes.ORDERS,
        ShippingAggregateTypes.SHIPPING_ORDERS,
        PaymentAggregateTypes.CREDIT_CARD_HOLDS
    ).map { it.toString() },
    dependencies,
    inboxes,
    unitOfWorkFactory
) {

    @MessageHandler
    fun on(e: OrderPlaced) {
        workflows.start(OrderFulfilment::class.java, WorkflowId.of(e.id), FulfilOrder(e.id, paymentProperties.reconcileCapturesAfter))
    }

    @MessageHandler
    fun on(e: OrderPackagingRequested, message: OrderedMessage) = signal(e.id, WarehouseDecision.Packed(e.id), message)

    @MessageHandler
    fun on(e: OrderCancelled, message: OrderedMessage) = signal(e.id, WarehouseDecision.Cancelled(e.id, e.reason), message)

    @MessageHandler
    fun on(e: FundsCaptured, message: OrderedMessage) = signal(e.id, CaptureSettled.Captured(e.id, e.gatewayReference), message)

    @MessageHandler
    fun on(e: FundsCaptureFailed, message: OrderedMessage) = signal(e.id, CaptureSettled.Failed(e.id, e.reason), message)

    @MessageHandler
    fun on(e: OrderShipped, message: OrderedMessage) = signal(e.id, Shipped(e.id, e.trackingNumber.toString()), message)

    private fun signal(orderId: OrderId, signal: Any, message: OrderedMessage) {
        val id = WorkflowId.of(orderId)
        val status = workflows.status(OrderFulfilment::class.java, id)
            .orElseThrow { WorkflowNotStartedYetException(orderId) }
        if (status.status() in ENDED) {
            return
        }
        // requireNotNull on purpose: a message without the id can never succeed, so it is dead-lettered, not retried
        val eventId = requireNotNull(message.metaData[EVENT_ID_METADATA_KEY]) {
            "The message for order '$orderId' has no '$EVENT_ID_METADATA_KEY' metadata, so its signal would have no signal id"
        }
        workflows.signal(OrderFulfilment::class.java, id, signal, eventId)
    }

    private companion object {
        val ENDED = setOf(
            WorkflowInstanceStatus.COMPLETED,
            WorkflowInstanceStatus.FAILED,
            WorkflowInstanceStatus.TERMINATED
        )
    }
}

/** Retryable on purpose: the placement that starts the workflow is read by another subscription, and arrives soon. */
class WorkflowNotStartedYetException(orderId: OrderId) :
    RuntimeException("The fulfilment workflow of order '$orderId' has not been started yet")
