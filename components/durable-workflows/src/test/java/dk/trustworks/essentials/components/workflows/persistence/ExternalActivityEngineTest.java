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

import dk.trustworks.essentials.components.foundation.messaging.queue.MessageMetaData;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

/**
 * Phase 4's pure parts: attempt rules (G37, G39, G43), the executor's permits (G36) and the heartbeat (G38).
 */
class ExternalActivityEngineTest {
    static final Instant AT   = Instant.parse("2026-12-14T09:00:00Z");
    static final StepId  STEP = StepId.of("charge");

    static class Base extends RuntimeException {}

    static class Sub extends Base {}

    record Progress(int done) {}

    @Test
    void a_deadline_is_cheap_only_for_a_closed_fenced_or_taken_over_lease_row() {
        // closed with the step
        assertThat(ActivityAttempts.attemptClosed(Optional.of(new ActivityLeases.Lease(1, null, true)), 1)).isTrue();
        // the row was taken over by a later attempt's claim
        assertThat(ActivityAttempts.attemptClosed(Optional.of(new ActivityLeases.Lease(2, AT, false)), 1)).isTrue();
        // fenced together with the attempt's recorded failure
        assertThat(ActivityAttempts.attemptClosed(Optional.of(new ActivityLeases.Lease(1, null, false)), 1)).isTrue();
        // no row: the full, locked check decides, and times out a current attempt (G39)
        assertThat(ActivityAttempts.attemptClosed(Optional.empty(), 1)).isFalse();
        // the attempt's own live lease: the full, locked check decides (G39)
        assertThat(ActivityAttempts.attemptClosed(Optional.of(new ActivityLeases.Lease(1, AT, false)), 1)).isFalse();
        assertThat(ActivityAttempts.attemptClosed(Optional.of(new ActivityLeases.Lease(1, AT.minusSeconds(60), false)), 1)).as("a lease that ran out is still open").isFalse();
    }

    @Test
    void a_thrown_failure_is_non_retryable_by_instance() {
        var retry = RetrySchedule.defaults();
        var withBase = new RetrySchedule(Duration.ofSeconds(1), 2.0, Duration.ofMinutes(1), 5, Set.of(Base.class));
        assertThat(ActivityAttempts.isNonRetryable(withBase, new Sub())).isTrue();
        assertThat(ActivityAttempts.isNonRetryable(withBase, new IllegalArgumentException())).isFalse();
        assertThat(ActivityAttempts.isNonRetryable(retry, new Sub())).isFalse();
    }

    @Test
    void a_reported_failure_is_non_retryable_by_class_name_or_loadable_subclass() {
        var withBase = new RetrySchedule(Duration.ofSeconds(1), 2.0, Duration.ofMinutes(1), 5, Set.of(Base.class));
        assertThat(ActivityAttempts.isNonRetryable(withBase, Failure.of(new Base()))).isTrue();
        assertThat(ActivityAttempts.isNonRetryable(withBase, Failure.of(new Sub()))).isTrue();
        assertThat(ActivityAttempts.isNonRetryable(withBase, new Failure("com.example.Unknown", "x", false))).isFalse();
        assertThat(ActivityAttempts.isNonRetryable(withBase, Failure.timeout("late"))).isFalse();
        assertThat(ActivityAttempts.isNonRetryable(withBase, new Failure(null, "x", false))).isFalse();
    }

    @Test
    void the_deadline_is_the_earlier_of_lease_and_start_to_close() {
        assertThat(ActivityAttempts.deadline(AT.plusSeconds(60), AT, Duration.ofMinutes(10))).isEqualTo(AT.plusSeconds(60));
        assertThat(ActivityAttempts.deadline(AT.plusSeconds(900), AT, Duration.ofMinutes(10))).isEqualTo(AT.plusSeconds(600));
        assertThat(ActivityAttempts.deadline(null, AT, Duration.ofMinutes(10))).as("a fenced lease is due at once").isEqualTo(AT);
    }

    @Test
    void completion_is_retried_three_times_with_growing_delays() {
        assertThat(ActivityAttempts.COMPLETION_RETRY_DELAYS).containsExactly(Duration.ofMillis(100), Duration.ofMillis(400), Duration.ofMillis(1600));
    }

