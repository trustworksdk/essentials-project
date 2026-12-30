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
package dk.trustworks.essentials.components.workflows.dsl;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.dsl.StepWorkflowTest.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.function.BiFunction;

import static dk.trustworks.essentials.components.workflows.dsl.StepWorkflowTest.schedule;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cancel in the step DSL (G46): the transition loop (double run on) driven fact by fact, so a test decides which steps
 * are still running when the cancel arrives.
 */
class StepWorkflowCancelTest {
    static final Instant    T0 = Instant.parse("2026-12-14T09:00:00Z");
    static final WorkflowId ID = WorkflowId.of("wf-1");

    TransitionLoop loop = TransitionLoop.inMemory();
    int            tick;

    /** reserve and charge, each with a compensation, then a wait for a signal, then ship */
    static final BiFunction<String, StepContext, Object> ORDER = (in, ctx) -> {
        ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
        ctx.step("charge", new Req("c"), String.class, c -> new Undo("refund " + c));
        ctx.awaitSignal("packed", String.class);
        ctx.step("ship", new Req("s"), String.class);
        return "done";
    };

    final Flow flow = new Flow(ORDER);

    TransitionResult<StepJournal> fact(Fact fact) {
        return loop.transition(flow, ID, fact, T0.plusSeconds(++tick));
    }

    TransitionResult<StepJournal> completed(String step, Object result) {
        return fact(new Fact.ActivityCompleted(StepId.of(step), result));
    }

    @Test
    void a_cancel_while_waiting_compensates_every_completed_step_one_at_a_time_in_reverse_order_then_fails() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");
        completed("charge", "ok:c");

        var cancelled = fact(new Fact.CancelRequested("customer"));

        assertThat(cancelled.recorded()).containsExactly(schedule("charge#compensate", new Undo("refund ok:c")));
        assertThat(cancelled.view().status()).isEqualTo(WorkflowInstanceStatus.CANCELLING);
        assertThat(cancelled.view().isStopped()).isFalse();

        assertThat(completed("charge#compensate", "refunded").recorded())
                .containsExactly(schedule("reserve#compensate", new Undo("release ok:r")));     // G53
        var last = completed("reserve#compensate", "released");
        assertThat(last.recorded()).containsExactly(new Effect.Fail("cancelled: customer"));
        assertThat(last.view().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
    }

    @Test
    void the_run_going_on_after_a_cancel_schedules_nothing_new() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");
        completed("charge", "ok:c");
        fact(new Fact.CancelRequested("customer"));

        var signal = fact(new Fact.SignalReceived("box-1"));

