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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.EventProcessorDependencies;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.EventStoreSubscriptionManager;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes;
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage;
import dk.trustworks.essentials.components.foundation.messaging.queue.QueuedMessage;
import dk.trustworks.essentials.components.foundation.reactive.command.DurableLocalCommandBus;
import dk.trustworks.essentials.spring.examples.postgresql.cqrs.config.KafkaConfiguration;
import dk.trustworks.essentials.spring.examples.postgresql.cqrs.shipping.events.OrderShipped;
import dk.trustworks.essentials.spring.examples.postgresql.cqrs.shipping.types.OrderId;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The inbox deletes a message once its handler returns, so the publisher may only return once the broker has the
 * record: every other outcome must reach the inbox as a failure.
 */
@SuppressWarnings("unchecked") // mocks of generic types
class ShippingEventKafkaPublisherTest {
    private static final OrderId        ORDER_ID = OrderId.of("order-1");
    private static final OrderShipped   EVENT    = new OrderShipped(ORDER_ID);
    private static final OrderedMessage MESSAGE  = OrderedMessage.of(EVENT, "order-1", 3L);

    private final KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
    private       ShippingEventKafkaPublisher   publisher;

    @BeforeEach
    void setup() {
        var subscriptionManager = mock(EventStoreSubscriptionManager.class);
        when(subscriptionManager.getEventStore()).thenReturn(mock(ConfigurableEventStore.class));
        publisher = new ShippingEventKafkaPublisher(new EventProcessorDependencies(subscriptionManager,
                                                                                   mock(Inboxes.class),
                                                                                   mock(DurableLocalCommandBus.class),
                                                                                   List.of()),
                                                    kafkaTemplate);
    }

    @Test
    void returns_once_the_broker_has_accepted_the_record() throws Exception {
        // Only this exact record is answered: any other one gets a null future, which fails the handler
        var accepted = mock(CompletableFuture.class);
        when(kafkaTemplate.send(new ProducerRecord<>("shipping-events", "order-1", new ExternalOrderShipped("order-1", 3L))))
                .thenReturn(accepted);
        var waits = new int[1];
        when(accepted.get(anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            waits[0]++;
            return null;
        });

        publisher.handle(EVENT, MESSAGE);

        assertThat(waits[0]).isEqualTo(1);
    }

    @Test
    void a_failed_send_fails_the_handler_with_the_error_the_template_reports() {
        var failure = new KafkaException("Failed to send", new TimeoutException("Expiring 1 record(s)"));
        sendReturns(CompletableFuture.failedFuture(failure));

        assertThatThrownBy(() -> publisher.handle(EVENT, MESSAGE)).isSameAs(failure);
    }

    @Test
    void a_send_that_never_completes_fails_the_handler() throws Exception {
        // Only the bounded wait is stubbed to time out: a handler that does not wait returns, and the test fails
        var unanswered = mock(CompletableFuture.class);
        when(unanswered.get(anyLong(), any(TimeUnit.class))).thenThrow(new java.util.concurrent.TimeoutException());
        sendReturns(unanswered);

        assertThatThrownBy(() -> publisher.handle(EVENT, MESSAGE)).isInstanceOf(java.util.concurrent.TimeoutException.class);
    }

    @Test
    void an_interrupted_wait_fails_the_handler_and_keeps_the_interrupt_flag() {
        sendReturns(new CompletableFuture<>());
        Thread.currentThread().interrupt();

        boolean interruptFlagKept;
        try {
            assertThatThrownBy(() -> publisher.handle(EVENT, MESSAGE)).isInstanceOf(InterruptedException.class);
        } finally {
            // Reads and clears the flag, so it never leaks into the next test
            interruptFlagKept = Thread.interrupted();
        }
        assertThat(interruptFlagKept).isTrue();
    }

    @Test
    void the_producer_gives_up_before_the_handler_does_and_both_before_the_message_handling_timeout() {
        var kafkaConfiguration = new KafkaConfiguration();
        ReflectionTestUtils.setField(kafkaConfiguration, "bootstrapServers", "localhost:1");
        ReflectionTestUtils.setField(kafkaConfiguration, "jsonMapper", new JsonMapper());
        var config   = kafkaConfiguration.producerFactory().getConfigurationProperties();
        var maxBlock = Duration.ofMillis((int) config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG));
        var delivery = Duration.ofMillis((int) config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG));
        var request  = Duration.ofMillis((int) config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG));

        assertThat(request).as("an unanswered request is tried again").isLessThan(delivery);
        assertThat(delivery).as("a redelivered event could still be queued in the producer")
                            .isLessThan(ShippingEventKafkaPublisher.SEND_RESULT_TIMEOUT);
        assertThat(maxBlock.plus(ShippingEventKafkaPublisher.SEND_RESULT_TIMEOUT)).as("the queue would redeliver while the handler waits")
                                                                                  .isLessThan(Duration.ofSeconds(30));
    }

    @Test
    void no_database_connection_is_held_while_waiting_for_the_broker() throws Exception {
        var handler = ShippingEventKafkaPublisher.class.getDeclaredMethod("handle", OrderShipped.class, OrderedMessage.class);

        assertThat(handler.getAnnotation(MessageHandler.class).unitOfWork()).isEqualTo(UnitOfWorkMode.NONE);
    }

    @Test
    void an_unreachable_broker_is_worth_a_retry() {
        assertThat(isPermanent(new TimeoutException("no broker"))).isFalse();
    }

    @Test
    void a_record_that_fails_identically_every_time_is_not_retried() {
        assertThat(isPermanent(new SerializationException("not serializable"))).isTrue();
        assertThat(isPermanent(new RecordTooLargeException("too large"))).isTrue();
        assertThat(isPermanent(new InvalidRecordException("invalid"))).isTrue();
    }

    /**
     * Asks the inbox's redelivery policy about a send that failed with this error, wrapped as {@code KafkaTemplate} does
     */
    private boolean isPermanent(Exception producerError) {
        return publisher.getInboxRedeliveryPolicy()
                        .isPermanentError(mock(QueuedMessage.class), new KafkaException("Failed to send", producerError));
    }

    private void sendReturns(CompletableFuture<SendResult<String, Object>> result) {
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(result);
    }
}
