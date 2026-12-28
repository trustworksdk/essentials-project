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
 * How many events {@link BatchedPersistedEventSubscriber} has requested but not handled yet. Mocks only: the test plays
 * the event store, and delivers no more events than the subscriber has requested.
 */
class BatchedPersistedEventSubscriberDemandTest {
    private static final SubscriberId  SUBSCRIBER_ID = SubscriberId.of("DemandSubscriber");
    private static final AggregateType ORDERS        = AggregateType.of("Orders");
    private static final Duration      MAX_LATENCY   = Duration.ofMillis(5);

    private final AtomicLong    requested       = new AtomicLong();
    private final AtomicInteger skipped         = new AtomicInteger();
    private final List<Integer> handledBatches  = new CopyOnWriteArrayList<>();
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

    private long outstanding() {
        return requested.get() - delivered;
    }

    private void deliver(int events) {
        for (var i = 0; i < events; i++) {
            delivered++;
            var event = mock(PersistedEvent.class);
            when(event.globalEventOrder()).thenReturn(GlobalEventOrder.of(delivered));
            subscriber.onNext(event);
        }
    }

    private void awaitHandledBatches(int batches) {
        Awaitility.await().pollInterval(Duration.ofMillis(2)).until(() -> handledBatches.size() == batches);
    }

    @SuppressWarnings("unchecked")
    private void subscribe(int eventStorePollingBatchSize, int maxBatchSize, BatchedPersistedEventHandler handler) {
        var subscription = mock(EventStoreSubscription.class);
        when(subscription.subscriberId()).thenReturn(SUBSCRIBER_ID);
        when(subscription.aggregateType()).thenReturn(ORDERS);
        when(subscription.currentResumePoint()).thenReturn(Optional.of(new SubscriptionResumePoint(SUBSCRIBER_ID,
                                                                                                    ORDERS,
                                                                                                    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,
                                                                                                    OffsetDateTime.now())));
        // What the subscriptions of the EventStoreSubscriptionManager do
        doAnswer(invocation -> {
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
                                                             skipped.incrementAndGet();
                                                         },
                                                         Retry.backoff(Long.MAX_VALUE, Duration.ofMinutes(1)).filter(IOExceptionUtil::isIOException),
                                                         eventStorePollingBatchSize,
                                                         eventStore,
                                                         maxBatchSize,
                                                         MAX_LATENCY,
                                                         SubscriptionErrorPolicy.skip());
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
