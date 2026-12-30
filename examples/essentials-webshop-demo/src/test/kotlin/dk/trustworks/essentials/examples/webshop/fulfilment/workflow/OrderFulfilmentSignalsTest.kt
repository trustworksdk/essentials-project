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
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.PatternMatchingMessageHandler
import dk.trustworks.essentials.components.foundation.messaging.queue.MessageMetaData
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage
import dk.trustworks.essentials.components.workflows.DurableWorkflows
import dk.trustworks.essentials.components.workflows.WorkflowId
import dk.trustworks.essentials.components.workflows.WorkflowInstanceStatus
import dk.trustworks.essentials.components.workflows.WorkflowStatus
import dk.trustworks.essentials.examples.webshop.payment.config.WebshopPaymentProperties
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptureFailed
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptured
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.sales.events.OrderCancelled
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderPackagingRequested
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderShipped
import dk.trustworks.essentials.examples.webshop.shipping.types.TrackingNumber
import dk.trustworks.essentials.types.Amount
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every signal names the event it is made from, so the engine can tell a redelivered event from a new one. */
class OrderFulfilmentSignalsTest {
    private val orderId = OrderId.of("order-1")
    private val workflowId = WorkflowId.of(orderId)
    private val workflows = mock(DurableWorkflows::class.java)
    private val signals = OrderFulfilmentSignals(
        mock(EventLogProcessorDependencies::class.java),
        mock(Inboxes::class.java),
        mock(EventStoreUnitOfWorkFactory::class.java),
        workflows,
        WebshopPaymentProperties()
    )

    /** Calls the matching `@MessageHandler`, as the inbox's consumer does. */
    private val handler = PatternMatchingMessageHandler(signals, listOf())

    init {
        val running = mock(WorkflowStatus::class.java)
        `when`(running.status()).thenReturn(WorkflowInstanceStatus.WAITING_SIGNAL)
        `when`(workflows.status(OrderFulfilment::class.java, workflowId)).thenReturn(Optional.of(running))
    }

    @Test
    fun `an event delivered twice is signalled with the same signal id, the event's id`() {
        val amount = Amount.of("100")
        val key = IdempotencyKey.of("capture:order-1")
        val signalOfEvent = mapOf(
            OrderPackagingRequested(orderId) to WarehouseDecision.Packed(orderId),
            OrderCancelled(orderId, "changed my mind") to WarehouseDecision.Cancelled(orderId, "changed my mind"),
            FundsCaptured(orderId, amount, key, "CAP-1") to CaptureSettled.Captured(orderId, "CAP-1"),
            FundsCaptureFailed(orderId, amount, key, "refused") to CaptureSettled.Failed(orderId, "refused"),
            OrderShipped(orderId, TrackingNumber.of("track-1")) to Shipped(orderId, "track-1")
        )

        signalOfEvent.keys.forEachIndexed { index, event ->
            repeat(2) { handler.accept(forwarded(event, "event-$index")) }
        }

        val expected = signalOfEvent.values.flatMapIndexed { index, signal ->
            List(2) { listOf(OrderFulfilment::class.java, workflowId, signal, "event-$index") }
        }
        assertEquals(expected, signalCalls())
    }

    @Test
    fun `an event without an event id is refused, not signalled without a signal id`() {
        val message = OrderedMessage.of(OrderPackagingRequested(orderId), orderId.toString(), 0L)

        val failure = assertThrows<RuntimeException> { handler.accept(message) }

        // An IllegalArgumentException in the cause chain is what makes the queue dead-letter the message at once
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it is IllegalArgumentException }, "was $failure")
        assertEquals(listOf(), signalCalls())
    }

    private fun forwarded(event: Any, eventId: String): OrderedMessage =
        OrderedMessage.of(event, orderId.toString(), 0L, MessageMetaData.of(EventLogInboxProcessor.EVENT_ID_METADATA_KEY, eventId))

    /** The arguments of every `signal` call, of any overload. */
    private fun signalCalls(): List<List<Any?>> =
        mockingDetails(workflows).invocations.filter { it.method.name == "signal" }.map { it.arguments.toList() }
}
