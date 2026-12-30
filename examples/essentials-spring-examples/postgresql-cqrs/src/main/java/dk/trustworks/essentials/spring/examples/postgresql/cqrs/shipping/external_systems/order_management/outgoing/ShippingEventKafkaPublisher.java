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

package dk.trustworks.essentials.spring.examples.postgresql.cqrs.shipping.external_systems.order_management.outgoing;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.EventProcessor;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.EventProcessorDependencies;
import dk.trustworks.essentials.components.foundation.messaging.MessageDeliveryErrorHandler;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode;
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage;
import dk.trustworks.essentials.spring.examples.postgresql.cqrs.config.KafkaConfiguration;
import dk.trustworks.essentials.spring.examples.postgresql.cqrs.shipping.aggregates.ShippingOrders;
import dk.trustworks.essentials.spring.examples.postgresql.cqrs.shipping.events.OrderShipped;
import jakarta.validation.ConstraintViolationException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The outbound half of the anti-corruption boundary to order-management: it publishes shipping's facts to the
 * {@code shipping-events} Kafka topic.
 *
 * <p>An {@link EventProcessor} subscribed to the {@code ShippingOrders} aggregate type. The framework gives it a
 * durable, ordered, at-least-once subscription over the event store plus an Inbox in front of the handler, so a
 * restart resumes where it left off rather than dropping messages.
 *
 * <p>{@code KafkaTemplate.send} returns before the broker has the record, and the inbox deletes its message when the
 * handler returns. So the handler waits for the broker's answer and lets a failure through: the message then stays in
 * the inbox and the redelivery policy decides what happens to it.
 *
 * <p>It converts {@code OrderShipped} into the external {@code ExternalOrderShipped}, turning shipping's
 * {@code OrderId} back into a plain {@code String} on the way out. That translation is the whole point of the slice.
 *
 * <p>{@link #getInboxRedeliveryPolicy()} shows the other half of retry design: some failures should not be retried
 * at all. A record that cannot be serialized, is too large or is refused as invalid will fail identically every time,
 * so redelivery stops on those instead of burning twenty attempts. {@code ConstraintViolationException} and HTTP 400
 * are on the list as further examples of such errors; this handler does not raise them. A broker that is down is worth
 * the twenty redeliveries: an attempt against it takes up to about ten seconds, so they last about three and a half
 * minutes. After that the message is a dead letter, kept in the queue until someone resurrects it.
 */
@Service
public class ShippingEventKafkaPublisher extends EventProcessor {
    private static final Logger log = LoggerFactory.getLogger(ShippingEventKafkaPublisher.class);

    public static final String                        SHIPPING_EVENTS_TOPIC_NAME = "shipping-events";
    /**
     * How long {@link #handle(OrderShipped, OrderedMessage)} waits for the broker's answer. Longer than
     * {@link KafkaConfiguration#DELIVERY_TIMEOUT}, so the producer has normally given up on the record before the inbox
     * delivers the event again. Together with {@link KafkaConfiguration#MAX_BLOCK}, the longest {@code send} itself
     * waits, it stays below the queue's {@code message-handling-timeout} (30 seconds by default), after which the event
     * is delivered again while this handler is still running.
     */
    static final        Duration                      SEND_RESULT_TIMEOUT        = Duration.ofSeconds(12);
    private final       KafkaTemplate<String, Object> kafkaTemplate;


    public ShippingEventKafkaPublisher(EventProcessorDependencies eventProcessorDependencies,
                                       KafkaTemplate<String, Object> kafkaTemplate) {
        super(eventProcessorDependencies);
        requireNonNull(kafkaTemplate, "No kafkaTemplate provided");
        this.kafkaTemplate = kafkaTemplate;
    }

    @Override
    public String getProcessorName() {
        return "ShippingEventsKafkaPublisher";
    }

    @Override
    protected int getNumberOfParallelInboxMessageConsumers() {
        return 1;
    }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(ShippingOrders.AGGREGATE_TYPE);
    }

    @Override
    protected RedeliveryPolicy getInboxRedeliveryPolicy() {
        // Example of a custom inbox redelivery policy which doesn't retry the errors listed in stopRedeliveryOn
        return RedeliveryPolicy.exponentialBackoff()
                               .setInitialRedeliveryDelay(Duration.ofMillis(200))
                               .setFollowupRedeliveryDelay(Duration.ofMillis(200))
                               .setFollowupRedeliveryDelayMultiplier(1.1d)
                               .setMaximumFollowupRedeliveryDelayThreshold(Duration.ofSeconds(3))
                               .setMaximumNumberOfRedeliveries(20)
                               .setDeliveryErrorHandler(
                                       MessageDeliveryErrorHandler.stopRedeliveryOn(
                                               SerializationException.class,
                                               RecordTooLargeException.class,
                                               InvalidRecordException.class,
                                               ConstraintViolationException.class,
                                               HttpClientErrorException.BadRequest.class))
                               .build();
    }

    /**
     * Returns only once the broker has accepted the record. {@link UnitOfWorkMode#NONE}, because the handler writes
     * nothing to the database and would otherwise hold a connection while it waits.
     */
    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
    void handle(OrderShipped e, OrderedMessage eventMessage) throws ExecutionException, InterruptedException, TimeoutException {
        log.info("*** Received {} for Order '{}' and adding it to the Outbox as a {} message", e.getClass().getSimpleName(), e.orderId(), ExternalOrderShipped.class.getSimpleName());
        // This is the translation: shipping's OrderId becomes a plain String on the way out, and nowhere else.
        var externalEvent = new ExternalOrderShipped(e.orderId().toString(), eventMessage.getOrder());
        log.info("*** Forwarding {} message to Kafka. Order '{}'", externalEvent.getClass().getSimpleName(), externalEvent.orderId());
        var producerRecord = new ProducerRecord<String, Object>(SHIPPING_EVENTS_TOPIC_NAME,
                                                                externalEvent.orderId(),
                                                                externalEvent);
        awaitAccepted(kafkaTemplate.send(producerRecord));
        log.info("*** Completed sending event {} to Kafka. Order '{}'", externalEvent.getClass().getSimpleName(), externalEvent.orderId());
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
}
