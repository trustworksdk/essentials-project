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
package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.EventStoreSubscriptionObserver;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.GlobalEventOrder;
import dk.trustworks.essentials.components.foundation.IOExceptionUtil;
import dk.trustworks.essentials.components.foundation.types.SubscriberId;
import dk.trustworks.essentials.shared.functional.CheckedFunction;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.reactivestreams.Subscription;
import reactor.util.retry.Retry;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * How many events {@link BatchedPersistedEventSubscriber} has requested but not handled yet, and how long it collects
 * them for a partial batch. Mocks only: the test plays the event store, and delivers no more events than the subscriber
 * has requested.
 */
class BatchedPersistedEventSubscriberDemandTest {
    private static final SubscriberId  SUBSCRIBER_ID = SubscriberId.of("DemandSubscriber");
    private static final AggregateType ORDERS        = AggregateType.of("Orders");
    private static final Duration      MAX_LATENCY   = Duration.ofMillis(5);

    private final AtomicLong    requested       = new AtomicLong();
    private final AtomicInteger skipped         = new AtomicInteger();
    private final List<Integer> handledBatches  = new CopyOnWriteArrayList<>();
    /**
     * Run once, after the subscriber took the collected events for a batch and before it has updated their count
     */
    private final AtomicReference<Runnable> onceEventsAreTaken = new AtomicReference<>();
    /**
     * What the error handler does after it has requested its 1 event
     */
    private final AtomicReference<Runnable> onSkip             = new AtomicReference<>(() -> { });
    /**
     * Every {@link EventStoreSubscription#request(long)}, also one made after the subscriber was stopped
     */
    private final List<Long>                requestCalls       = new CopyOnWriteArrayList<>();
    private final SubscriptionResumePoint   resumePoint        = new SubscriptionResumePoint(SUBSCRIBER_ID,
                                                                                             ORDERS,
                                                                                             GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,
                                                                                             OffsetDateTime.now());
    private long                            delivered;
    private BatchedPersistedEventSubscriber subscriber;

    @AfterEach
    void cleanup() {
        subscriber.dispose();
    }

    @Test
    void partial_batches_do_not_grow_the_demand_so_a_batch_in_its_io_retry_holds_back_a_bounded_number_of_events() {
        var failing  = new AtomicBoolean();
        var attempts = new AtomicInteger();
        subscribe(10, 100, events -> {
            if (failing.get()) {
                attempts.incrementAndGet();
                throw new UncheckedIOException(new IOException("Intentional I/O failure"));
            }
            handledBatches.add(events.size());
            return 100;
        });

        for (var batch = 1; batch <= 30; batch++) {
            deliver(1);
            awaitHandledBatches(batch);
        }
        Awaitility.await().untilAsserted(() -> assertThat(outstanding()).isEqualTo(200));

        failing.set(true);
        deliver(1);
        Awaitility.await().until(() -> attempts.get() > 0);
        var deliveredWhileRetrying = 1;
        while (outstanding() > 0) {
            deliver(1);
            deliveredWhileRetrying++;
        }
        assertThat(deliveredWhileRetrying).isEqualTo(200);
    }

    @Test
    void full_batches_are_reached_when_the_polling_batch_size_is_smaller_than_the_max_batch_size() {
        subscribe(10, 100, events -> {
            handledBatches.add(events.size());
            return 100;
        });

        Awaitility.await().untilAsserted(() -> {
            deliver((int) outstanding());
            assertThat(handledBatches).contains(100);
        });
    }

    @Test
    void the_event_requested_by_the_error_handler_for_a_skipped_batch_is_counted() {
        var failing = new AtomicBoolean(true);
        subscribe(10, 1, events -> {
            if (failing.get()) {
                throw new IllegalStateException("Intentional failure");
            }
            handledBatches.add(events.size());
            return 100;
        });
        for (var batch = 1; batch <= 20; batch++) {
            deliver(1);
            var expected = batch;
            Awaitility.await().pollInterval(Duration.ofMillis(2)).until(() -> skipped.get() == expected);
        }
        assertThat(outstanding()).isEqualTo(10);

        failing.set(false);
        deliver(1);
        awaitHandledBatches(1);
        Awaitility.await().untilAsserted(() -> assertThat(outstanding()).isEqualTo(10));
    }

    @Test
    void a_skipped_batch_requests_as_many_events_as_it_held_so_the_next_batch_can_be_full() {
        var failing = new AtomicBoolean(true);
        // Longer than the test: only a full batch is handled
        subscribe(100, 100, Duration.ofMinutes(1), events -> {
            if (failing.get()) {
                throw new IllegalStateException("Intentional failure");
            }
            handledBatches.add(events.size());
            return events.size();
        });

        deliver(100);
        Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(outstanding()).isEqualTo(100));
        assertThat(skipped).hasValue(1);

