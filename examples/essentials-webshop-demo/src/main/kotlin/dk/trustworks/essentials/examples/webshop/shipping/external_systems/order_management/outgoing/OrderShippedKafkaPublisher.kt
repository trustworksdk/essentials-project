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

import dk.trustworks.essentials.components.eventlog.processor.EventLogInboxProcessor
import dk.trustworks.essentials.components.eventlog.processor.EventLogProcessorDependencies
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWorkFactory
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.components.foundation.messaging.MessageDeliveryErrorHandler
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage
import dk.trustworks.essentials.examples.webshop.config.WebshopKafkaConfiguration
import dk.trustworks.essentials.examples.webshop.shipping.config.ShippingAggregateTypes
import dk.trustworks.essentials.examples.webshop.shipping.config.WebshopShippingProperties
import dk.trustworks.essentials.examples.webshop.shipping.events.OrderShipped
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.InvalidRecordException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.SerializationException
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The answer to the dual write problem, and the last step of the flow.
 *
 * **The problem.** Shipping an order has to do two things: record the fact, and tell the outside world. Those
 * are two different systems - PostgreSQL and Kafka - and no transaction spans both. Write the database, crash,
 * and the message never leaves. Send the message first, crash, and the outside world believes something that
 * never happened. There is no ordering of the two writes that is safe.
 *
 * **The answer.** The decider writes *only* to the event store: one local transaction, nothing else in it. This
 * processor then reads that committed stream and publishes. The framework gives it a durable, ordered,
 * at-least-once subscription with a stored resume point and an Inbox in front of the handler, so a restart
 * continues where it left off instead of losing a message. The price is honest and stated on the
 * slide: the outside world learns a moment later, and it can learn twice - so consumers must be idempotent,
 * which is why [ExternalOrderShipped] carries the event order.
 *
 * **The part that is easy to get wrong.** `KafkaTemplate.send` returns before the broker has the record, and the
 * inbox deletes its message when the handler returns. So the handler waits for the broker's answer and lets a
 * failure through: the message then stays in the inbox and [inboxRedeliveryPolicy] decides what happens to it.
 *
 * The class is also the anti-corruption boundary: `shipping`'s `OrderId` and `TrackingNumber` become plain
 * strings here, and nowhere else.
 */
@Service
class OrderShippedKafkaPublisher(
    dependencies: EventLogProcessorDependencies,
    inboxes: Inboxes,
    unitOfWorkFactory: EventStoreUnitOfWorkFactory<*>,
    private val kafkaTemplate: KafkaTemplate<String, Any>,
    private val properties: WebshopShippingProperties
) : EventLogInboxProcessor(
    "OrderShippedKafkaPublisher",
    listOf(ShippingAggregateTypes.SHIPPING_ORDERS).map { it.toString() },
    dependencies,
    inboxes,
    unitOfWorkFactory
) {

    companion object {
        private val logger = LoggerFactory.getLogger(OrderShippedKafkaPublisher::class.java)

        /**
         * How long [handle] waits for the broker's answer. Longer than [WebshopKafkaConfiguration.DELIVERY_TIMEOUT],
         * so the producer has normally given up on the record before the inbox delivers the event again. Together
         * with [WebshopKafkaConfiguration.MAX_BLOCK], the longest `send` itself waits, it stays below the queue's
         * `message-handling-timeout` (30 seconds by default), after which the event is delivered again while this
         * handler is still running.
         */
        val SEND_RESULT_TIMEOUT: Duration = Duration.ofSeconds(12)
    }

    override fun numberOfParallelInboxMessageConsumers(): Int = 1

    /**
     * Retry design, with the part people forget: some failures must not be retried.
     *
     * A broker that is down is worth twenty redeliveries with backoff. An attempt against it takes up to about ten
     * seconds, so they last about three and a half minutes; after that the message is a dead letter, kept in the
     * queue until someone resurrects it. A record that cannot be serialized, is too large or is refused as invalid
     * fails identically every time, so redelivering it twenty times only delays everything behind it.
     */
    @Suppress("MagicNumber") // each builder setter names the value it is given
    override fun inboxRedeliveryPolicy(): RedeliveryPolicy =
        RedeliveryPolicy.exponentialBackoff()
            .setInitialRedeliveryDelay(Duration.ofMillis(200))
            .setFollowupRedeliveryDelay(Duration.ofMillis(200))
            .setFollowupRedeliveryDelayMultiplier(1.1)
            .setMaximumFollowupRedeliveryDelayThreshold(Duration.ofSeconds(3))
            .setMaximumNumberOfRedeliveries(20)
            .setDeliveryErrorHandler(
                MessageDeliveryErrorHandler.stopRedeliveryOn(
                    IllegalArgumentException::class.java,
                    SerializationException::class.java,
                    RecordTooLargeException::class.java,
                    InvalidRecordException::class.java
                )
            )
            .build()

    /**
     * Returns only once the broker has accepted the record. `UnitOfWorkMode.NONE`, because the handler writes nothing
     * to the database and would otherwise hold a connection while it waits.
     */
    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
    fun handle(e: OrderShipped, eventMessage: OrderedMessage) {
        val externalEvent = ExternalOrderShipped(
            orderId = e.id.toString(),
            trackingNumber = e.trackingNumber.toString(),
            eventOrder = eventMessage.order
        )
        logger.info(
            "Publishing {} for order '{}' to topic '{}'",
            ExternalOrderShipped::class.java.simpleName,
            externalEvent.orderId,
            properties.externalEventsTopic
        )
        awaitAccepted(
            kafkaTemplate.send(
                ProducerRecord<String, Any>(
                    properties.externalEventsTopic,
                    externalEvent.orderId,
                    externalEvent
                )
            )
        )
    }

    /**
     * Throws the exception `KafkaTemplate` reports for a failed send (the producer's error is its cause), and a
     * `java.util.concurrent.TimeoutException` when no answer came in time.
     */
    private fun awaitAccepted(sendResult: Future<*>) {
        try {
            sendResult.get(SEND_RESULT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }
}
