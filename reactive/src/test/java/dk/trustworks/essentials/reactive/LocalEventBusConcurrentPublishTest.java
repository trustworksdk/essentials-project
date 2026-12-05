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

package dk.trustworks.essentials.reactive;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrent publishes to a {@link LocalEventBus} with an async subscriber must never park the publishing thread.
 * <p>
 * Reactor's multicast sink fails a {@code tryEmitNext} that overlaps another one with {@code FAIL_NON_SERIALIZED}.
 * {@link LocalEventBus} used to treat that like an overflow and park the publisher for 100, 200, 400 ... ms before
 * retrying, so every collision between two publishing threads cost the loser at least 100 ms. Emits into the sink are
 * now serialized, so a publish only ever waits for another thread's (microsecond) emit.
 */
class LocalEventBusConcurrentPublishTest {
    private static final int NUMBER_OF_THREADS          = 8;
    private static final int NUMBER_OF_EVENTS_PER_THREAD = 500;
    /**
     * The old code parked at least 100 ms on every collision. The bound is generous against GC/JIT hiccups on a busy
     * build machine, yet still well below a single park.
     */
    private static final long MAX_ALLOWED_PUBLISH_MILLIS = 50;

    private LocalEventBus localEventBus;

    @AfterEach
    void tearDown() {
        if (localEventBus != null) {
            localEventBus.stop();
        }
    }

    @Test
    void concurrent_publishes_never_park_the_publisher_and_deliver_every_event_in_per_publisher_order() throws Exception {
        var errors = new CopyOnWriteArrayList<Exception>();
        localEventBus = LocalEventBus.builder()
                                     .busName("ConcurrentPublish")
                                     .parallelThreads(2)
                                     // Large enough that FAIL_OVERFLOW (whose backoff is intentional) can never occur
                                     .backpressureBufferSize(NUMBER_OF_THREADS * NUMBER_OF_EVENTS_PER_THREAD * 2)
                                     .onErrorHandler((failingSubscriber, event, exception) -> errors.add(exception))
                                     .build();

        var received = new ConcurrentLinkedQueue<PublishedEvent>();
        localEventBus.addAsyncSubscriber(event -> received.add((PublishedEvent) event));

        var maxPublishNanos = new AtomicLong();
        var startGate       = new CountDownLatch(1);
        var executor        = Executors.newFixedThreadPool(NUMBER_OF_THREADS);
        try {
            var futures = new ArrayList<Future<?>>();
            for (int t = 0; t < NUMBER_OF_THREADS; t++) {
                int publisher = t;
                futures.add(executor.submit(() -> {
                    startGate.await();
                    for (int i = 0; i < NUMBER_OF_EVENTS_PER_THREAD; i++) {
                        long start = System.nanoTime();
                        localEventBus.publish(new PublishedEvent(publisher, i));
                        long elapsed = System.nanoTime() - start;
                        maxPublishNanos.accumulateAndGet(elapsed, Math::max);
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (var future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        var expectedTotal = NUMBER_OF_THREADS * NUMBER_OF_EVENTS_PER_THREAD;
        Awaitility.await()
                  .atMost(Duration.ofSeconds(10))
                  .untilAsserted(() -> assertThat(received).hasSize(expectedTotal));

        assertThat(errors).isEmpty();
        assertThat(new HashSet<>(received)).hasSize(expectedTotal);

        // Events from one publisher thread must reach the subscriber in the order that thread published them
        var lastSequencePerPublisher = new HashMap<Integer, Integer>();
        for (var event : received) {
            var previous = lastSequencePerPublisher.put(event.publisher(), event.sequence());
            assertThat(event.sequence())
                    .as("publisher %d", event.publisher())
                    .isEqualTo(previous == null ? 0 : previous + 1);
        }

        assertThat(TimeUnit.NANOSECONDS.toMillis(maxPublishNanos.get()))
                .as("slowest single publish() in ms - a FAIL_NON_SERIALIZED park costs at least 100 ms")
                .isLessThan(MAX_ALLOWED_PUBLISH_MILLIS);
    }

    private record PublishedEvent(int publisher, int sequence) {
    }
}