    @Test
    void a_result_is_stale_unless_it_belongs_to_the_current_claimed_attempt() {
        var started = new WorkflowStarted(WorkflowType.of("X", 1), "in", AT);
        var scheduled = new ActivityScheduled(STEP, "Payments.Charge", "req", ActivityOptions.defaults(), AT);
        var notClaimed = HistoryView.of(List.of(started, scheduled));
        assertThat(ActivityAttempts.staleAttempt(notClaimed, STEP, 1)).hasValueSatisfying(r -> assertThat(r).contains("has not been started"));
        assertThat(notClaimed.started(STEP)).isEmpty();
        assertThat(notClaimed.hasClaimedAttempts()).isFalse();

        var claimed1 = new ActivityStarted(STEP, 1, "node", AT.plusSeconds(60), AT);
        var view = HistoryView.of(List.of(started, scheduled, claimed1));
        assertThat(ActivityAttempts.staleAttempt(view, STEP, 1)).isEmpty();
        assertThat(view.started(STEP)).contains(claimed1);
        assertThat(view.hasClaimedAttempts()).isTrue();

        var retried = HistoryView.of(List.of(started, scheduled, claimed1,
                                             new ActivityAttemptFailed(STEP, 1, Failure.timeout("late"), AT.plusSeconds(61), AT.plusSeconds(60))));
        assertThat(ActivityAttempts.staleAttempt(retried, STEP, 1)).hasValueSatisfying(r -> assertThat(r).contains("no longer current"));
        assertThat(ActivityAttempts.staleAttempt(retried, STEP, 2)).hasValueSatisfying(r -> assertThat(r).contains("has not been started"));
        assertThat(retried.started(STEP)).contains(claimed1);
    }

    /**
     * Decision G105: a polling workflow that continues as new schedules step 'charge' again from attempt 1, so a late
     * result of generation 0 for the same step and attempt is ignored, while generation 1's own is not.
     */
    @Test
    void a_late_result_of_an_older_generation_is_ignored_while_the_same_step_and_attempt_of_the_current_one_is_applied() {
        var name = WorkflowName.of("X");
        var id = WorkflowId.of("w-1");
        var generation1 = HistoryView.of(List.of(new WorkflowStarted(WorkflowType.of("X", 1), "in", AT),
                                                 new ActivityScheduled(STEP, "Payments.Charge", "req", ActivityOptions.defaults(), AT),
                                                 new ActivityStarted(STEP, 1, "node", AT.plusSeconds(60), AT)));
        var late = new ActivityToken(name, id, 0, STEP, 1);
        var own = new ActivityToken(name, id, 1, STEP, 1);

        assertThat(ActivityAttempts.staleGeneration(late, 1)).hasValueSatisfying(r -> assertThat(r).contains("generation 0 continued as new")
                                                                                                  .contains("the current generation is 1"));
        assertThat(ActivityAttempts.staleGeneration(own, 1)).isEmpty();
        assertThat(ActivityAttempts.staleAttempt(generation1, own.stepId(), own.attempt())).as("generation 1's own attempt is current").isEmpty();
    }

    @Test
    void the_context_hands_out_the_token_of_its_attempt_and_generation() {
        var ctx = context(Clock.fixed(AT, ZoneOffset.UTC), (attempt, leaseUntil, checkpoint) -> true, null);
        assertThat(ctx.token()).isEqualTo(new ActivityToken(WorkflowName.of("X"), WorkflowId.of("w-1"), 3, STEP, 2));
    }

    @Test
    void the_idempotency_key_differs_between_generations_and_between_types_sharing_an_id() {
        var id = WorkflowId.of("w-1");
        var first = ExternalActivityContext.idempotencyKey(WorkflowName.of("X"), id, 0, STEP, 1);
        assertThat(first).isEqualTo("X:w-1:charge");
        assertThat(ExternalActivityContext.idempotencyKey(WorkflowName.of("X"), id, 1, STEP, 1)).as("the next generation").isEqualTo("X:w-1~1:charge");
        assertThat(ExternalActivityContext.idempotencyKey(WorkflowName.of("Y"), id, 0, STEP, 1)).as("another type").isEqualTo("Y:w-1:charge");
    }

