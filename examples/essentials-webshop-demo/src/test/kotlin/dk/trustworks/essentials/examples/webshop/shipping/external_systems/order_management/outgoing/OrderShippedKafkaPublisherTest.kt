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

package dk.trustworks.essentials.examples.webshop.shipping.external_systems.order_management.outgoing

import dk.trustworks.essentials.components.eventlog.processor.EventLogProcessorDependencies
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWorkFactory
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage
import dk.trustworks.essentials.components.foundation.messaging.queue.QueuedMessage
import dk.trustworks.essentials.examples.webshop.config.WebshopKafkaConfiguration
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.examples.webshop.shipping.config.WebshopShippingProperties
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderShipped
import dk.trustworks.essentials.examples.webshop.shipping.types.TrackingNumber
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.InvalidRecordException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.SerializationException
import org.apache.kafka.common.errors.TimeoutException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.kafka.KafkaException
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The inbox deletes a message once its handler returns, so the publisher may only return once the broker has the
 * record: every other outcome must reach the inbox as a failure.
 */
class OrderShippedKafkaPublisherTest {
    private val event = OrderShipped(OrderId.of("order-1"), TrackingNumber.of("track-1"))
    private val message = OrderedMessage.of(event, "order-1", 3L)

    @Suppress("UNCHECKED_CAST")
    private val kafkaTemplate = mock(KafkaTemplate::class.java) as KafkaTemplate<String, Any>

    @Suppress("UNCHECKED_CAST")
    private val sendResult = mock(CompletableFuture::class.java) as CompletableFuture<SendResult<String, Any>>

    private val publisher = OrderShippedKafkaPublisher(
        mock(EventLogProcessorDependencies::class.java),
        mock(Inboxes::class.java),
        mock(EventStoreUnitOfWorkFactory::class.java),
        kafkaTemplate,
        WebshopShippingProperties()
    )

    @Test
    fun `returns once the broker has accepted the record`() {
        sendReturns(CompletableFuture.completedFuture(null))

        publisher.handle(event, message)

        val expected = ProducerRecord<String, Any>(
            "shipping-events",
            "order-1",
            ExternalOrderShipped(orderId = "order-1", trackingNumber = "track-1", eventOrder = 3L)
        )
        verify(kafkaTemplate).send(expected)
    }

    @Test
    fun `an unreachable broker is worth a retry`() {
        assertFalse(isPermanent(KafkaException("Send failed", TimeoutException("no broker"))))
    }

    @Test
    fun `a failed send fails the handler with the error the template reports`() {
        val failure = KafkaException("Failed to send", TimeoutException("Expiring 1 record(s)"))
        sendReturns(CompletableFuture.failedFuture(failure))

        val thrown = assertThrows<KafkaException> { publisher.handle(event, message) }

        assertSame(failure, thrown)
    }

    @Test
    fun `a send that never completes fails the handler`() {
        // Only the bounded wait is stubbed to time out: a handler that does not wait returns, and the test fails
        `when`(sendResult.get(anyLong(), any(TimeUnit::class.java)))
            .thenThrow(java.util.concurrent.TimeoutException())
        sendReturns(sendResult)

        assertThrows<java.util.concurrent.TimeoutException> { publisher.handle(event, message) }
    }

    @Test
    fun `an interrupted wait fails the handler and keeps the interrupt flag`() {
        sendReturns(CompletableFuture())
        Thread.currentThread().interrupt()

        try {
            assertThrows<InterruptedException> { publisher.handle(event, message) }
        } finally {
            // Reads and clears the flag, so it never leaks into the next test
            assertTrue(Thread.interrupted())
        }
    }

    @Test
    fun `the producer gives up before the handler does and both before the message handling timeout`() {
        val config = WebshopKafkaConfiguration()
            .webshopProducerFactory("localhost:1", JsonMapper())
            .configurationProperties
        val maxBlock = Duration.ofMillis((config[ProducerConfig.MAX_BLOCK_MS_CONFIG] as Int).toLong())
        val delivery = Duration.ofMillis((config[ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG] as Int).toLong())
        val wait = OrderShippedKafkaPublisher.SEND_RESULT_TIMEOUT

        assertTrue(delivery < wait, "a redelivered event could still be queued in the producer")
        assertTrue(maxBlock + wait < Duration.ofSeconds(30), "the queue would redeliver while the handler waits")
    }

    @Test
    fun `no database connection is held while waiting for the broker`() {
        val handler = OrderShippedKafkaPublisher::class.java
            .getMethod("handle", OrderShipped::class.java, OrderedMessage::class.java)

        assertEquals(UnitOfWorkMode.NONE, handler.getAnnotation(MessageHandler::class.java).unitOfWork)
    }

    @Test
    fun `a record that is too large is not retried`() {
        assertTrue(isPermanent(KafkaException("Failed to send", RecordTooLargeException("too large"))))
    }

    @Test
    fun `a record that cannot be serialized is not retried`() {
        assertTrue(isPermanent(KafkaException("Failed to send", SerializationException("not serializable"))))
    }

    @Test
    fun `a record refused as invalid is not retried`() {
        assertTrue(isPermanent(KafkaException("Failed to send", InvalidRecordException("invalid"))))
    }

    /** `inboxRedeliveryPolicy` is protected, so it is called reflectively. */
    private fun isPermanent(error: Exception): Boolean {
        val method = OrderShippedKafkaPublisher::class.java.getDeclaredMethod("inboxRedeliveryPolicy")
        method.isAccessible = true
        val policy = method.invoke(publisher) as RedeliveryPolicy
        return policy.isPermanentError(mock(QueuedMessage::class.java), error)
    }

    private fun sendReturns(result: CompletableFuture<SendResult<String, Any>>) {
        `when`(kafkaTemplate.send(any<ProducerRecord<String, Any>>())).thenReturn(result)
    }
}
