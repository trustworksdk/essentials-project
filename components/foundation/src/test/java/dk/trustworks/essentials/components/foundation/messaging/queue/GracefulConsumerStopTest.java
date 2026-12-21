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
package dk.trustworks.essentials.components.foundation.messaging.queue;

import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * A consumer that is stopping lets the message handlers it is running finish, up to
 * {@link DurableQueues#consumerStopTimeout()}, and interrupts them only once that has passed - for both the traditional
 * {@link DefaultDurableQueueConsumer} and the {@link CentralizedMessageFetcherDurableQueueConsumer}.
 */
class GracefulConsumerStopTest {
    private static final QueueName    QUEUE_NAME = QueueName.of("TestQueue");
    private static final QueueEntryId MESSAGE_ID = QueueEntryId.of("message-1");

    @Test
    void a_traditional_consumer_lets_a_running_handler_finish_and_acknowledges_its_message() throws Exception {
        assertRunningHandlerFinishes(this::traditionalConsumer);
    }

    @Test
    void a_traditional_consumer_interrupts_a_handler_still_running_after_the_stop_timeout() throws Exception {
        assertHandlerInterruptedAfterTimeout(this::traditionalConsumer);
    }

    @Test
    void a_centralized_consumer_lets_a_running_handler_finish_and_acknowledges_its_message() throws Exception {
        assertRunningHandlerFinishes(this::centralizedConsumer);
    }

    @Test
    void a_centralized_consumer_interrupts_a_handler_still_running_after_the_stop_timeout() throws Exception {
        assertHandlerInterruptedAfterTimeout(this::centralizedConsumer);
    }

    private void assertRunningHandlerFinishes(Function<Fixture, DurableQueueConsumer> consumerFactory) throws Exception {
        var fixture        = new Fixture(Duration.ofSeconds(10));
        var handlerEntered = new CountDownLatch(1);
        var handlerDone    = new AtomicBoolean();
        var interrupted    = new AtomicBoolean();
        fixture.handler = message -> {
            handlerEntered.countDown();
            try {
                // Long enough that a stop not waiting for the handler returns first
                Thread.sleep(500);
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                return;
            }
            handlerDone.set(true);
        };
        var consumer = consumerFactory.apply(fixture);
        consumer.start();
        try {
            assertThat(handlerEntered.await(5, TimeUnit.SECONDS)).as("the handler runs").isTrue();
            consumer.stop();
            assertThat(handlerDone.get()).as("stop() returned only after the running handler finished").isTrue();
            assertThat(interrupted.get()).as("the running handler was interrupted").isFalse();
            verify(fixture.durableQueues, timeout(5_000)).acknowledgeMessageAsHandled(MESSAGE_ID);
            verify(fixture.durableQueues, never()).retryMessage(any(QueueEntryId.class), any(), any(Duration.class));
        } finally {
            fixture.close();
        }
    }

    private void assertHandlerInterruptedAfterTimeout(Function<Fixture, DurableQueueConsumer> consumerFactory) throws Exception {
        var fixture        = new Fixture(Duration.ofMillis(300));
        var handlerEntered = new CountDownLatch(1);
        var interrupted    = new CountDownLatch(1);
        var never          = new CountDownLatch(1);
        fixture.handler = message -> {
            handlerEntered.countDown();
            try {
                never.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw new IllegalStateException("Interrupted", e);
            }
        };
        var consumer = consumerFactory.apply(fixture);
        consumer.start();
        try {
            assertThat(handlerEntered.await(5, TimeUnit.SECONDS)).as("the handler runs").isTrue();
            var stopStarted = System.nanoTime();
            consumer.stop();
            var stopMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted);
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("the handler is interrupted once the stop timeout has passed").isTrue();
            assertThat(stopMillis).as("stop() waited for the stop timeout, and no longer").isBetween(250L, 5_000L);
            // Handed back for redelivery, never acknowledged
            verify(fixture.durableQueues, timeout(5_000)).retryMessage(eq(MESSAGE_ID), any(), eq(Duration.ZERO));
            verify(fixture.durableQueues, never()).acknowledgeMessageAsHandled(MESSAGE_ID);
        } finally {
            never.countDown();
            fixture.close();
        }
    }

    private DurableQueueConsumer traditionalConsumer(Fixture fixture) {
        var claimed = new AtomicBoolean();
        when(fixture.durableQueues.getNextMessageReadyForDelivery(any(GetNextMessageReadyForDelivery.class)))
                .thenAnswer(invocation -> claimed.compareAndSet(false, true) ? Optional.of(fixture.message) : Optional.empty());
        var dependencies = DurableQueueConsumerDependencies.<DurableQueues, UnitOfWork, UnitOfWorkFactory<UnitOfWork>>builder()
                                                           .setDurableQueues(fixture.durableQueues)
                                                           .setRemoveDurableQueueConsumer(consumer -> {
                                                           })
                                                           .setPollingIntervalMs(10)
                                                           .build();
        return new DefaultDurableQueueConsumer<>(fixture.consumeFromQueue(), dependencies) {
        };
    }

    private DurableQueueConsumer centralizedConsumer(Fixture fixture) {
        var claimed = new AtomicBoolean();
        when(fixture.durableQueues.fetchNextBatchOfMessages(any(), any(), any()))
                .thenAnswer(invocation -> claimed.compareAndSet(false, true) ? List.of(fixture.message) : List.of());
        var fetcher = new CentralizedMessageFetcher(fixture.durableQueues, 10, List.of());
        fixture.fetcher = fetcher;
        fetcher.start();
        return new CentralizedMessageFetcherDurableQueueConsumer(fixture.consumeFromQueue(),
                                                                 fixture.durableQueues,
                                                                 consumer -> fetcher.unregisterConsumer(consumer.queueName()),
                                                                 fetcher,
                                                                 QueuePollingOptimizer.None());
    }

    private static final class Fixture {
        final BatchMessageFetchingCapableDurableQueues durableQueues = mock(BatchMessageFetchingCapableDurableQueues.class);
        final QueuedMessage                            message       = mock(QueuedMessage.class);
        QueuedMessageHandler      handler;
        CentralizedMessageFetcher fetcher;

        Fixture(Duration stopTimeout) {
            when(message.getId()).thenReturn(MESSAGE_ID);
            when(message.getQueueName()).thenReturn(QUEUE_NAME);
            when(durableQueues.consumerStopTimeout()).thenReturn(stopTimeout);
            when(durableQueues.getMessageObserver()).thenReturn(DurableQueueMessageObserver.none());
            when(durableQueues.acknowledgeMessageAsHandled(MESSAGE_ID)).thenReturn(true);
        }

        ConsumeFromQueue consumeFromQueue() {
            return ConsumeFromQueue.builder()
                                   .setQueueName(QUEUE_NAME)
                                   .setConsumerName("TestConsumer")
                                   .setParallelConsumers(1)
                                   .setPollingInterval(Duration.ofMillis(10))
                                   .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1))
                                   .setQueueMessageHandler(message -> handler.handle(message))
                                   .build();
        }

        void close() {
            if (fetcher != null) {
                fetcher.stop();
            }
        }
    }
}