    @Test
    void ids_that_hold_a_colon_never_give_two_steps_one_idempotency_key() {
        assertThat(key("a:b", "c", 1)).isEqualTo("X:a%3Ab:c");
        assertThat(key("a", "b:c", 1)).isEqualTo("X:a:b%3Ac");
        assertThat(key("a%3Ab", "c", 1)).as("an id that holds the escape itself").isEqualTo("X:a%253Ab:c");
        assertThat(key("a", "b:2", 1)).as("an id that ends as a second scheduling's key does").isEqualTo("X:a:b%3A2");
        assertThat(key("a", "b", 2)).as("the second scheduling").isEqualTo("X:a:b:2");
    }

    private static String key(String id, String step, int scheduling) {
        return ExternalActivityContext.idempotencyKey(WorkflowName.of("X"), WorkflowId.of(id), 0, StepId.of(step), scheduling);
    }

    @Test
    void permits_are_bounded_globally_and_per_activity_type() throws Exception {
        var executor = new ActivityExecutor(3);
        var a1 = executor.tryAcquire("A", 2).orElseThrow();
        var a2 = executor.tryAcquire("A", 2).orElseThrow();
        assertThat(executor.tryAcquire("A", 2)).as("per type").isEmpty();
        assertThat(executor.availablePermits()).as("a refused per-type permit gives the global one back").isEqualTo(1);
        var b1 = executor.tryAcquire("B", 5).orElseThrow();
        assertThat(executor.tryAcquire("B", 5)).as("global").isEmpty();
        a1.release();
        a1.release();
        assertThat(executor.availablePermits()).as("release is idempotent").isEqualTo(1);
        assertThat(executor.availablePermits("A")).isEqualTo(1);

        assertThat(executor.submit(a2, () -> {})).as("not started").isFalse();
        assertThat(executor.availablePermits("A")).isEqualTo(2);

        executor.start();
        var ran = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        assertThat(executor.submit(b1, () -> {
            thread.set(Thread.currentThread());
            ran.countDown();
        })).isTrue();
        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(thread.get().isVirtual()).isTrue();
        await(() -> executor.availablePermits() == 3);
        executor.stop(Duration.ZERO);
        assertThat(executor.isRunning()).isFalse();
    }

    @Test
    void asking_for_a_free_permit_takes_none_and_sees_both_bounds() {
        var executor = new ActivityExecutor(2);
        assertThat(executor.hasFreePermit("A")).as("before the type's first attempt").isTrue();
        var a = executor.tryAcquire("A", 1).orElseThrow();
        assertThat(executor.hasFreePermit("A")).as("per type").isFalse();
        assertThat(executor.hasFreePermit("B")).isTrue();
        assertThat(executor.availablePermits()).as("nothing was taken").isEqualTo(1);
        executor.tryAcquire("B", 5).orElseThrow();
        assertThat(executor.hasFreePermit("B")).as("global").isFalse();
        a.release();
        assertThat(executor.hasFreePermit("A")).isTrue();
    }

    @Test
    void a_wait_for_a_permit_travels_in_the_metadata_grows_to_a_cap_and_runs_a_transition_every_tenth_time() {
        assertThat(PermitWait.of(null)).isEmpty();
        assertThat(PermitWait.of(new MessageMetaData())).as("not waited yet").isEmpty();

        var queued = MessageMetaData.of(EventLogDurableWorkflows.HISTORY_ORDER_METADATA_KEY, "7");
        var waiting = new PermitWait("Payments.Charge", 1).next().addedTo(queued);
        assertThat(PermitWait.of(waiting)).contains(new PermitWait("Payments.Charge", 2));
        assertThat(waiting.get(EventLogDurableWorkflows.HISTORY_ORDER_METADATA_KEY)).as("the other metadata is kept").isEqualTo("7");
        assertThat(PermitWait.of(queued)).as("the original is left as it is").isEmpty();

        var delay = Duration.ofMillis(500);
        assertThat(List.of(1, 2, 3, 4, 1000)).extracting(waits -> new PermitWait("A", waits).delay(delay).toMillis())
                                            .containsExactly(500L, 1000L, 2000L, 2000L, 2000L);
        assertThat(java.util.stream.IntStream.rangeClosed(1, 30).filter(waits -> new PermitWait("A", waits).needsTransition()))
                .as("a stale activity type cannot keep a message waiting for good").containsExactly(10, 20, 30);
    }

