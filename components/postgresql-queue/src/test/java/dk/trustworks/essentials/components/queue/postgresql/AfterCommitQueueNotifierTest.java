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

package dk.trustworks.essentials.components.queue.postgresql;

import dk.trustworks.essentials.components.foundation.messaging.queue.QueueName;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

class AfterCommitQueueNotifierTest {
    private AfterCommitQueueNotifier notifier;

    @AfterEach
    void stopNotifier() {
        if (notifier != null) {
            notifier.stop();
        }
    }

    @Test
    void queue_names_handed_over_while_a_send_is_under_way_go_out_together_in_the_next_send() throws Exception {
        var sends        = new LinkedBlockingQueue<List<String>>();
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        notifier = new AfterCommitQueueNotifier("test-notifier", queueNames -> {
            sends.add(List.copyOf(queueNames));
            if (sends.size() == 1) {
                firstStarted.countDown();
                await(releaseFirst);
            }
        });
        notifier.start();

        notifier.queued(QueueName.of("a"));
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        // Eight producers' commits while the first send blocks
        for (var producer = 0; producer < 8; producer++) {
            notifier.queued(QueueName.of(producer % 2 == 0 ? "a" : "b"));
        }
        notifier.queued(QueueName.of("c"));
        releaseFirst.countDown();

        assertThat(sends.poll(5, TimeUnit.SECONDS)).containsExactly("a");
        assertThat(sends.poll(5, TimeUnit.SECONDS)).containsExactlyInAnyOrder("a", "b", "c");
        assertThat(sends.poll(200, TimeUnit.MILLISECONDS)).as("nothing left to send").isNull();
        assertThat(notifier.sends()).isEqualTo(2);
    }

    @Test
    void a_failed_send_is_swallowed_and_the_notifier_keeps_sending() throws Exception {
        var sends = new LinkedBlockingQueue<List<String>>();
        var calls = new ArrayList<List<String>>();
        notifier = new AfterCommitQueueNotifier("test-notifier", queueNames -> {
            synchronized (calls) {
                calls.add(List.copyOf(queueNames));
                if (calls.size() == 1) {
                    throw new IllegalStateException("database is down");
                }
            }
            sends.add(List.copyOf(queueNames));
        });
        notifier.start();

        notifier.queued(QueueName.of("lost"));
        waitUntil(() -> notifier.failedSends() == 1);
        notifier.queued(QueueName.of("sent"));

        assertThat(sends.poll(5, TimeUnit.SECONDS)).containsExactly("sent");
        assertThat(notifier.isRunning()).isTrue();
        assertThat(notifier.failedSends()).isEqualTo(1);
    }

    @Test
    void stop_sends_what_is_pending_before_the_thread_ends() throws Exception {
        var sends        = new LinkedBlockingQueue<List<String>>();
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        notifier = new AfterCommitQueueNotifier("test-notifier", queueNames -> {
            sends.add(List.copyOf(queueNames));
            if (sends.size() == 1) {
                firstStarted.countDown();
                await(releaseFirst);
            }
        });
        notifier.start();
        notifier.queued(QueueName.of("first"));
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        notifier.queued(QueueName.of("pending"));

        var stopped = CompletableFuture.runAsync(notifier::stop);
        // stop() waits for the send under way and the one for "pending"
        Thread.sleep(100);
        assertThat(stopped).isNotDone();
        releaseFirst.countDown();
        stopped.get(5, TimeUnit.SECONDS);

        assertThat(sends).containsExactly(List.of("first"), List.of("pending"));
        assertThat(notifier.isRunning()).isFalse();
    }

    @Test
    void queue_names_handed_over_while_stopped_are_sent_after_the_next_start() throws Exception {
        var sends = new LinkedBlockingQueue<List<String>>();
        notifier = new AfterCommitQueueNotifier("test-notifier", queueNames -> sends.add(List.copyOf(queueNames)));
        notifier.queued(QueueName.of("early"));
        assertThat(sends).isEmpty();

        notifier.start();
        assertThat(sends.poll(5, TimeUnit.SECONDS)).containsExactly("early");
    }

    @Test
    void a_thread_left_behind_by_a_timed_out_stop_ends_after_its_send_and_never_drains_beside_the_next_one() throws Exception {
        var firstStarted   = new CountDownLatch(1);
        var releaseFirst   = new CountDownLatch(1);
        var sendingThreads = new LinkedBlockingQueue<Thread>();
        var calls          = new java.util.concurrent.atomic.AtomicInteger();
        notifier = new AfterCommitQueueNotifier("test-notifier", queueNames -> {
            sendingThreads.add(Thread.currentThread());
            if (calls.incrementAndGet() == 1) {
                firstStarted.countDown();
                await(releaseFirst);
            }
        }, () -> {
        }, Duration.ofMinutes(5), Duration.ofMillis(50));
        notifier.start();
        notifier.queued(QueueName.of("stuck"));
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        var oldThread = sendingThreads.take();

        // The send blocks past the join timeout: stop() gives up on the thread
        notifier.stop();
        assertThat(oldThread.isAlive()).isTrue();
        notifier.start();

        releaseFirst.countDown();
        oldThread.join(5_000);
        assertThat(oldThread.isAlive()).as("the abandoned thread ends after its send").isFalse();

        // Only the new thread drains from now on
        for (var i = 0; i < 3; i++) {
            notifier.queued(QueueName.of("q" + i));
            var sender = sendingThreads.poll(5, TimeUnit.SECONDS);
            assertThat(sender).isNotNull().isNotSameAs(oldThread);
        }
        assertThat(notifier.isRunning()).isTrue();
    }

    @Test
    void the_periodic_check_runs_when_the_thread_starts() throws Exception {
        var checked = new CountDownLatch(1);
        notifier = new AfterCommitQueueNotifier("test-notifier", queueNames -> {
        }, checked::countDown, Duration.ofMinutes(5), Duration.ofSeconds(5));
        notifier.start();
        assertThat(checked.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not met within 5 s");
            }
            Thread.sleep(5);
        }
    }
}