        assertThat(signal.recorded()).isEmpty();
        assertThat(signal.view().scheduled(StepId.of("ship"))).isEmpty();
        assertThat(signal.view().status()).isEqualTo(WorkflowInstanceStatus.CANCELLING);
    }

    @Test
    void a_cancel_with_nothing_to_compensate_and_no_open_step_fails_at_once() {
        var waiting = new Flow((in, ctx) -> {
            ctx.awaitSignal("go", String.class);
            return "done";
        });
        loop.start(waiting, ID, "in", T0);

        var cancelled = loop.transition(waiting, ID, new Fact.CancelRequested("not needed"), T0.plusSeconds(1));

        assertThat(cancelled.recorded()).containsExactly(new Effect.Fail("cancelled: not needed"));
        assertThat(cancelled.view().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
    }

    @Test
    void a_step_running_at_the_cancel_holds_the_fail_back_and_is_compensated_when_it_completes() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");                                            // charge is now running

        var cancelled = fact(new Fact.CancelRequested("customer"));
        assertThat(cancelled.recorded()).containsExactly(schedule("reserve#compensate", new Undo("release ok:r")));

        assertThat(completed("reserve#compensate", "released").recorded()).isEmpty();   // charge still open: no Fail

        var charged = completed("charge", "ok:c");
        assertThat(charged.recorded()).containsExactly(schedule("charge#compensate", new Undo("refund ok:c")));
        assertThat(charged.dropped()).isEmpty();

        var last = completed("charge#compensate", "refunded");
        assertThat(last.recorded()).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void a_step_running_at_the_cancel_that_fails_needs_no_compensation() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");
        fact(new Fact.CancelRequested("customer"));
        completed("reserve#compensate", "released");

        var failed = fact(new Fact.ActivityFailed(StepId.of("charge"), Failure.of(new IllegalStateException("declined"))));

        assertThat(failed.recorded()).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void a_failed_compensation_is_named_in_the_cancel_reason() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");
        completed("charge", "ok:c");
        fact(new Fact.CancelRequested("customer"));
        assertThat(completed("charge#compensate", "refunded").recorded())
                .containsExactly(schedule("reserve#compensate", new Undo("release ok:r")));

        var last = fact(new Fact.ActivityFailed(StepId.of("reserve#compensate"), Failure.of(new IllegalStateException("gone"))));

        assertThat(last.recorded()).containsExactly(new Effect.Fail("cancelled: customer; compensations that failed: reserve#compensate (gone)"));
    }

    @Test
    void a_second_cancel_is_recorded_and_the_first_reason_is_kept() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");                                            // charge is running
        fact(new Fact.CancelRequested("first"));

        var second = fact(new Fact.CancelRequested("second"));
        assertThat(second.ignored()).isFalse();
        assertThat(second.recorded()).isEmpty();                                 // reserve#compensate already scheduled

        completed("reserve#compensate", "released");
        completed("charge", "ok:c");
        var last = completed("charge#compensate", "refunded");
        assertThat(last.recorded()).containsExactly(new Effect.Fail("cancelled: first"));
    }

    @Test
    void a_step_running_at_the_cancel_that_completes_while_a_compensation_runs_is_compensated_after_it() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");                                            // charge is running
        fact(new Fact.CancelRequested("customer"));                              // reserve#compensate is scheduled

        var charged = completed("charge", "ok:c");
        assertThat(charged.recorded()).isEmpty();                                // G53: waits for reserve#compensate

        assertThat(completed("reserve#compensate", "released").recorded())
                .containsExactly(schedule("charge#compensate", new Undo("refund ok:c")));
        assertThat(completed("charge#compensate", "refunded").recorded()).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void a_cancel_during_a_failure_compensation_keeps_the_failure_reason_and_notes_the_cancel_once_the_compensations_close() {
        var failing = new Flow((in, ctx) -> {
            ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
            throw ctx.failAndCompensate("out of stock");
        });
        loop.start(failing, ID, "in", T0);
        loop.transition(failing, ID, new Fact.ActivityCompleted(StepId.of("reserve"), "ok:r"), T0.plusSeconds(1));

        var cancelled = loop.transition(failing, ID, new Fact.CancelRequested("customer"), T0.plusSeconds(2));
        assertThat(cancelled.recorded()).isEmpty();                              // reserve#compensate is running

        assertThat(cancelled.view().status()).isEqualTo(WorkflowInstanceStatus.CANCELLING);

        var last = loop.transition(failing, ID, new Fact.ActivityCompleted(StepId.of("reserve#compensate"), "released"), T0.plusSeconds(3));
        assertThat(last.recorded()).containsExactly(new Effect.Fail("out of stock (cancel requested: customer)"));
        assertThat(last.view().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
    }

    @Test
    void a_cancel_during_a_failure_compensation_that_failed_names_the_failed_compensation_too() {
        var failing = new Flow((in, ctx) -> {
            ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
            ctx.step("charge", new Req("c"), String.class);
            return "done";
        });
        loop.start(failing, ID, "in", T0);
        loop.transition(failing, ID, new Fact.ActivityCompleted(StepId.of("reserve"), "ok:r"), T0.plusSeconds(1));
        var failed = loop.transition(failing, ID, new Fact.ActivityFailed(StepId.of("charge"), new Failure("x.Declined", "declined", false)), T0.plusSeconds(2));
        assertThat(failed.recorded()).containsExactly(schedule("reserve#compensate", new Undo("release ok:r")));

        loop.transition(failing, ID, new Fact.CancelRequested("customer"), T0.plusSeconds(3));
        var last = loop.transition(failing, ID, new Fact.ActivityFailed(StepId.of("reserve#compensate"), new Failure("x.Gone", "gone", false)), T0.plusSeconds(4));

        assertThat(last.recorded()).singleElement().isInstanceOfSatisfying(Effect.Fail.class, f ->
                assertThat(f.reason()).endsWith(" (cancel requested: customer); compensations that failed: reserve#compensate (gone)")
                                      .doesNotStartWith("cancelled:"));
    }

    @Test
    void a_result_after_the_fail_is_ignored() {
        loop.start(flow, ID, "in", T0);
        completed("reserve", "ok:r");
        completed("charge", "ok:c");
        fact(new Fact.CancelRequested("customer"));
        completed("charge#compensate", "refunded");
        completed("reserve#compensate", "released");

        assertThat(fact(new Fact.SignalReceived("late")).ignored()).isTrue();
    }
}