    @Test
    void stop_lets_an_attempt_finish_within_the_grace_period() throws Exception {
        var executor = new ActivityExecutor(2);
        executor.start();
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        executor.submit(executor.tryAcquire("A", 1).orElseThrow(), () -> {
            running.countDown();
            try {
                release.await();
                finished.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        var stopper = Thread.ofVirtual().start(() -> executor.stop(Duration.ofSeconds(30)));
        // stop() has shut the executor down: no new attempt is taken during the grace period
        await(() -> !executor.isRunning());
        assertThat(stopper.isAlive()).as("stop() waits for the running attempt").isTrue();
        assertThat(executor.submit(executor.tryAcquire("B", 1).orElseThrow(), () -> {})).isFalse();
        release.countDown();
        stopper.join(Duration.ofSeconds(10));
        assertThat(stopper.isAlive()).isFalse();
        assertThat(finished.getCount()).as("finished, not interrupted").isZero();
        assertThat(executor.isAbandoned()).isFalse();
        assertThat(executor.availablePermits()).isEqualTo(2);
    }

    @Test
    void stop_interrupts_an_attempt_still_running_after_the_grace_period_and_abandons_it() throws Exception {
        var executor = new ActivityExecutor(2);
        executor.start();
        var running = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        executor.submit(executor.tryAcquire("A", 1).orElseThrow(), () -> {
            running.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        executor.stop(Duration.ofMillis(50));
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.isAbandoned()).isTrue();
        executor.start();
        assertThat(executor.isAbandoned()).as("a restarted executor records results again").isFalse();
        executor.stop(Duration.ZERO);
    }

    @Test
    void a_heartbeat_renews_throttled_and_keeps_the_latest_checkpoint() {
        var clock = new MutableClock(AT);
        var writes = new ArrayList<String>();
        var ctx = context(clock, (attempt, leaseUntil, checkpoint) -> {
            assertThat(attempt).isEqualTo(2);
            assertThat(leaseUntil).isEqualTo(clock.instant().plusSeconds(30));
            writes.add(String.valueOf(checkpoint));
            return true;
        }, "{\"done\":3}");
        assertThat(ctx.lastCheckpoint(Progress.class)).as("the checkpoint the claim read").contains(new Progress(3));
        assertThat(ctx.idempotencyKey()).isEqualTo("X:w-1~3:charge");

        ctx.heartbeat(new Progress(5));
        assertThat(writes).containsExactly("{\"done\":5}");
        clock.now = AT.plusSeconds(5);
        ctx.heartbeat(new Progress(6));
        assertThat(writes).as("throttled to a third of the lease").hasSize(1);
        assertThat(ctx.lastCheckpoint(Progress.class)).contains(new Progress(6));
        assertThat(ctx.pendingCheckpoint()).isEqualTo("{\"done\":6}");
        clock.now = AT.plusSeconds(10);
        ctx.heartbeat(null);
        assertThat(writes).containsExactly("{\"done\":5}", "{\"done\":6}");
        assertThat(ctx.pendingCheckpoint()).isNull();
    }

    @Test
    void a_lost_lease_fails_this_and_every_later_heartbeat() {
        var clock = new MutableClock(AT);
        var ctx = context(clock, (attempt, leaseUntil, checkpoint) -> false, null);
        assertThat(ctx.lastCheckpoint(Progress.class)).isEmpty();
        assertThatThrownBy(() -> ctx.heartbeat(null)).isInstanceOf(ActivityLeaseLostException.class).hasMessageContaining("Attempt 2");
        assertThat(ctx.isLeaseLost()).isTrue();
        assertThatThrownBy(() -> ctx.heartbeat(null)).isInstanceOf(ActivityLeaseLostException.class);
    }

    private static ExternalActivityContext context(Clock clock, ExternalActivityContext.LeaseRenewal renewal, String checkpoint) {
        return new ExternalActivityContext(WorkflowType.of("X", 1), WorkflowId.of("w-1"), 3, STEP, 2, Duration.ofSeconds(30), clock, renewal,
                                           WorkflowJson.mapper(), checkpoint, ExternalActivityContext.idempotencyKey(WorkflowName.of("X"), WorkflowId.of("w-1"), 3, STEP, 1),
                                           dk.trustworks.essentials.components.workflows.activity.ActivityTokenSigner.none());
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 500 && !condition.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    static final class MutableClock extends Clock {
        volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
