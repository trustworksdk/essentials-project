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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.ActivityLeaseLostException;
import dk.trustworks.essentials.components.workflows.activity.ActivityToken;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import dk.trustworks.essentials.components.workflows.engine.TransitionLimits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Predicate;

import static dk.trustworks.essentials.components.workflows.persistence.ExternalFlow.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Phase 4 on PostgreSQL: claims, leases, heartbeats, deadlines, completion and asynchronous activities (G33-G45).
 * Every wait is on a latch or an awaitility condition; the short leases and timeouts only decide what times out, never
 * how long the test sleeps.
 */
class ExternalActivityIT extends AbstractWorkflowIT {
    static final Duration WAIT = Duration.ofSeconds(20);

    record LeaseRow(int attempt, String worker, Instant leaseUntil, String checkpoint) {
    }

    static final class Killed extends RuntimeException {
        Killed(Object point) {
            super("killed at " + point);
        }
    }

    private static String newKey(String test) {
        return test + "-" + UUID.randomUUID();
    }

    /** Starts an instance whose id is {@code key}; its attempts run {@code behaviour} */
    private WorkflowId start(Input input, Behaviour behaviour) {
        BEHAVIOURS.put(input.key(), behaviour);
        var id = WorkflowId.of(input.key());
        workflows.start(ExternalFlow.class, id, input);
        return id;
    }

    private WorkflowId startAsync(Input input, AsyncBehaviour behaviour) {
        ASYNC_BEHAVIOURS.put(input.key(), behaviour);
        var id = WorkflowId.of(input.key());
        workflows.start(ExternalFlow.class, id, input);
        return id;
    }

