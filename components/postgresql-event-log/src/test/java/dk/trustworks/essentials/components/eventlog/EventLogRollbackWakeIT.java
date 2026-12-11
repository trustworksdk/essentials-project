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
package dk.trustworks.essentials.components.eventlog;

import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * The rollback wake: a unit of work that appended to a type and rolled back tells the engine, through
 * {@link EventLog#commitCallback()}'s {@code afterRollback}, so the type's reader probes for the dead hole at once instead
 * of on the hole probe clock ({@link EventLogSettings#holeProbeWaitMax()}). Default settings apart from the backstop, so
 * the hole probe clock is the production one.
 * <ul>
 *     <li>the latency from a rollback to a {@code CONTIGUOUS} subscriber delivering a later commit above the hole
 *     (printed; the gate on it is loose, the numbers are the measurement)</li>
 *     <li>a rollback wake moves no reader state: a hint for a transaction that is still running retires nothing
 *     (mutant {@link WatermarkMutant#ROLLBACK_WAKE_RETIRES_HOLES})</li>
 *     <li>a burst of rollbacks costs a bounded number of running-set reads, not one per rollback</li>
 *     <li>the commit-only path is unchanged: its running-set reads over a fixed run are printed for comparison</li>
 * </ul>
 */
class EventLogRollbackWakeIT extends AbstractSubscriptionIT {
    static final EventLogSettings DEFAULTS = EventLogSettings.defaults()
                                                             .withProgressSaveInterval(Duration.ZERO)
                                                             .withParkedRetry(Duration.ofHours(1), Duration.ofHours(1));
    static final int              ROUNDS   = 40;

    @Test
    void a_rollback_lets_the_contiguous_subscriber_deliver_the_commit_above_its_hole_at_once() throws Exception {
        restartEventLog(dataSource, DEFAULTS);
        var recorder = new Recorder();
        subscribe(Subscription.SubscriptionSpec.periodic(new ProgressStore.Key("contiguous", TYPE, "node-1"), 1, ConsistencyMode.CONTIGUOUS, recorder, TestSeams.NONE));
        awaitTrue(() -> reads.attaches.get() >= 1);
        var unitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(dataSource));
        var callback          = eventLog.commitCallback();
        var random            = new Random(42);
        var latencies         = new ArrayList<Long>();

        for (var round = 0; round < ROUNDS; round++) {
            // Decorrelate from the probe clock
            Thread.sleep(50 + random.nextInt(150));
            var id = "r" + round;
            var cid = "c" + round;
            assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(unitOfWork -> {
                eventLog.append(unitOfWork.handle().getConnection(), AppendRequest.withoutExpectedOrder(TYPE, id, events("E", 1)));
                unitOfWork.registerLifecycleCallbackForResource(TYPE, callback);
                throw new IllegalStateException("roll back");
            })).isInstanceOf(RuntimeException.class);
            var rolledBack = System.nanoTime();
            var committed = unitOfWorkFactory.withUnitOfWork(unitOfWork -> {
                unitOfWork.registerLifecycleCallbackForResource(TYPE, callback);
                return eventLog.append(unitOfWork.handle().getConnection(), List.of(AppendRequest.withoutExpectedOrder(TYPE, cid, events("E", 1))));
            }).getFirst().events().getFirst().globalOrder();
            await().atMost(WAIT).pollInterval(Duration.ofMillis(1)).until(() -> recorder.deliveredOrder(committed));
            latencies.add(TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - rolledBack));
        }

        Collections.sort(latencies);
        var p50 = latencies.get(latencies.size() / 2);
        var p90 = latencies.get(latencies.size() * 9 / 10);
        var max = latencies.getLast();
        System.out.printf("ROLLBACK-WAKE latency rollback->CONTIGUOUS delivery over %d rounds: p50 %.1f ms, p90 %.1f ms, max %.1f ms%n",
                          ROUNDS, p50 / 1000.0, p90 / 1000.0, max / 1000.0);
        assertThat(recorder.delivered).extracting(StoredEvent::aggregateId).allMatch(id -> id.startsWith("c"));
        assertThat(Duration.ofNanos(p50 * 1000)).as("p50 well under holeProbeWaitMax").isLessThan(DEFAULTS.holeProbeWaitMax().dividedBy(2));
    }

    @Test
    void a_rollback_wake_for_a_still_running_writer_retires_nothing() throws Exception {
        assertThat(retiredByLyingRollbackWake(null)).isFalse();
    }

    @Test
    void must_fail_a_rollback_wake_retires_the_holes() throws Exception {
        assertThat(retiredByLyingRollbackWake(WatermarkMutant.ROLLBACK_WAKE_RETIRES_HOLES)).isTrue();
    }

    /**
     * A writer holds a value open; a commit above it leaves a hole the {@code CONTIGUOUS} subscriber holds at. Then a
     * rollback wake arrives for the type although the writer is still running (another transaction rolled back, or a
     * wrong hint).
     *
     * @return whether the commit above the hole was delivered while the holder was still open
     */
    private boolean retiredByLyingRollbackWake(WatermarkMutant mutant) throws Exception {
        restartEventLog(dataSource, DEFAULTS);
        var recorder = new Recorder();
        subscribe(Subscription.SubscriptionSpec.periodic(new ProgressStore.Key("contiguous", TYPE, "node-1"), 1, ConsistencyMode.CONTIGUOUS, recorder,
                                                         new TestSeams(mutant == null ? Set.of() : Set.of(mutant), TestSeams.Hooks.NONE, null)));
        awaitTrue(() -> reads.attaches.get() >= 1);
        var holder = openAppend("holder", 1);
        var above  = commitAppend("above", 1);
        eventLog.afterCommit(List.of(TYPE));
        awaitTrue(() -> !eventLog.reader(TYPE).state().candidates().isEmpty());

        var probes = reads.combinedReads.get();
        eventLog.afterRollback(List.of(TYPE));
        var delivered = deliveredWithin(recorder, above);
        if (!delivered) {
            assertThat(reads.combinedReads.get() - probes).as("the rollback wake's probes ran").isGreaterThanOrEqualTo(2);
            assertThat(eventLog.reader(TYPE).state().holes()).contains(holder.globalOrder());
            holder.commit();
            eventLog.afterCommit(List.of(TYPE));
            awaitDelivered(recorder, holder.globalOrder(), above);
            assertThat(recorder.delivered).extracting(StoredEvent::globalOrder).containsExactly(holder.globalOrder(), above);
        } else {
            holder.rollback();
        }
        return delivered;
    }

    @Test
    void a_burst_of_rollbacks_costs_a_bounded_number_of_running_set_reads() throws Exception {
        restartEventLog(dataSource, DEFAULTS.withBackstopInterval(Duration.ofSeconds(30)));
        var recorder = new Recorder();
        subscribe(Subscription.SubscriptionSpec.periodic(new ProgressStore.Key("contiguous", TYPE, "node-1"), 1, ConsistencyMode.CONTIGUOUS, recorder, TestSeams.NONE));
        awaitTrue(() -> reads.attaches.get() >= 1);
        // Quiet: no hole, no candidate
        var first = commitAppend("first", 1);
        eventLog.afterCommit(List.of(TYPE));
        awaitDelivered(recorder, first);
        await().atMost(WAIT).until(() -> !eventLog.reader(TYPE).holesWaiting());

        var probes = reads.combinedReads.get();
        for (var k = 0; k < 200; k++) {
            eventLog.afterRollback(List.of(TYPE));
        }
        Thread.sleep(300);
        assertThat(reads.combinedReads.get() - probes).as("no hole: a rollback wake reads the tail only").isZero();

        // A real rollback above the cursor, then a commit above it: the hole costs its two probes and no more
        var rolledBack = openAppend("rolled-back", 1);
        rolledBack.rollback();
        for (var k = 0; k < 200; k++) {
            eventLog.afterRollback(List.of(TYPE));
        }
        var above = commitAppend("above", 1);
        eventLog.afterCommit(List.of(TYPE));
        awaitDelivered(recorder, above);
        Thread.sleep(300);
        assertThat(reads.combinedReads.get() - probes).as("one candidate made and retired").isLessThanOrEqualTo(3);
    }

    /**
     * The commit-only path: 8 writers commit with {@code afterCommit} for a fixed time, no rollback; prints the
     * running-set reads per second for comparison before and after the rollback wake
     */
    @Test
    void commit_only_running_set_reads_over_a_fixed_run() throws Exception {
        restartEventLog(dataSource, DEFAULTS);
        var recorder = new Recorder();
        subscribe(Subscription.SubscriptionSpec.periodic(new ProgressStore.Key("contiguous", TYPE, "node-1"), 1, ConsistencyMode.CONTIGUOUS, recorder, TestSeams.NONE));
        awaitTrue(() -> reads.attaches.get() >= 1);
        var run      = Duration.ofSeconds(3);
        var before   = reads.combinedReads.get();
        var all      = reads.reads.get();
        var deadline = System.nanoTime() + run.toNanos();
        var commits  = new AtomicLong();
        try (var writers = Executors.newFixedThreadPool(8)) {
            for (var w = 0; w < 8; w++) {
                var id = "w" + w;
                writers.submit(() -> {
                    while (System.nanoTime() < deadline) {
                        commitAppend(id, 1);
                        eventLog.afterCommit(List.of(TYPE));
                        commits.incrementAndGet();
                        Thread.sleep(2);
                    }
                    return null;
                });
            }
        }
        var probes = reads.combinedReads.get() - before;
        var total  = reads.reads.get() - all;
        System.out.printf("ROLLBACK-WAKE commit-only run %d s: %d commits, %d reads, %d running-set reads (%.1f per s, %.4f per commit)%n",
                          run.toSeconds(), commits.get(), total, probes, probes / (double) run.toSeconds(), probes / (double) commits.get());
        assertThat(commits.get()).isPositive();
    }
}