        failing.set(false);
        deliver(100);
        awaitHandledBatches(1);
        assertThat(handledBatches).containsExactly(100);
    }

    @Test
    void a_skipped_batch_requests_nothing_more_once_the_error_handler_has_stopped_the_subscriber() {
        onSkip.set(() -> subscriber.dispose());
        subscribe(100, 100, Duration.ofMinutes(1), events -> {
            throw new IllegalStateException("Intentional failure");
        });

        deliver(100);

        // The resume point moves past the batch after everything the subscriber requests for it
        Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(resumePoint.getResumeFromAndIncluding()).isEqualTo(GlobalEventOrder.of(101)));
        assertThat(skipped).hasValue(1);
        // On subscribe, and by the error handler
        assertThat(requestCalls).containsExactly(100L, 1L);
    }

    @Test
    void a_handler_returning_0_requests_1_event_so_the_subscription_never_runs_out_of_demand() {
        subscribe(1, 1, events -> {
            handledBatches.add(events.size());
            return 0;
        });

        for (var batch = 1; batch <= 3; batch++) {
            deliver(1);
            awaitHandledBatches(batch);
            Awaitility.await().untilAsserted(() -> assertThat(outstanding()).isEqualTo(1));
        }
    }

    @Test
    void a_request_for_a_negative_number_of_events_is_not_counted_so_later_batches_still_request_events() {
        subscribe(10, 100, events -> {
            handledBatches.add(events.size());
            return 100;
        });

        subscriber.requestEvents(-20);
        assertThat(outstanding()).isEqualTo(10);

        deliver(1);
        awaitHandledBatches(1);
        Awaitility.await().untilAsserted(() -> assertThat(outstanding()).isEqualTo(109));
    }

    @Test
    void max_latency_counts_from_the_first_event_of_the_batch_however_often_events_keep_arriving() {
        var maxLatency     = Duration.ofMillis(400);
        var firstHandledAt = new AtomicLong();
        subscribe(100, 100, maxLatency, events -> {
            firstHandledAt.compareAndSet(0, System.nanoTime());
            handledBatches.add(events.size());
            return 100;
        });

        var firstEvent       = nextEvent();
        var firstDeliveredAt = System.nanoTime();
        subscriber.onNext(firstEvent);
        // One event per poll, i.e. far more often than maxLatency
        Awaitility.await().pollInSameThread().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(40)).until(() -> {
            deliver(1);
            return !handledBatches.isEmpty();
        });

        // Not before maxLatency, and well before the 2 x maxLatency a check once per maxLatency could take
        assertThat(Duration.ofNanos(firstHandledAt.get() - firstDeliveredAt)).isBetween(maxLatency, Duration.ofMillis(700));
    }

    @Test
    void a_partial_batch_that_became_due_while_another_batch_was_handled_is_handled_when_that_one_ends() {
        var maxLatency      = Duration.ofMillis(400);
        var handling        = new AtomicBoolean();
        var release         = new CompletableFuture<Void>();
        var secondHandledAt = new AtomicLong();
        subscribe(100, 2, maxLatency, events -> {
            if (handling.compareAndSet(false, true)) {
                release.join();
            } else {
                secondHandledAt.set(System.nanoTime());
            }
            handledBatches.add(events.size());
            return 100;
        });
        // A full batch, handled at once, and then one event that has to wait for it
        deliver(2);
        Awaitility.await().untilTrue(handling);
        deliver(1);
        var collectedAt = System.nanoTime();

        // By then the timer has found the event due and the first batch in flight, so its next check is a whole maxLatency later
        var pastDue = maxLatency.plusMillis(50);
        Awaitility.await().pollInterval(Duration.ofMillis(10)).until(() -> System.nanoTime() - collectedAt >= pastDue.toNanos());
        var releasedAt = System.nanoTime();
        release.complete(null);

        awaitHandledBatches(2);
        assertThat(handledBatches).containsExactly(2, 1);
        // The timer alone would have taken about 350 ms
        assertThat(Duration.ofNanos(secondHandledAt.get() - releasedAt)).isBetween(Duration.ZERO, Duration.ofMillis(200));
    }

    @Test
    void events_arriving_while_a_batch_is_handled_are_collected_into_one_batch() {
        var handling = new AtomicBoolean();
        var release  = new CompletableFuture<Void>();
        subscribe(100, 100, events -> {
            handling.set(true);
            release.join();
            handledBatches.add(events.size());
            return 100;
        });
        deliver(1);
        Awaitility.await().untilTrue(handling);

        // Each event arrives more than MAX_LATENCY after the one before it
        var deliveredWhileHandling = new AtomicInteger();
        Awaitility.await().pollInSameThread().pollInterval(MAX_LATENCY.multipliedBy(3)).until(() -> {
            deliver(1);
            return deliveredWhileHandling.incrementAndGet() == 10;
        });
        release.complete(null);

        Awaitility.await().untilAsserted(() -> assertThat(handledBatches).containsExactly(1, 10));
    }

    @Test
    void an_event_arriving_while_a_batch_is_taken_counts_towards_the_next_full_batch() {
        // Longer than the test: only a full batch is handled
        subscribe(100, 3, Duration.ofMinutes(1), events -> {
            handledBatches.add(events.size());
            return 100;
        });
        onceEventsAreTaken.set(() -> {
            var arrivingMeanwhile = nextEvent();
            // From another thread, as when the timer or the handler thread takes the batch while the event store delivers
            CompletableFuture.runAsync(() -> subscriber.onNext(arrivingMeanwhile)).join();
        });

        deliver(3);
        awaitHandledBatches(1);
        deliver(2);

        Awaitility.await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(handledBatches).containsExactly(3, 3));
    }

    private long outstanding() {
        return requested.get() - delivered;
    }

    private void deliver(int events) {
        for (var i = 0; i < events; i++) {
            subscriber.onNext(nextEvent());
        }
    }

    private PersistedEvent nextEvent() {
        delivered++;
        var event = mock(PersistedEvent.class);
        when(event.globalEventOrder()).thenReturn(GlobalEventOrder.of(delivered));
        return event;
    }

    private void awaitHandledBatches(int batches) {
        Awaitility.await().pollInterval(Duration.ofMillis(2)).until(() -> handledBatches.size() == batches);
    }

    private void subscribe(int eventStorePollingBatchSize, int maxBatchSize, BatchedPersistedEventHandler handler) {
        subscribe(eventStorePollingBatchSize, maxBatchSize, MAX_LATENCY, handler);
    }

    @SuppressWarnings("unchecked")
    private void subscribe(int eventStorePollingBatchSize, int maxBatchSize, Duration maxLatency, BatchedPersistedEventHandler handler) {
        var subscription = mock(EventStoreSubscription.class);
        when(subscription.subscriberId()).thenReturn(SUBSCRIBER_ID);
        when(subscription.aggregateType()).thenReturn(ORDERS);
        when(subscription.currentResumePoint()).thenReturn(Optional.of(resumePoint));
        // What the subscriptions of the EventStoreSubscriptionManager do
        doAnswer(invocation -> {
            requestCalls.add(invocation.getArgument(0));
            subscriber.requestEvents(invocation.getArgument(0));
            return null;
        }).when(subscription).request(anyLong());

        EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory = mock(EventStoreUnitOfWorkFactory.class);
        when(unitOfWorkFactory.withUnitOfWork(any(CheckedFunction.class))).thenAnswer(invocation -> ((CheckedFunction<Object, Object>) invocation.getArgument(0)).apply(null));
        var eventStore = mock(EventStore.class);
        when(eventStore.getUnitOfWorkFactory()).thenReturn(unitOfWorkFactory);
        when(eventStore.getEventStoreSubscriptionObserver()).thenReturn(mock(EventStoreSubscriptionObserver.class));

        subscriber = new BatchedPersistedEventSubscriber(handler,
                                                         subscription,
                                                         (event, failure) -> {
                                                             subscription.request(1);
                                                             onSkip.get().run();
                                                             skipped.incrementAndGet();
                                                         },
                                                         Retry.backoff(Long.MAX_VALUE, Duration.ofMinutes(1)).filter(IOExceptionUtil::isIOException),
                                                         eventStorePollingBatchSize,
                                                         eventStore,
                                                         maxBatchSize,
                                                         maxLatency,
                                                         SubscriptionErrorPolicy.skip()) {
            @Override
            List<PersistedEvent> takeCollectedEvents() {
                var events     = super.takeCollectedEvents();
                var afterwards = onceEventsAreTaken.getAndSet(null);
                if (afterwards != null) {
                    afterwards.run();
                }
                return events;
            }
        };
        subscriber.onSubscribe(new Subscription() {
            @Override
            public void request(long events) {
                requested.addAndGet(events);
            }

            @Override
            public void cancel() {
                // Nothing to cancel: the test delivers the events itself
            }
        });
    }
}
