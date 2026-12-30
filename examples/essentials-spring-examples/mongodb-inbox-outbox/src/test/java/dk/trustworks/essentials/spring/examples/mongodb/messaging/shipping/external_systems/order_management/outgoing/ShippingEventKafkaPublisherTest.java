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

import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.OutboxConfig;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Outboxes;
import dk.trustworks.essentials.components.foundation.messaging.queue.Message;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWorkFactory;
import dk.trustworks.essentials.reactive.EventBus;
import dk.trustworks.essentials.spring.examples.mongodb.messaging.config.KafkaConfiguration;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The outbox deletes a message once its consumer returns, so the consumer may only return once the broker has the
 * record: every other outcome must reach the outbox as a failure.
 */
@SuppressWarnings("unchecked") // mocks of generic types
class ShippingEventKafkaPublisherTest {
    private static final Message                        MESSAGE = Message.of(new ExternalOrderShipped("order-1"));
    /**
     * The only record that is answered: any other one gets a null future, which fails the consumer
     */
    private static final ProducerRecord<String, Object> RECORD  = new ProducerRecord<>("shipping-events", "order-1", new ExternalOrderShipped("order-1"));

    private final KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
    private       Consumer<Message>             outboxConsumer;

    @BeforeEach
    void captureTheOutboxConsumer() {
        var outboxes = mock(Outboxes.class);
        new ShippingEventKafkaPublisher(outboxes, mock(EventBus.class), kafkaTemplate, mock(UnitOfWorkFactory.class));
        ArgumentCaptor<Consumer<Message>> consumer = ArgumentCaptor.forClass(Consumer.class);
        verify(outboxes).getOrCreateOutbox(any(OutboxConfig.class), consumer.capture());
        outboxConsumer = consumer.getValue();
    }

    @Test
    void returns_once_the_broker_has_accepted_the_record() throws Exception {
        CompletableFuture<SendResult<String, Object>> accepted = mock(CompletableFuture.class);
        when(kafkaTemplate.send(RECORD)).thenReturn(accepted);
        var waits = new int[1];
        when(accepted.get(12_000L, TimeUnit.MILLISECONDS)).thenAnswer(invocation -> {
            waits[0]++;
            return null;
        });

        outboxConsumer.accept(MESSAGE);

        assertThat(waits[0]).isEqualTo(1);
    }

    @Test
    void a_failed_send_fails_the_consumer_with_the_error_the_template_reports() {
        var failure = new KafkaException("Failed to send", new org.apache.kafka.common.errors.TimeoutException("Expiring 1 record(s)"));
        when(kafkaTemplate.send(RECORD)).thenReturn(CompletableFuture.failedFuture(failure));

        assertThatThrownBy(() -> outboxConsumer.accept(MESSAGE)).isSameAs(failure);
    }

    @Test
    void a_send_that_never_completes_fails_the_consumer() throws Exception {
        // Only the bounded wait is stubbed to time out: a consumer that does not wait returns, and the test fails
        CompletableFuture<SendResult<String, Object>> unanswered = mock(CompletableFuture.class);
        when(unanswered.get(12_000L, TimeUnit.MILLISECONDS)).thenThrow(new TimeoutException());
        when(kafkaTemplate.send(RECORD)).thenReturn(unanswered);

        assertThatThrownBy(() -> outboxConsumer.accept(MESSAGE)).hasCauseInstanceOf(TimeoutException.class);
    }

    @Test
    void an_interrupted_wait_fails_the_consumer_and_keeps_the_interrupt_flag() {
        when(kafkaTemplate.send(RECORD)).thenReturn(new CompletableFuture<>());
        Thread.currentThread().interrupt();

        boolean interruptFlagKept;
        try {
            assertThatThrownBy(() -> outboxConsumer.accept(MESSAGE)).hasCauseInstanceOf(InterruptedException.class);
        } finally {
            // Reads and clears the flag, so it never leaks into the next test
            interruptFlagKept = Thread.interrupted();
        }
        assertThat(interruptFlagKept).isTrue();
    }

    @Test
    void the_producer_gives_up_before_the_consumer_does_and_both_before_the_message_handling_timeout() throws IOException {
        var kafkaConfiguration = new KafkaConfiguration();
        ReflectionTestUtils.setField(kafkaConfiguration, "bootstrapServers", "localhost:1");
        ReflectionTestUtils.setField(kafkaConfiguration, "jsonMapper", new JsonMapper());
        var config   = kafkaConfiguration.producerFactory().getConfigurationProperties();
        var maxBlock = Duration.ofMillis((int) config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG));
        var delivery = Duration.ofMillis((int) config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG));
        var request  = Duration.ofMillis((int) config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG));
        var messageHandlingTimeout = DurationStyle.detectAndParse(PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"))
                                                                                       .getProperty("essentials.durable-queues.message-handling-timeout"));

        assertThat(request).as("an unanswered request is tried again").isLessThan(delivery);
        assertThat(delivery).as("a redelivered message's record could still be queued in the producer")
                            .isLessThan(ShippingEventKafkaPublisher.SEND_RESULT_TIMEOUT);
        assertThat(maxBlock.plus(ShippingEventKafkaPublisher.SEND_RESULT_TIMEOUT)).as("the queue could redeliver while the consumer waits")
                                                                                  .isLessThan(messageHandlingTimeout);
    }
}
