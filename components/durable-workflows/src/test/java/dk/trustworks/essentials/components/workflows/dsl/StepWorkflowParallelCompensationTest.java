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
import java.util.List;
import java.util.function.BiFunction;

import static dk.trustworks.essentials.components.workflows.dsl.StepWorkflowTest.schedule;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compensation of parallel steps, and a failure or cancel while some are open (G46, G53): the transition loop (double
 * run on) driven fact by fact, so a test decides which steps are still running when the workflow fails.
 */
class StepWorkflowParallelCompensationTest {
    static final Instant    T0 = Instant.parse("2026-12-14T09:00:00Z");
    static final WorkflowId ID = WorkflowId.of("wf-1");

    /** reserve, charge and notify in parallel, the first two with a compensation; an uncaught charge failure fails the run */
    static final BiFunction<String, StepContext, Object> ORDER = (in, ctx) -> {
        ctx.async("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
        ctx.async("notify", new Req("n"), String.class);
        var charge = ctx.async("charge", new Req("c"), String.class, c -> new Undo("refund " + c));
        ctx.all(charge);
        ctx.awaitSignal("go", String.class);
        throw ctx.failAndCompensate("stop");
    };

    static final BiFunction<String, StepContext, Object> CHUNKS = (in, ctx) ->
            ctx.forEachChunk("apply", 4, 1, 3, chunk -> new Req("c" + chunk), String.class, r -> new Undo("undo " + r));

    final TransitionLoop loop = TransitionLoop.inMemory();
    Flow                 flow;
    int                  tick;

    List<Effect> start(BiFunction<String, StepContext, Object> body) {
        flow = new Flow(body);
        return loop.start(flow, ID, "in", T0).recorded();
    }

    List<Effect> fact(Fact fact) {
        tick++;
        var result = loop.transition(flow, ID, fact, T0.plusSeconds(tick));
        assertThat(result.ignored()).isFalse();
        return result.recorded();
    }

    List<Effect> completed(String step) {
        return fact(new Fact.ActivityCompleted(StepId.of(step), "ok:" + step));
    }

    List<Effect> failed(String step) {
        return fact(new Fact.ActivityFailed(StepId.of(step), new Failure("x.Declined", "declined", false)));
    }

    static Effect.ScheduleActivity undo(String step, String value) {
        return schedule(step + "#compensate", new Undo(value));
    }

    static void assertFailsWith(List<Effect> effects, String reasonPart) {
        assertThat(effects).singleElement().isInstanceOfSatisfying(Effect.Fail.class, f -> assertThat(f.reason()).contains(reasonPart));
    }

    @Test
    void completed_async_steps_are_compensated_in_reverse_completion_order_whether_awaited_or_not() {
        start(ORDER);
        completed("notify");
        completed("charge");
        completed("reserve");       // never awaited

        assertThat(fact(new Fact.SignalReceived("go"))).containsExactly(undo("reserve", "release ok:reserve"));
        assertThat(completed("reserve#compensate")).containsExactly(undo("charge", "refund ok:charge"));
        assertThat(completed("charge#compensate")).containsExactly(new Effect.Fail("stop"));
    }

    @Test
    void a_step_open_at_the_failure_that_completes_is_compensated_before_the_fail() {
        start(ORDER);
        assertThat(failed("charge")).isEmpty();                     // reserve and notify are still running: no Fail

        assertThat(completed("reserve")).containsExactly(undo("reserve", "release ok:reserve"));
        assertThat(completed("reserve#compensate")).isEmpty();      // notify has no compensation, but is waited for
        assertFailsWith(completed("notify"), "charge");
    }

    @Test
    void a_step_open_at_the_failure_that_fails_needs_no_compensation() {
        start(ORDER);
        failed("charge");
        completed("notify");

        assertFailsWith(failed("reserve"), "charge");
    }

    @Test
    void a_step_that_completes_while_a_failure_compensates_waits_for_the_running_compensation() {
        start(ORDER);
        completed("charge");
        assertThat(fact(new Fact.SignalReceived("go"))).containsExactly(undo("charge", "refund ok:charge"));

        assertThat(completed("reserve")).isEmpty();                 // G53: charge#compensate is running
        assertThat(completed("charge#compensate")).containsExactly(undo("reserve", "release ok:reserve"));
        assertThat(completed("notify")).isEmpty();
        assertThat(completed("reserve#compensate")).containsExactly(new Effect.Fail("stop"));
    }

    @Test
    void a_cancel_during_a_failure_keeps_the_running_compensation_the_open_steps_and_the_reason() {
        start(ORDER);
        completed("charge");
        fact(new Fact.SignalReceived("go"));                        // charge#compensate is running
        completed("reserve");

        assertThat(fact(new Fact.CancelRequested("customer"))).isEmpty();
        assertThat(completed("charge#compensate")).containsExactly(undo("reserve", "release ok:reserve"));
        assertThat(completed("reserve#compensate")).isEmpty();      // notify is still running
        assertThat(completed("notify")).containsExactly(new Effect.Fail("stop (cancel requested: customer)"));
    }

    @Test
    void a_cancel_compensates_completed_and_open_async_steps() {
        start(ORDER);
        completed("reserve");

        assertThat(fact(new Fact.CancelRequested("customer"))).containsExactly(undo("reserve", "release ok:reserve"));
        assertThat(completed("reserve#compensate")).isEmpty();
        assertThat(completed("charge")).containsExactly(undo("charge", "refund ok:charge"));
        assertThat(completed("charge#compensate")).isEmpty();
        assertThat(completed("notify")).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void a_failed_chunk_compensates_the_completed_chunks_and_those_still_running_once_they_complete() {
        start(CHUNKS);
        assertThat(completed("apply#chunk-0001")).containsExactly(schedule("apply#chunk-0003", new Req("c3")));

        assertThat(failed("apply#chunk-0000")).containsExactly(undo("apply#chunk-0001", "undo ok:apply#chunk-0001"));
        assertThat(completed("apply#chunk-0001#compensate")).isEmpty();     // chunks 2 and 3 are still running
        assertThat(completed("apply#chunk-0003")).containsExactly(undo("apply#chunk-0003", "undo ok:apply#chunk-0003"));
        assertThat(failed("apply#chunk-0002")).isEmpty();
        assertFailsWith(completed("apply#chunk-0003#compensate"), "apply#chunk-0000");
    }

    @Test
    void a_cancel_in_a_chunk_loop_compensates_its_chunks_and_schedules_no_further_one() {
        start(CHUNKS);

        assertThat(fact(new Fact.CancelRequested("customer"))).isEmpty();   // three chunks are running
        assertThat(completed("apply#chunk-0000")).containsExactly(undo("apply#chunk-0000", "undo ok:apply#chunk-0000"));
        completed("apply#chunk-0000#compensate");
        failed("apply#chunk-0001");
        assertThat(failed("apply#chunk-0002")).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void a_cancel_after_a_caught_chunk_failure_waits_for_the_chunks_still_running() {
        start((in, ctx) -> {
            try {
                return ctx.forEachChunk("apply", 2, 1, 2, chunk -> new Req("c" + chunk), String.class);
            } catch (StepFailedException e) {
                return ctx.awaitSignal("decide", String.class);
            }
        });
        failed("apply#chunk-0000");

        assertThat(fact(new Fact.CancelRequested("customer"))).isEmpty();
        assertThat(completed("apply#chunk-0001")).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void chunks_of_a_finished_loop_are_compensated_when_the_run_fails_later() {
        start((in, ctx) -> {
            ctx.forEachChunk("apply", 2, 1, 2, chunk -> new Req("c" + chunk), String.class, r -> new Undo("undo " + r));
            throw ctx.failAndCompensate("stop");
        });
        completed("apply#chunk-0001");

        assertThat(completed("apply#chunk-0000")).containsExactly(undo("apply#chunk-0000", "undo ok:apply#chunk-0000"));
        assertThat(completed("apply#chunk-0000#compensate")).containsExactly(undo("apply#chunk-0001", "undo ok:apply#chunk-0001"));
        assertThat(completed("apply#chunk-0001#compensate")).containsExactly(new Effect.Fail("stop"));
    }

    // ------------------------------------------------------------------------------------------------ return

    @Test
    void a_run_that_returns_completes_once_its_open_async_steps_have_completed_or_failed() {
        assertThat(start((in, ctx) -> {
            ctx.async("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
            ctx.async("notify", new Req("n"), String.class);
            return "done";
        })).containsExactly(schedule("reserve", new Req("r")), schedule("notify", new Req("n")));   // no Complete yet

        assertThat(completed("reserve")).isEmpty();
        assertThat(failed("notify")).containsExactly(new Effect.Complete("done"));                  // nobody awaited it: no failure, no undo
    }

    @Test
    void a_run_that_returns_waits_for_the_losers_of_an_any() {
        start((in, ctx) -> {
            var slow = ctx.async("slow", new Req("s"), String.class);
            var fast = ctx.async("fast", new Req("f"), String.class);
            return ctx.any(slow, fast).result();
        });

        assertThat(completed("fast")).isEmpty();
        assertThat(completed("slow")).containsExactly(new Effect.Complete("ok:fast"));              // the winner does not change
    }

    @Test
    void a_run_that_returns_after_a_caught_chunk_failure_waits_for_the_chunks_still_running_and_schedules_no_further_one() {
        start((in, ctx) -> {
            try {
                return ctx.forEachChunk("apply", 5, 1, 3, chunk -> new Req("c" + chunk), String.class);
            } catch (StepFailedException e) {
                return "failed " + e.step();
            }
        });

        assertThat(failed("apply#chunk-0001")).isEmpty();
        assertThat(completed("apply#chunk-0000")).isEmpty();
        assertThat(completed("apply#chunk-0002")).containsExactly(new Effect.Complete("failed apply#chunk-0001"));
    }

    @Test
    void a_cancel_while_a_returned_run_waits_for_its_open_step_compensates_and_fails() {
        start((in, ctx) -> {
            ctx.async("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
            return "done";
        });

        assertThat(fact(new Fact.CancelRequested("customer"))).isEmpty();
        assertThat(completed("reserve")).containsExactly(undo("reserve", "release ok:reserve"));
        assertThat(completed("reserve#compensate")).containsExactly(new Effect.Fail("cancelled: customer"));
    }

    @Test
    void a_continue_as_new_does_not_wait_for_an_open_step() {
        assertThat(start((in, ctx) -> {
            ctx.async("notify", new Req("n"), String.class);
            ctx.awaitSignal("go", String.class);
            throw ctx.continueAsNew("next");
        })).containsExactly(schedule("notify", new Req("n")));

        assertThat(fact(new Fact.SignalReceived("go"))).containsExactly(new Effect.ContinueAsNew("next"));
    }
}
