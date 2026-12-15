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

package dk.trustworks.essentials.components.foundation.messaging.queue.micrometer;

import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.shared.interceptor.InterceptorChain;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.components.foundation.messaging.queue.micrometer.DurableQueuesMicrometerInterceptor.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The queue gauges are read when the registry reads them, never on the enqueue path: counting a queue costs time in
 * proportion to its size, so a count per enqueue made every enqueue slower the fuller the queue got.
 */
class DurableQueuesMicrometerInterceptorTest {
    private static final QueueName QUEUE                  = QueueName.of("Orders");
    private static final String    QUEUED_GAUGE           = "DurableQueues_QueuedMessages_Size";
    private static final String    DEAD_LETTER_GAUGE      = "DurableQueues_DeadLetterMessages_Size";
    private static final Duration  LONG_REFRESH_INTERVAL  = Duration.ofHours(1);
    private static final Duration  ALWAYS_REFRESH         = Duration.ZERO;

    private SimpleMeterRegistry registry;
    private DurableQueues       durableQueues;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        durableQueues = mock(DurableQueues.class);
        when(durableQueues.getActiveQueueNames()).thenReturn(Set.of(QUEUE));
    }

    private DurableQueuesMicrometerInterceptor interceptor(Duration refreshInterval) {
        var interceptor = new DurableQueuesMicrometerInterceptor(registry, "test", refreshInterval);
        interceptor.setDurableQueues(durableQueues);
        return interceptor;
    }

    private static QueuedMessageCounts counts(long queued, long deadLetters) {
        return new QueuedMessageCounts(QUEUE, queued, deadLetters, null, null);
    }

    private double queuedGauge() {
        return registry.get(QUEUED_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge().value();
    }

    private double deadLetterGauge() {
        return registry.get(DEAD_LETTER_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge().value();
    }

    private double counter(String name) {
        return registry.get(name).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).counter().count();
    }

    @SuppressWarnings("unchecked")
    private static <OP, R> InterceptorChain<OP, R, DurableQueuesInterceptor> chainReturning(R result) {
        InterceptorChain<OP, R, DurableQueuesInterceptor> chain = mock(InterceptorChain.class);
        when(chain.proceed()).thenReturn(result);
        return chain;
    }

    @Test
    void queueing_a_message_registers_both_gauges_and_counts_it_without_reading_the_queue_counts() {
        var interceptor = interceptor(LONG_REFRESH_INTERVAL);
        var operation = QueueMessage.builder().setQueueName(QUEUE).setPayload("order").build();

        interceptor.intercept(operation, chainReturning(QueueEntryId.of("1")));

        verify(durableQueues, never()).getQueuedMessageCountsFor(any(QueueName.class));
        assertThat(registry.find(QUEUED_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge()).isNotNull();
        assertThat(registry.find(DEAD_LETTER_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge()).isNotNull();
        assertThat(counter(PROCESSED_QUEUED_MESSAGES_COUNTER_NAME)).isEqualTo(1.0);
    }

    @Test
    void queueing_messages_registers_both_gauges_and_counts_them_without_reading_the_queue_counts() {
        var interceptor = interceptor(LONG_REFRESH_INTERVAL);
        var operation = QueueMessages.builder().setQueueName(QUEUE).setMessages(List.of(Message.of("a"), Message.of("b"))).setDeliveryDelay(Optional.empty()).build();

        interceptor.intercept(operation, chainReturning(List.of(QueueEntryId.of("1"), QueueEntryId.of("2"))));

        verify(durableQueues, never()).getQueuedMessageCountsFor(any(QueueName.class));
        assertThat(registry.find(QUEUED_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge()).isNotNull();
        assertThat(registry.find(DEAD_LETTER_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge()).isNotNull();
        assertThat(counter(PROCESSED_QUEUED_MESSAGES_COUNTER_NAME)).isEqualTo(2.0);
    }

    @Test
    void reading_both_gauges_reads_the_counts_once_and_reports_them() {
        when(durableQueues.getQueuedMessageCountsFor(QUEUE)).thenReturn(counts(7, 3));
        interceptor(LONG_REFRESH_INTERVAL);

        assertThat(queuedGauge()).isEqualTo(7.0);
        assertThat(deadLetterGauge()).isEqualTo(3.0);

        verify(durableQueues, times(1)).getQueuedMessageCountsFor(QUEUE);
    }

    @Test
    void a_read_within_the_refresh_interval_reuses_the_previous_counts() {
        when(durableQueues.getQueuedMessageCountsFor(QUEUE)).thenReturn(counts(7, 3), counts(9, 4));
        interceptor(LONG_REFRESH_INTERVAL);

        assertThat(queuedGauge()).isEqualTo(7.0);
        assertThat(queuedGauge()).isEqualTo(7.0);
        assertThat(deadLetterGauge()).isEqualTo(3.0);

        verify(durableQueues, times(1)).getQueuedMessageCountsFor(QUEUE);
    }

    @Test
    void a_read_after_the_refresh_interval_reads_the_counts_again() {
        when(durableQueues.getQueuedMessageCountsFor(QUEUE)).thenReturn(counts(7, 3), counts(9, 4));
        interceptor(ALWAYS_REFRESH);

        assertThat(queuedGauge()).isEqualTo(7.0);
        assertThat(deadLetterGauge()).isEqualTo(4.0);

        verify(durableQueues, times(2)).getQueuedMessageCountsFor(QUEUE);
    }

    @Test
    void a_failed_read_keeps_the_previous_values_and_does_not_throw() {
        when(durableQueues.getQueuedMessageCountsFor(QUEUE))
                .thenReturn(counts(7, 3))
                .thenThrow(new IllegalStateException("database unavailable"));
        interceptor(ALWAYS_REFRESH);

        assertThat(queuedGauge()).isEqualTo(7.0);
        assertThatNoException().isThrownBy(this::queuedGauge);
        assertThat(queuedGauge()).isEqualTo(7.0);
        assertThat(deadLetterGauge()).isEqualTo(3.0);
    }

    @Test
    void a_queue_that_is_no_longer_active_is_not_counted() {
        interceptor(ALWAYS_REFRESH);
        when(durableQueues.getActiveQueueNames()).thenReturn(Set.of());

        assertThat(queuedGauge()).isEqualTo(0.0);
        assertThat(deadLetterGauge()).isEqualTo(0.0);

        verify(durableQueues, never()).getQueuedMessageCountsFor(any(QueueName.class));
    }

    @Test
    void queueing_to_a_queue_this_node_does_not_consume_registers_no_gauges() {
        when(durableQueues.getActiveQueueNames()).thenReturn(Set.of());
        var interceptor = interceptor(LONG_REFRESH_INTERVAL);

        interceptor.intercept(QueueMessage.builder().setQueueName(QUEUE).setPayload("order").build(), chainReturning(QueueEntryId.of("1")));

        assertThat(registry.find(QUEUED_GAUGE).gauge()).isNull();
        assertThat(registry.find(DEAD_LETTER_GAUGE).gauge()).isNull();
        assertThat(counter(PROCESSED_QUEUED_MESSAGES_COUNTER_NAME)).isEqualTo(1.0);
    }

    @Test
    void handling_a_message_registers_the_gauges_and_counts_it_as_handled() {
        when(durableQueues.getActiveQueueNames()).thenReturn(Set.of());
        var interceptor = interceptor(LONG_REFRESH_INTERVAL);
        assertThat(registry.find(QUEUED_GAUGE).gauge()).isNull();
        when(durableQueues.getActiveQueueNames()).thenReturn(Set.of(QUEUE));
        var message = mock(QueuedMessage.class);
        when(message.getQueueName()).thenReturn(QUEUE);

        interceptor.intercept(new HandleQueuedMessage(message, mock(QueuedMessageHandler.class)), chainReturning(null));

        verify(durableQueues, never()).getQueuedMessageCountsFor(any(QueueName.class));
        assertThat(registry.find(QUEUED_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge()).isNotNull();
        assertThat(registry.find(DEAD_LETTER_GAUGE).tag(QUEUE_NAME_TAG_NAME, QUEUE.toString()).gauge()).isNotNull();
        assertThat(counter(HANDLED_QUEUED_MESSAGES_COUNTER_NAME)).isEqualTo(1.0);
    }
}
