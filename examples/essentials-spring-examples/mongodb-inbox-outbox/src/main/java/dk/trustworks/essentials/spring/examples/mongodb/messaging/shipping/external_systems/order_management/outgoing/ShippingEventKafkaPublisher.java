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

package dk.trustworks.essentials.spring.examples.mongodb.messaging.shipping.external_systems.order_management.outgoing;

import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.Message;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWorkFactory;
import dk.trustworks.essentials.reactive.AnnotatedEventHandler;
import dk.trustworks.essentials.reactive.EventBus;
import dk.trustworks.essentials.reactive.Handler;
import dk.trustworks.essentials.shared.functional.CheckedConsumer;
import dk.trustworks.essentials.spring.examples.mongodb.messaging.config.KafkaConfiguration;
import dk.trustworks.essentials.spring.examples.mongodb.messaging.shipping.events.OrderShipped;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The outbound half of the anti-corruption boundary to order-management.
 *
 * <p>It subscribes to the {@code EventBus} <em>synchronously, inside the transaction that produced the event</em>,
 * converts an internal {@code OrderShipped} into the published {@code ExternalOrderShipped} -- turning shipping's
 * {@code OrderId} back into a plain {@code String} on the way out -- and hands it to an {@code Outbox}.
 *
 * <p>That combination is the point of the pattern. Because the {@code Outbox} write joins the same transaction as the
 * state change, the order is marked shipped and the outgoing message is recorded atomically: neither can happen
 * without the other. A separate consumer then forwards the message to the {@code shipping-events} topic.
 *
 * <p>{@code KafkaTemplate.send} returns before the broker has the record, and the outbox deletes its message when the
 * consumer returns. So the consumer waits for the broker's answer and lets a failure through: the message then stays in
 * the outbox and is delivered again, up to ten times. An attempt against a broker that is down takes up to about ten
 * seconds, so publishing survives an outage of about two minutes. After that the message is a dead letter, kept in the
 * queue until someone resurrects it.
 */
@Service
public class ShippingEventKafkaPublisher extends AnnotatedEventHandler {
    private static final Logger log = LoggerFactory.getLogger(ShippingEventKafkaPublisher.class);

    public static final String SHIPPING_EVENTS_TOPIC_NAME = "shipping-events";

    /**
     * How long the outbox consumer waits for the broker's answer. Longer than {@link KafkaConfiguration#DELIVERY_TIMEOUT},
     * so the producer has normally given up on the record before the outbox delivers the message again. Together with
     * {@link KafkaConfiguration#MAX_BLOCK}, the longest {@code send} itself waits, it stays below the queue's
     * {@code message-handling-timeout} (30 seconds in {@code application.properties}), after which the queue may take the
     * message back and deliver it again while this consumer is still running.
     */
    static final Duration SEND_RESULT_TIMEOUT = Duration.ofSeconds(12);

    private final Outbox kafkaOutbox;

    public ShippingEventKafkaPublisher(Outboxes outboxes,
                                       EventBus eventBus,
                                       KafkaTemplate<String, Object> kafkaTemplate,
                                       UnitOfWorkFactory<?> unitOfWorkFactory) {
        requireNonNull(outboxes, "No outboxes provided");
        requireNonNull(eventBus, "No eventBus provided");
        requireNonNull(kafkaTemplate, "No kafkaTemplate provided");
        requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        // Setup the outbox to forward to Kafka
        kafkaOutbox = outboxes.getOrCreateOutbox(OutboxConfig.builder()
                                                             .setOutboxName(OutboxName.of("ShippingOrder:KafkaShippingEvents"))
                                                             .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 10))
                                                             .setMessageConsumptionMode(MessageConsumptionMode.SingleGlobalConsumer)
                                                             .setNumberOfParallelMessageConsumers(1)
                                                             .build(),
                                                 CheckedConsumer.safe("Kafka did not confirm the record",
                                                                      msg -> forwardToKafka(kafkaTemplate, msg)));
    }

    /**
     * Returns only once the broker has accepted the record. An {@code Outbox} always runs its consumer inside a unit of
     * work, but this one does nothing in MongoDB, and the driver sends nothing for a transaction without operations. So
     * no connection and no transaction on the server is held while it waits. Keep MongoDB operations out of this
     * consumer: one made before the send would keep its transaction open during the wait.
     */
    private static void forwardToKafka(KafkaTemplate<String, Object> kafkaTemplate, Message msg) throws ExecutionException, InterruptedException, TimeoutException {
        var e = (ExternalOrderShippingEvent) msg.getPayload();
        log.info("*** Forwarding Outbox {} message to Kafka. Order '{}'", e.getClass().getSimpleName(), e.orderId());
        var producerRecord = new ProducerRecord<String, Object>(SHIPPING_EVENTS_TOPIC_NAME,
                                                                e.orderId(),
                                                                e);
        awaitAccepted(kafkaTemplate.send(producerRecord));
        log.info("*** Completed sending event {} to Kafka. Order '{}'", e.getClass().getSimpleName(), e.orderId());
    }

    /**
     * Throws the exception {@code KafkaTemplate} reports for a failed send (the producer's error is its cause), and a
     * {@link TimeoutException} when no answer came in time.
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // the ExecutionException only wraps the failure rethrown here
    private static void awaitAccepted(Future<?> sendResult) throws ExecutionException, InterruptedException, TimeoutException {
        try {
            sendResult.get(SEND_RESULT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException sendFailure) {
                throw sendFailure;
            }
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    @Handler
    private void handle(OrderShipped e) {
        log.info("*** Received {} for Order '{}' and adding it to the Outbox as a {} message", e.getClass().getSimpleName(), e.orderId(), ExternalOrderShipped.class.getSimpleName());
        // Since we're listening to the EventBus synchronously and the Message handling is transactional then adding the message to the Outbox joins in on the same underlying transaction.
        // This is the translation: shipping's OrderId becomes a plain String on the way out, and nowhere else.
        kafkaOutbox.sendMessage(new ExternalOrderShipped(e.orderId().toString()));
    }

    /**
     * Only used for testing purposes
     */
    public Outbox getKafkaOutbox() {
        return kafkaOutbox;
    }
}