    private Optional<LeaseRow> leaseRow(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT attempt, worker, lease_until, checkpoint::text FROM wf_activity_leases WHERE type_name = :type AND workflow_id = :id")
                                     .bind("type", NAME.toString())
                                     .bind("id", id.toString())
                                     .map((rs, ctx) -> {
                                         var leaseUntil = rs.getTimestamp("lease_until");
                                         return new LeaseRow(rs.getInt("attempt"), rs.getString("worker"), leaseUntil == null ? null : leaseUntil.toInstant(),
                                                             rs.getString("checkpoint"));
                                     })
                                     .findOne());
    }

    private void awaitHistory(WorkflowId id, Predicate<List<HistoryEvent>> condition) {
        await().atMost(WAIT).until(() -> condition.test(history(NAME, id)));
    }

    private static Predicate<List<HistoryEvent>> has(Class<? extends HistoryEvent> type, int count) {
        return history -> history.stream().filter(type::isInstance).count() >= count;
    }

    private List<ActivityAttemptFailed> attemptFailures(WorkflowId id) {
        return history(NAME, id).stream().filter(ActivityAttemptFailed.class::isInstance).map(ActivityAttemptFailed.class::cast).toList();
    }

    private List<QueuedMessage> queuedMessages() {
        return durableQueues.getQueuedMessages(EventLogDurableWorkflows.queueName(NAME), DurableQueues.QueueingSortOrder.ASC, 0, 50);
    }

    private static boolean onActivityThread() {
        return Thread.currentThread().getName().startsWith("wf-activity-");
    }

    /** Waits for {@code latch} while keeping the attempt's lease alive */
    private static void holdWithHeartbeats(dk.trustworks.essentials.components.workflows.activity.ActivityContext ctx, CountDownLatch latch) throws InterruptedException {
        var deadline = System.nanoTime() + WAIT.toNanos();
        while (!latch.await(50, TimeUnit.MILLISECONDS)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("latch not released in time");
            }
            ctx.heartbeat(null);
        }
    }

    private static void awaitLatch(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
            throw new AssertionError("latch not released in time");
        }
    }

    // ------------------------------------------------------------------------------------------------ claim and lease

    @Test
    void an_attempt_runs_once_with_a_lease_row_and_the_row_goes_when_the_step_closes() throws Exception {
        startWorkflows(ExternalFlow.registry(), b -> b.setWorkerId("worker-1"));
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var runs = new AtomicInteger();
        var id = start(new Input(newKey("happy"), false, 60_000, 60_000, 3), (request, ctx) -> {
            runs.incrementAndGet();
            running.countDown();
            awaitLatch(release);
            return "done by attempt " + ctx.attempt() + " key " + ctx.idempotencyKey();
        });
        awaitLatch(running);
        awaitHistory(id, has(ActivityStarted.class, 1));
        var started = history(NAME, id).stream().filter(ActivityStarted.class::isInstance).map(ActivityStarted.class::cast).findFirst().orElseThrow();
        assertThat(started.attempt()).isEqualTo(1);
        assertThat(started.worker()).isEqualTo("worker-1");
        var row = leaseRow(id).orElseThrow();
        assertThat(row.attempt()).isEqualTo(1);
        assertThat(row.worker()).isEqualTo("worker-1");
        // TIMESTAMPTZ rounds to microseconds
        assertThat(Duration.between(started.leaseUntil(), row.leaseUntil()).abs()).isLessThanOrEqualTo(Duration.ofNanos(1_000));
        assertThat(row.checkpoint()).isNull();
        assertThat(queuedMessages()).singleElement().satisfies(m -> assertThat(m.getPayload()).isEqualTo(new ActivityDeadline(id, 0, STEP, 1)));

        release.countDown();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("done by attempt 1 key ExternalFlow:" + id + ":x");
        assertThat(runs).hasValue(1);
        assertThat(leaseRow(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    /**
     * A claim that waits for the instance's head row, here longer than its whole lease, counts the lease and the deadline
     * from after the wait: the step's only attempt is not timed out while it runs.
     */
    @Test
    void a_claims_lease_and_deadline_are_counted_from_after_the_wait_for_the_head_row() {
        var before = Instant.parse("2026-12-28T09:00:00Z");
        var after = before.plus(Duration.ofMinutes(5));
        var clock = new ExternalActivityEngineTest.MutableClock(before);
        startWorkflows(ExternalFlow.registry(), b -> b.setClock(clock));
        // no consumer runs while the instance is started, so its RunActivity stays queued until the head row is held
        workflows.stop();
        var release = new CountDownLatch(1);
        var id = start(new Input(newKey("lock-wait"), false, 60_000, 600_000, 1), (request, ctx) -> {
            awaitLatch(release);
            return "attempt " + ctx.attempt();
        });
        jdbi.useTransaction(holder -> {
            holder.createQuery("SELECT generation FROM wf_instance_heads WHERE type_name = :type AND workflow_id = :id FOR UPDATE")
                  .bind("type", NAME.toString())
                  .bind("id", id.toString())
                  .mapTo(Integer.class)
                  .one();
            workflows.start();
            await().atMost(WAIT).until(() -> holder.createQuery("SELECT count(*) FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid))")
                                                   .mapTo(Integer.class)
                                                   .one() > 0);
            clock.now = after;
        });

        awaitHistory(id, has(ActivityStarted.class, 1));
        var started = history(NAME, id).stream().filter(ActivityStarted.class::isInstance).map(ActivityStarted.class::cast).findFirst().orElseThrow();
        assertThat(started.at()).isEqualTo(after);
        assertThat(started.leaseUntil()).isEqualTo(after.plusSeconds(60));
        assertThat(leaseRow(id).orElseThrow().leaseUntil()).isEqualTo(after.plusSeconds(60));
        assertThat(queuedMessages()).singleElement().satisfies(m -> {
            assertThat(m.getPayload()).isEqualTo(new ActivityDeadline(id, 0, STEP, 1));
            assertThat(m.getNextDeliveryTimestamp()).as("the deadline is not due at once").isAfter(OffsetDateTime.now().plusSeconds(20));
        });

        release.countDown();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 1");
        assertThat(attemptFailures(id)).isEmpty();
    }

    @Test
    void no_pooled_connection_or_unit_of_work_is_held_while_an_activity_runs() throws Exception {
        startWorkflows(ExternalFlow.registry());
        // the queues keep connections of their own (a notification listener); the floor is what the pool holds when idle
        var idleFloor = new AtomicInteger(Integer.MAX_VALUE);
        var samples = new AtomicInteger();
        await().pollInterval(Duration.ofMillis(10)).atMost(WAIT).until(() -> {
            idleFloor.accumulateAndGet(pool.getHikariPoolMXBean().getActiveConnections(), Math::min);
            return samples.incrementAndGet() >= 50;
        });
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var unitOfWork = new AtomicReference<Boolean>();
        var id = start(new Input(newKey("pool"), false, 60_000, 60_000, 3), (request, ctx) -> {
            unitOfWork.set(unitOfWorkFactory.getCurrentUnitOfWork().isPresent());
            running.countDown();
            awaitLatch(release);
            return "ok";
        });
        awaitLatch(running);
        awaitHistory(id, has(ActivityStarted.class, 1));
        assertThat(unitOfWork).as("the activity runs without a unit of work").hasValue(false);
        // the queue consumers' polls take a connection for a moment; between them the pool is back at its idle floor,
        // which it never would be if the running attempt held a connection
        await().pollInterval(Duration.ofMillis(10)).atMost(WAIT).until(() -> pool.getHikariPoolMXBean().getActiveConnections() <= idleFloor.get());
        release.countDown();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
    }

    // ------------------------------------------------------------------------------------------------ leases and deadlines

    @Test
    void a_zombie_attempts_heartbeat_fails_and_its_late_result_is_ignored() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var zombieRunning = new CountDownLatch(1);
        var releaseZombie = new CountDownLatch(1);
        var secondRunning = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var leaseLost = new AtomicReference<Throwable>();
        var id = start(new Input(newKey("zombie"), false, 500, 60_000, 3), (request, ctx) -> {
            if (ctx.attempt() == 1) {
                zombieRunning.countDown();
                awaitLatch(releaseZombie);
                try {
                    ctx.heartbeat(new Progress(99));
                } catch (ActivityLeaseLostException e) {
                    leaseLost.set(e);
                }
                return "late";
            }
            secondRunning.countDown();
            holdWithHeartbeats(ctx, releaseSecond);
            return "on time";
        });
        awaitLatch(zombieRunning);
        // no heartbeat: the lease runs out, the attempt times out and attempt 2 is claimed while attempt 1 still runs
        awaitLatch(secondRunning);
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> {
            assertThat(f.attempt()).isEqualTo(1);
            assertThat(f.failure().timedOut()).isTrue();
            assertThat(f.failure().message()).contains("lease ran out");
        });
        assertThat(leaseRow(id).orElseThrow().attempt()).isEqualTo(2);

        releaseZombie.countDown();
        awaitHistory(id, has(FactIgnored.class, 1));
        assertThat(leaseLost.get()).isInstanceOf(ActivityLeaseLostException.class);
        var ignored = history(NAME, id).stream().filter(FactIgnored.class::isInstance).map(FactIgnored.class::cast).findFirst().orElseThrow();
        assertThat(ignored.fact()).isEqualTo(new Fact.ActivityCompleted(STEP, "late"));
        assertThat(ignored.reason()).contains("attempt 1").contains("no longer current");
        assertThat(leaseRow(id).orElseThrow().checkpoint()).as("the zombie's checkpoint was refused").isNull();

        releaseSecond.countDown();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("on time");
        assertThat(leaseRow(id)).isEmpty();
    }

    private Optional<Boolean> leaseClosed(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT closed FROM wf_activity_leases WHERE type_name = :type AND workflow_id = :id")
                                     .bind("type", NAME.toString())
                                     .bind("id", id.toString())
                                     .mapTo(Boolean.class)
                                     .findOne());
    }

    @Test
    void a_finished_attempts_deadline_finds_its_row_closed_and_is_acknowledged_without_a_transition() {
        var workflows = startWorkflows(ExternalFlow.registry());
        var headLocks = new AtomicInteger();
        workflows.seams(point -> {
            if (point == TransitionSeams.Point.HEAD_LOCKED) {
                headLocks.incrementAndGet();
            }
        });
        // the deadline comes due 300 ms after the claim, after the attempt finished; the instance then waits for a signal
        var id = start(new Input(newKey("finished"), false, 300, 60_000, 3), (request, ctx) -> WAIT_FOR_SIGNAL);
        awaitHistory(id, has(ActivityCompleted.class, 1));
        var historySize = history(NAME, id).size();
        assertThat(leaseClosed(id)).as("the step closed: its row is closed, not deleted").contains(true);
        // the deadline message is acknowledged in the same transaction that handles it
        await().atMost(WAIT).until(() -> queued(NAME) == 0);
        assertThat(headLocks).as("start, claim and completion lock the head row; the deadline does not").hasValue(3);
        assertThat(history(NAME, id)).hasSize(historySize);
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.WAITING_SIGNAL);

        workflows.signal(NAME, id, "done");
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(leaseRow(id)).as("the closed row goes when the instance stops").isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_late_async_result_after_the_step_closed_is_ignored_with_the_row_closed() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var begun = new LinkedBlockingQueue<Integer>();
        var id = startAsync(new Input(newKey("async-closed"), true, 60_000, 60_000, 3), (request, ctx) -> begun.add(ctx.attempt()));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);
        awaitHistory(id, has(ActivityStarted.class, 1));
        workflows.completeActivity(new ActivityToken(NAME, id, 0, STEP, 1), WAIT_FOR_SIGNAL);
        assertThat(leaseClosed(id)).contains(true);

        var size = history(NAME, id).size();
        workflows.completeActivity(new ActivityToken(NAME, id, 0, STEP, 1), "again");
        assertThat(history(NAME, id)).hasSize(size + 1).last().isInstanceOf(FactIgnored.class);
        workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 1), Failure.of(new IllegalStateException("late")));
        assertThat(history(NAME, id)).as("one ignored answer per step and attempt").hasSize(size + 1);
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.WAITING_SIGNAL);
        assertThat(leaseClosed(id)).contains(true);
    }

    /** One token posted many times must not fill the history up to maxHistoryEvents, which would block the instance */
    @Test
    void an_answer_posted_many_times_is_recorded_as_ignored_once_per_attempt() throws Exception {
        startWorkflows(ExternalFlow.registry(), b -> b.setSnapshotEvery(1));
        var begun = new LinkedBlockingQueue<Integer>();
        var id = startAsync(new Input(newKey("async-replayed"), true, 60_000, 60_000, 3), (request, ctx) -> begun.add(ctx.attempt()));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);
        awaitHistory(id, has(ActivityStarted.class, 1));
        var current = new ActivityToken(NAME, id, 0, STEP, 1);
        var early = new ActivityToken(NAME, id, 0, STEP, 2);

        // the step is open, attempt 2 is not the current one
        for (int i = 0; i < 5; i++) {
            workflows.completeActivity(early, "early " + i);
        }
        assertThat(history(NAME, id)).filteredOn(FactIgnored.class::isInstance).hasSize(1);

        workflows.failActivity(current, new Failure(RuntimeException.class.getName(), "declined", false));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(2);
        awaitHistory(id, has(ActivityStarted.class, 2));
        workflows.completeActivity(early, WAIT_FOR_SIGNAL);
        assertThat(history(NAME, id)).as("attempt 2 is current now: its ignored early answer does not block the real one")
                                     .filteredOn(ActivityCompleted.class::isInstance).hasSize(1);

        // the step is closed: attempt 1 gets its one record, attempt 2 has its already
        for (int i = 0; i < 5; i++) {
            workflows.completeActivity(current, "late " + i);
            workflows.completeActivity(early, "late " + i);
        }
        assertThat(history(NAME, id)).filteredOn(FactIgnored.class::isInstance).hasSize(2);

        // the instance has stopped
        workflows.signal(NAME, id, "done");
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        workflows.completeActivity(current, "after the end");
        assertThat(history(NAME, id)).filteredOn(FactIgnored.class::isInstance).hasSize(2);
    }

    @Test
    void a_current_attempt_whose_lease_row_is_missing_still_times_out() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var id = start(new Input(newKey("missing-row"), false, 1_000, 60_000, 3), (request, ctx) -> {
            if (ctx.attempt() == 1) {
                running.countDown();
                awaitLatch(release);
                return "late";
            }
            return "attempt " + ctx.attempt();
        });
        awaitLatch(running);
        awaitHistory(id, has(ActivityStarted.class, 1));
        // G39: a current attempt with no row at all goes the locked way and times out
        jdbi.useHandle(h -> h.createUpdate("DELETE FROM wf_activity_leases WHERE type_name = :type AND workflow_id = :id")
                             .bind("type", NAME.toString()).bind("id", id.toString()).execute());
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        release.countDown();
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 2");
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> {
            assertThat(f.attempt()).isEqualTo(1);
            assertThat(f.failure().timedOut()).isTrue();
        });
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_live_attempt_past_its_lease_still_times_out_and_the_next_attempt_runs() {
        startWorkflows(ExternalFlow.registry());
        var release = new CountDownLatch(1);
        var id = start(new Input(newKey("live"), false, 300, 60_000, 3), (request, ctx) -> {
            if (ctx.attempt() == 1) {
                // runs on with no heartbeat until attempt 2 has been claimed
                awaitLatch(release);
                return "late";
            }
            release.countDown();
            return "attempt " + ctx.attempt();
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 2");
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> {
            assertThat(f.attempt()).isEqualTo(1);
            assertThat(f.failure().timedOut()).isTrue();
            assertThat(f.failure().message()).contains("lease ran out");
        });
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_worker_killed_after_its_claim_times_out_and_the_next_attempt_runs() {
        var workflows = startWorkflows(ExternalFlow.registry());
        var killed = new AtomicBoolean();
        workflows.seams(point -> {
            if (point == TransitionSeams.Point.CLAIM_COMMITTED && killed.compareAndSet(false, true)) {
                throw new Killed(point);
            }
        });
        var runs = new ConcurrentLinkedQueue<Integer>();
        var id = start(new Input(newKey("killed"), false, 500, 60_000, 3), (request, ctx) -> {
            runs.add(ctx.attempt());
            return "attempt " + ctx.attempt();
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(killed).isTrue();
        assertThat(runs).as("attempt 1 never ran").containsExactly(2);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 2");
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> {
            assertThat(f.attempt()).isEqualTo(1);
            assertThat(f.failure().timedOut()).isTrue();
        });
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_retried_attempt_resumes_from_the_last_checkpoint_including_a_throttled_one() {
        startWorkflows(ExternalFlow.registry());
        var resumedFrom = new AtomicReference<Optional<Progress>>();
        var id = start(new Input(newKey("checkpoint"), false, 30_000, 60_000, 3), (request, ctx) -> {
            if (ctx.attempt() == 1) {
                assertThat(ctx.lastCheckpoint(Progress.class)).isEmpty();
                ctx.heartbeat(new Progress(5));
                // within a third of the lease: throttled, so only the failure's fence writes it
                ctx.heartbeat(new Progress(7));
                throw new RuntimeException("the connection to the bank dropped");
            }
            resumedFrom.set(ctx.lastCheckpoint(Progress.class));
            // a heartbeat with no checkpoint keeps the stored one
            ctx.heartbeat(null);
            return "resumed";
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(resumedFrom.get()).contains(new Progress(7));
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> {
            assertThat(f.failure().exceptionType()).isEqualTo(RuntimeException.class.getName());
            assertThat(f.failure().timedOut()).isFalse();
        });
    }

    @Test
    void a_heartbeat_stores_its_checkpoint_in_the_lease_row() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var id = start(new Input(newKey("stored"), false, 60_000, 60_000, 3), (request, ctx) -> {
            ctx.heartbeat(new Progress(3));
            running.countDown();
            awaitLatch(release);
            return "ok";
        });
        awaitLatch(running);
        assertThat(leaseRow(id).orElseThrow().checkpoint()).isEqualTo("{\"done\": 3}");
        release.countDown();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
    }

    @Test
    void an_illegal_argument_exception_is_retried_per_the_retry_schedule_and_not_dead_lettered() {
        startWorkflows(ExternalFlow.registry());
        var id = start(new Input(newKey("iae"), false, 60_000, 60_000, 3), (request, ctx) -> {
            if (ctx.attempt() < 3) {
                throw new IllegalArgumentException("not yet, attempt " + ctx.attempt());
            }
            return "third time";
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("third time");
        assertThat(attemptFailures(id)).hasSize(2).allSatisfy(f -> assertThat(f.failure().exceptionType()).isEqualTo(IllegalArgumentException.class.getName()));
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_non_retryable_failure_fails_the_step_at_once() {
        startWorkflows(ExternalFlow.registry());
        var id = start(new Input(newKey("nonretryable"), false, 60_000, 60_000, 3), (request, ctx) -> {
            throw new IllegalStateException("the account is closed");
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);
        assertThat(attemptFailures(id)).isEmpty();
        assertThat(HistoryView.of(history(NAME, id)).stopReason()).hasValueSatisfying(r -> assertThat(r).contains("the account is closed"));
        assertThat(leaseRow(id)).isEmpty();
    }

    // ------------------------------------------------------------------------------------------------ asynchronous

    @Test
    void with_signing_keys_a_signed_token_completes_and_a_forged_unsigned_token_is_refused() throws Exception {
        var secret = new byte[32];
        new java.security.SecureRandom().nextBytes(secret);
        var keys = dk.trustworks.essentials.components.workflows.activity.ActivityTokenKeys.of(
                dk.trustworks.essentials.components.workflows.activity.ActivityTokenKeys.Key.of("k1", secret));
        startWorkflows(ExternalFlow.registry(), b -> b.setActivityTokenKeys(keys));
        var tokens = new LinkedBlockingQueue<String>();
        var id = startAsync(new Input(newKey("signed"), true, 60_000, 60_000, 3), (request, ctx) -> tokens.add(ctx.token().toString()));
        var handedOut = tokens.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(handedOut).startsWith("wt2.k1.");
        awaitHistory(id, has(ActivityStarted.class, 1));
        var size = history(NAME, id).size();

        // the guessable fields, right: the business key, generation 0, the step and attempt 1, but no signature
        var forged = ActivityToken.parse(new ActivityToken(NAME, id, 0, STEP, 1).toString());
        assertThatThrownBy(() -> workflows.completeActivity(forged, "forged")).isInstanceOf(IllegalArgumentException.class)
                                                                             .hasMessage(dk.trustworks.essentials.components.workflows.activity.ActivityTokenSigner.REFUSED);
        assertThatThrownBy(() -> workflows.failActivity(forged, Failure.of(new IllegalStateException("forged"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(history(NAME, id)).hasSize(size);
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isNotEqualTo(WorkflowInstanceStatus.COMPLETED);

        workflows.completeActivity(ActivityToken.parse(handedOut), "paid");
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("paid");
    }

    @Test
    void an_async_activity_completes_from_outside_and_stale_or_late_results_are_ignored() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var begun = new LinkedBlockingQueue<Integer>();
        var id = startAsync(new Input(newKey("async"), true, 60_000, 60_000, 3), (request, ctx) -> begun.add(ctx.attempt()));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);
        awaitHistory(id, has(ActivityStarted.class, 1));
        var started = history(NAME, id).stream().filter(ActivityStarted.class::isInstance).map(ActivityStarted.class::cast).findFirst().orElseThrow();
        assertThat(started.leaseUntil()).as("an async lease is the start-to-close timeout").isEqualTo(started.at().plusSeconds(60));

        workflows.completeActivity(new ActivityToken(NAME, id, 0, STEP, 2), "from the future");
        assertThat(history(NAME, id)).last().isInstanceOfSatisfying(FactIgnored.class, f -> assertThat(f.reason()).contains("attempt 2"));

        workflows.completeActivity(new ActivityToken(NAME, id, 0, STEP, 1), "paid");
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("paid");
        assertThat(leaseRow(id)).isEmpty();

        var size = history(NAME, id).size();
        workflows.completeActivity(new ActivityToken(NAME, id, 0, STEP, 1), "again");
        assertThat(history(NAME, id)).hasSize(size + 1).last().isInstanceOf(FactIgnored.class);
        assertThatThrownBy(() -> workflows.completeActivity(new ActivityToken(NAME, WorkflowId.of("missing-" + UUID.randomUUID()), 0, STEP, 1), "x"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not exist");
    }

    @Test
    void an_async_failure_follows_the_retry_schedule_and_matches_non_retryable_types_by_class_name() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var begun = new LinkedBlockingQueue<Integer>();
        var id = startAsync(new Input(newKey("async-fail"), true, 60_000, 60_000, 3), (request, ctx) -> begun.add(ctx.attempt()));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);
        awaitHistory(id, has(ActivityStarted.class, 1));
        // the caller's unit of work: rolled back, nothing is recorded
        assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 1), new Failure(RuntimeException.class.getName(), "declined", false));
            throw new RuntimeException("the caller's command failed");
        })).hasRootCauseMessage("the caller's command failed");
        assertThat(attemptFailures(id)).isEmpty();

        workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 1), new Failure(RuntimeException.class.getName(), "declined", false));
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> assertThat(f.attempt()).isEqualTo(1));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(2);
        awaitHistory(id, has(ActivityStarted.class, 2));

        workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 2), new Failure(IllegalStateException.class.getName(), "the card is blocked", false));
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
        assertThat(HistoryView.of(history(NAME, id)).stopReason()).hasValueSatisfying(r -> assertThat(r).contains("the card is blocked"));
        assertThat(leaseRow(id)).isEmpty();
    }

    /** A webhook passes on an error body of any size: it is cut, not refused, in every record of it and in the view */
    @Test
    void an_oversized_failure_from_outside_is_recorded_cut() throws Exception {
        var engine = startWorkflows(ExternalFlow.registry());
        var begun = new LinkedBlockingQueue<Integer>();
        var id = startAsync(new Input(newKey("async-big-failure"), true, 60_000, 60_000, 2), (request, ctx) -> begun.add(ctx.attempt()));
        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(1);
        awaitHistory(id, has(ActivityStarted.class, 1));
        var oversized = new Failure("T".repeat(10_000), "b".repeat(300_000), false);

        workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 1), oversized);
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> assertCut(f.failure(), oversized));

        assertThat(begun.poll(WAIT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(2);
        awaitHistory(id, has(ActivityStarted.class, 2));
        workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 2), oversized);
        assertThat(history(NAME, id)).filteredOn(ActivityFailed.class::isInstance).singleElement()
                                     .satisfies(e -> assertCut(((ActivityFailed) e).failure(), oversized));
        await().atMost(WAIT).until(() -> engine.queries().find(NAME, id).filter(row -> row.status() == WorkflowInstanceStatus.FAILED).isPresent());
        assertThat(engine.queries().find(NAME, id).orElseThrow().lastError()).hasSizeLessThan(5000).contains("[cut from 300000 characters]");

        workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 1), oversized);
        assertThat(history(NAME, id)).last().isInstanceOfSatisfying(FactIgnored.class, ignored -> assertCut(((Fact.ActivityFailed) ignored.fact()).failure(), oversized));
    }

    @Test
    void an_oversized_message_of_a_thrown_exception_is_recorded_cut() {
        startWorkflows(ExternalFlow.registry());
        var id = start(new Input(newKey("big-exception"), false, 60_000, 60_000, 1), (request, ctx) -> {
            throw new IllegalArgumentException("b".repeat(300_000));
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);
        var reported = new Failure(IllegalArgumentException.class.getName(), "b".repeat(300_000), false);
        assertThat(history(NAME, id)).filteredOn(ActivityFailed.class::isInstance).singleElement()
                                     .satisfies(e -> assertCut(((ActivityFailed) e).failure(), reported));
    }

    private static void assertCut(Failure recorded, Failure reported) {
        assertThat(recorded).isEqualTo(TransitionLimits.bounded(reported));
        assertThat(recorded.message()).hasSize(TransitionLimits.MAX_FAILURE_MESSAGE_LENGTH);
    }

    @Test
    void an_async_attempt_with_no_result_times_out_at_its_start_to_close_timeout_and_fails_after_max_attempts() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var begun = new LinkedBlockingQueue<Integer>();
        var id = startAsync(new Input(newKey("async-timeout"), true, 60_000, 500, 2), (request, ctx) -> begun.add(ctx.attempt()));
        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);
        assertThat(begun).containsExactly(1, 2);
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> {
            assertThat(f.failure().timedOut()).isTrue();
            assertThat(f.failure().message()).contains("start-to-close");
        });
        var failed = history(NAME, id).stream().filter(ActivityFailed.class::isInstance).map(ActivityFailed.class::cast).findFirst().orElseThrow();
        assertThat(failed.failure().timedOut()).isTrue();
        assertThat(leaseRow(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void only_an_async_activitys_result_is_recorded_from_outside() throws Exception {
        startWorkflows(ExternalFlow.registry());
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var id = start(new Input(newKey("not-async"), false, 60_000, 60_000, 3), (request, ctx) -> {
            running.countDown();
            awaitLatch(release);
            return "by the engine";
        });
        awaitLatch(running);
        awaitHistory(id, has(ActivityStarted.class, 1));
        var size = history(NAME, id).size();
        assertThatThrownBy(() -> workflows.completeActivity(new ActivityToken(NAME, id, 0, STEP, 1), "from outside"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Step 'x'").hasMessageContaining("'Test.External'");
        assertThatThrownBy(() -> workflows.failActivity(new ActivityToken(NAME, id, 0, STEP, 1), new Failure("x.Y", "from outside", false)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("'Test.External'");
        assertThat(history(NAME, id)).hasSize(size);
        release.countDown();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("by the engine");
    }

    // ------------------------------------------------------------------------------------------------ crash points

    @ParameterizedTest
    @ValueSource(strings = {"HEAD_LOCKED", "HISTORY_LOADED", "HISTORY_APPENDED", "LEASE_WRITTEN", "MESSAGES_ENQUEUED"})
    void a_claim_killed_at_any_point_commits_nothing_and_is_redelivered(String point) {
        var testThread = Thread.currentThread();
        var seamPoint = TransitionSeams.Point.valueOf(point);
        var armed = new AtomicBoolean(true);
        var killed = new CountDownLatch(1);
        var workflows = startWorkflows(ExternalFlow.registry(), b -> b.setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofSeconds(2), 5)));
        workflows.seams(reached -> {
            if (reached == seamPoint && Thread.currentThread() != testThread && !onActivityThread() && armed.compareAndSet(true, false)) {
                killed.countDown();
                throw new Killed(point);
            }
        });
        var runs = new AtomicInteger();
        var id = start(new Input(newKey("claim-" + point), false, 60_000, 60_000, 3), (request, ctx) -> "run " + runs.incrementAndGet());

        await().atMost(WAIT).until(() -> killed.getCount() == 0);
        await().atMost(WAIT).until(() -> queuedMessages().stream().anyMatch(m -> m.getRedeliveryAttempts() >= 1 && !m.isBeingDelivered()));
        assertThat(history(NAME, id)).hasSize(2).last().isInstanceOf(ActivityScheduled.class);
        assertThat(leaseRow(id)).isEmpty();
        assertThat(queuedMessages()).singleElement().satisfies(m -> assertThat(m.getPayload()).isEqualTo(new RunActivity(id, 0, STEP, 1)));
        assertThat(runs).hasValue(0);

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("run 1");
        assertThat(history(NAME, id)).filteredOn(ActivityStarted.class::isInstance).hasSize(1);
        assertThat(attemptFailures(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    /** F-457: every delivery of a waiting message locked the head row and loaded the history */
    @Test
    void messages_waiting_for_a_permit_run_no_transition_but_every_tenth_time_and_all_complete() throws Exception {
        var testThread = Thread.currentThread();
        var transitions = new AtomicInteger();
        var workflows = startWorkflows(ExternalFlow.registry(), b -> b.setMaxConcurrentActivities(1).setBackpressureDelay(Duration.ofMillis(10)));
        workflows.seams(reached -> {
            if (reached == TransitionSeams.Point.HEAD_LOCKED && !Thread.currentThread().equals(testThread) && !onActivityThread()) {
                transitions.incrementAndGet();
            }
        });
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ids = new ArrayList<WorkflowId>();
        try {
            ids.add(start(new Input(newKey("holds-the-permit"), false, 60_000, 60_000, 1), (request, ctx) -> {
                running.countDown();
                awaitLatch(release);
                return "done";
            }));
            awaitLatch(running);
            for (int i = 0; i < 4; i++) {
                ids.add(start(new Input(newKey("waits-" + i), false, 60_000, 60_000, 1), (request, ctx) -> "done"));
            }
            await().atMost(WAIT).until(() -> permitWaits().size() == 4 && permitWaits().stream().allMatch(waits -> waits > PermitWait.WAITS_PER_TRANSITION));

            var ran = transitions.get();
            var waits = permitWaits();
            assertThat(ran).as("the holder's claim, and per waiting message its first delivery and its 10th wait").isGreaterThanOrEqualTo(1 + 4 * 2);
            assertThat(ran).as("transitions of messages that waited %s times", waits)
                           .isLessThanOrEqualTo(1 + waits.stream().mapToInt(w -> 1 + w / PermitWait.WAITS_PER_TRANSITION).sum());
        } finally {
            release.countDown();
        }
        ids.forEach(id -> awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED));
        assertThat(deadLetters(NAME)).isZero();
    }

    private List<Integer> permitWaits() {
        return queuedMessages().stream()
                               .filter(m -> m.getPayload() instanceof RunActivity)
                               .map(m -> EventLogDurableWorkflows.waits(m.getMetaData(), EventLogDurableWorkflows.PERMIT_WAITS_METADATA_KEY))
                               .toList();
    }

    @Test
    void a_claim_whose_transition_fails_after_its_body_gives_the_permit_back() {
        var testThread = Thread.currentThread();
        var armed = new AtomicBoolean(true);
        // one permit in all: were the failed claim to keep it, no later claim would get one
        var workflows = startWorkflows(ExternalFlow.registry(), b -> b.setMaxConcurrentActivities(1).setBackpressureDelay(Duration.ofMillis(50)));
        workflows.seams(reached -> {
            if (reached == TransitionSeams.Point.MESSAGES_ENQUEUED && !Thread.currentThread().equals(testThread) && !onActivityThread() && armed.compareAndSet(true, false)) {
                // the claim is complete; the transition's own release of its savepoint then fails in PostgreSQL
                current().handle().execute("RELEASE SAVEPOINT wf_transition");
            }
        });
        var id = start(new Input(newKey("release-fails"), false, 60_000, 60_000, 3), (request, ctx) -> "attempt " + ctx.attempt());

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(armed).as("the savepoint was taken away from one claim").isFalse();
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 1");
        assertThat(history(NAME, id)).as("the failed claim recorded nothing").filteredOn(ActivityStarted.class::isInstance).hasSize(1);
        assertThat(attemptFailures(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_claim_whose_commit_fails_gives_the_permit_back() {
        jdbi.useHandle(h -> h.execute("CREATE TABLE refuses_commit (id INT UNIQUE DEFERRABLE INITIALLY DEFERRED)"));
        var armed = new AtomicBoolean(true);
        // one permit in all: were the claim whose commit failed to keep it, no later claim would get one
        var workflows = startWorkflows(ExternalFlow.registry(), b -> b.setMaxConcurrentActivities(1).setBackpressureDelay(Duration.ofMillis(50)));
        workflows.seams(reached -> {
            if (reached == TransitionSeams.Point.LEASE_WRITTEN && armed.compareAndSet(true, false)) {
                // PostgreSQL checks the deferred constraint at the commit, and refuses it
                current().handle().execute("INSERT INTO refuses_commit VALUES (1), (1)");
            }
        });
        var id = start(new Input(newKey("commit-fails"), false, 60_000, 60_000, 3), (request, ctx) -> "attempt " + ctx.attempt());

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(armed).as("the commit of one claim was refused").isFalse();
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 1");
        assertThat(history(NAME, id)).as("the failed claim recorded nothing").filteredOn(ActivityStarted.class::isInstance).hasSize(1);
        assertThat(attemptFailures(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD_LOCKED", "HISTORY_LOADED", "HISTORY_APPENDED", "MESSAGES_ENQUEUED"})
    void a_completion_killed_at_any_point_commits_nothing_and_is_retried_in_process(String point) throws Exception {
        var seamPoint = TransitionSeams.Point.valueOf(point);
        var reached = new AtomicInteger();
        var observed = new CountDownLatch(1);
        var retrying = new CountDownLatch(1);
        var workflows = startWorkflows(ExternalFlow.registry());
        workflows.seams(at -> {
            if (at != seamPoint || !onActivityThread()) {
                return;
            }
            switch (reached.incrementAndGet()) {
                case 1 -> throw new Killed(point);
                case 2 -> {
                    // the in-process retry: hold it until the test has seen that the killed try left nothing behind
                    retrying.countDown();
                    try {
                        awaitLatch(observed);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                default -> {
                }
            }
        });
        var id = start(new Input(newKey("complete-" + point), false, 60_000, 60_000, 3), (request, ctx) -> "attempt " + ctx.attempt());

        awaitLatch(retrying);
        assertThat(history(NAME, id)).hasSize(3).last().isInstanceOf(ActivityStarted.class);
        assertThat(leaseRow(id)).hasValueSatisfying(row -> assertThat(row.attempt()).isEqualTo(1));
        assertThat(queuedMessages()).singleElement().satisfies(m -> assertThat(m.getPayload()).isEqualTo(new ActivityDeadline(id, 0, STEP, 1)));
        observed.countDown();

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 1");
        assertThat(history(NAME, id)).filteredOn(e -> e instanceof HistoryEvent.ActivityCompleted).hasSize(1);
        assertThat(leaseRow(id)).isEmpty();
    }

    @Test
    void a_completion_that_keeps_failing_is_left_to_the_deadline_and_the_attempt_runs_again() {
        var workflows = startWorkflows(ExternalFlow.registry());
        var kills = new AtomicInteger();
        workflows.seams(at -> {
            // every try of attempt 1's completion: the first one and the three in-process retries (G43)
            if (at == TransitionSeams.Point.HISTORY_APPENDED && onActivityThread() && kills.get() < 1 + ActivityAttempts.COMPLETION_RETRY_DELAYS.size()) {
                kills.incrementAndGet();
                throw new Killed(at);
            }
        });
        var runs = new ConcurrentLinkedQueue<Integer>();
        var id = start(new Input(newKey("complete-lost"), false, 500, 60_000, 3), (request, ctx) -> {
            runs.add(ctx.attempt());
            return "attempt " + ctx.attempt();
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(kills).hasValue(4);
        assertThat(runs).containsExactly(1, 2);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("attempt 2");
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> assertThat(f.failure().timedOut()).isTrue());
    }

    // ------------------------------------------------------------------------------------------------ shutdown (G45)

    @Test
    void stop_lets_a_running_attempt_finish_and_record_its_result_within_the_grace_period() throws Exception {
        var workflows = startWorkflows(ExternalFlow.registry(), b -> b.setShutdownGracePeriod(Duration.ofSeconds(30)));
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var id = start(new Input(newKey("grace"), false, 60_000, 60_000, 3), (request, ctx) -> {
            running.countDown();
            awaitLatch(release);
            interrupted.set(Thread.currentThread().isInterrupted());
            return "finished during shutdown";
        });
        awaitLatch(running);
        awaitHistory(id, has(ActivityStarted.class, 1));
        var stopper = Thread.ofVirtual().start(workflows::stop);
        await().atMost(WAIT).until(() -> !workflows.isTakingActivities());
        assertThat(stopper.isAlive()).as("stop() waits for the running attempt").isTrue();
        release.countDown();
        stopper.join(WAIT);
        assertThat(stopper.isAlive()).isFalse();
        assertThat(interrupted).isFalse();
        assertThat(HistoryView.of(history(NAME, id)).status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("finished during shutdown");
    }

    @Test
    void stop_interrupts_an_attempt_still_running_after_the_grace_period_and_it_times_out_after_a_restart() throws Exception {
        var workflows = startWorkflows(ExternalFlow.registry(), b -> b.setShutdownGracePeriod(Duration.ofMillis(100)));
        var running = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var runs = new ConcurrentLinkedQueue<Integer>();
        var id = start(new Input(newKey("abandoned"), false, 1_000, 60_000, 3), (request, ctx) -> {
            runs.add(ctx.attempt());
            if (ctx.attempt() == 1) {
                running.countDown();
                try {
                    holdWithHeartbeats(ctx, new CountDownLatch(1));
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    throw e;
                }
            }
            return "attempt " + ctx.attempt();
        });
        awaitLatch(running);
        awaitHistory(id, has(ActivityStarted.class, 1));
        workflows.stop();
        awaitLatch(interrupted);
        assertThat(history(NAME, id)).as("the interrupted attempt's outcome is not recorded").last().isInstanceOf(ActivityStarted.class);

        workflows.start();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(runs).containsExactly(1, 2);
        assertThat(attemptFailures(id)).singleElement().satisfies(f -> assertThat(f.failure().timedOut()).isTrue());
    }
}
