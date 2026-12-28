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
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.*;

/**
 * The step DSL, run as shadow runs: the transition loop with the double run on, a stub per request type and a virtual
 * clock.
 */
class StepWorkflowTest {
    static final Instant START = Instant.parse("2026-12-14T09:00:00Z");

    record Req(String value) {}

    record Undo(String value) {}

    record Ping(String value) {}

    /**
     * A step workflow whose run is given by the test. Not registrable (a function field), which a shadow run does not
     * need.
     */
    static final class Flow extends StepWorkflow<String, Object> {
        private final BiFunction<String, StepContext, Object> body;

        Flow(BiFunction<String, StepContext, Object> body) {
            this.body = body;
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of("Flow", 1);
        }

        @Override
        protected Object run(String input, StepContext ctx) {
            return body.apply(input, ctx);
        }
    }

    static ShadowRun shadow(BiFunction<String, StepContext, Object> body) {
        return ShadowRun.of(new Flow(body))
                        .startingAt(START)
                        .input("in")
                        .stub(Req.class, r -> "ok:" + r.value())
                        .stub(Undo.class, r -> "undone:" + r.value());
    }

    static List<Effect> effectsOf(ShadowRunResult result, int transition) {
        return result.trace().get(transition).effects();
    }

    static Effect.ScheduleActivity schedule(String step, Object request) {
        return new Effect.ScheduleActivity(StepId.of(step), request, ActivityOptions.defaults());
    }

    // ------------------------------------------------------------------------------------------------ steps

    @Test
    void each_transition_replays_run_and_schedules_the_next_step() {
        var result = shadow((in, ctx) -> {
            var a = ctx.step("a", new Req(in), String.class);
            var b = ctx.step("b", new Req(a), String.class);
            return a + "|" + b;
        }).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ok:in|ok:ok:in"));
        assertThat(effectsOf(result, 0)).containsExactly(schedule("a", new Req("in")));
        assertThat(effectsOf(result, 1)).containsExactly(schedule("b", new Req("ok:in")));
        assertThat(effectsOf(result, 2)).containsExactly(new Effect.Complete("ok:in|ok:ok:in"));
        assertThat(result.finalState()).isInstanceOf(StepJournal.class);
    }

    @Test
    void now_is_the_timestamp_at_the_runs_position_and_the_same_on_every_re_run() {
        var result = shadow((in, ctx) -> {
            var startedAt = ctx.now();
            ctx.sleep("nap", Duration.ofHours(1));
            var b = ctx.step("b", new Req(startedAt + "/" + ctx.now()), String.class);
            ctx.awaitSignal("ping", Ping.class, Duration.ofDays(1));
            return b;
        }).signal(Duration.ofHours(5), new Ping("p")).run();

        // the re-runs at +1h (b's result) and +5h (the signal) ask for b with the same request, or they would diverge
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ok:" + START + "/" + START.plus(Duration.ofHours(1))));
    }

    @Test
    void a_failed_step_throws_step_failed_exception_which_run_may_catch() {
        var result = shadow((in, ctx) -> {
            try {
                ctx.step("charge", new Ping("card"), String.class);
                return "charged";
            } catch (StepFailedException e) {
                assertThat(e.step().toString()).isEqualTo("charge");
                return ctx.step("invoice", new Req("instead: " + e.failure().message()), String.class);
            }
        }).stub(Ping.class, r -> {throw new IllegalStateException("declined");}).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ok:instead: declined"));
    }

    @Test
    void the_same_step_id_twice_in_one_run_fails_the_transition() {
        assertThatThrownBy(() -> shadow((in, ctx) -> {
            ctx.step("a", new Req("1"), String.class);
            return ctx.step("a", new Req("2"), String.class);
        }).run()).isInstanceOf(IllegalStateException.class).hasMessageContaining("'a' is used twice");
    }

    @Test
    void a_result_of_another_type_than_expected_fails_the_transition_naming_the_step() {
        assertThatThrownBy(() -> shadow((in, ctx) -> ctx.step("a", new Req("1"), Integer.class)).run())
                .isInstanceOf(ClassCastException.class)
                .hasMessageContaining("'a'");
    }

    // ------------------------------------------------------------------------------------------------ compensation

    @Test
    void fail_and_compensate_schedules_the_compensations_one_at_a_time_in_reverse_completion_order_then_fails() {
        var result = shadow((in, ctx) -> {
            ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
            ctx.step("charge", new Req("c"), String.class, c -> new Undo("refund " + c));
            ctx.step("no-undo", new Req("n"), String.class);
            throw ctx.failAndCompensate("warehouse did not pack");
        }).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("warehouse did not pack"));
        // G53: reserve#compensate is scheduled only once charge#compensate has completed
        assertThat(effectsOf(result, 3)).containsExactly(schedule("charge#compensate", new Undo("refund ok:c")));
        assertThat(effectsOf(result, 4)).containsExactly(schedule("reserve#compensate", new Undo("release ok:r")));
        assertThat(effectsOf(result, 5)).containsExactly(new Effect.Fail("warehouse did not pack"));
    }

    @Test
    void a_failed_compensation_does_not_stop_the_next_one() {
        var result = shadow((in, ctx) -> {
            ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release " + r));
            ctx.step("charge", new Req("c"), String.class, c -> new Undo("refund " + c));
            throw ctx.failAndCompensate("stop");
        }).stub(Undo.class, u -> {
            if (u.value().startsWith("refund")) {
                throw new IllegalStateException("card gone");
            }
            return "released";
        }).run();

        assertThat(effectsOf(result, 2)).containsExactly(schedule("charge#compensate", new Undo("refund ok:c")));
        // charge#compensate failed, retries exhausted: reserve#compensate still runs
        assertThat(effectsOf(result, 3)).containsExactly(schedule("reserve#compensate", new Undo("release ok:r")));
        assertThat(effectsOf(result, 4)).containsExactly(new Effect.Fail("stop; compensations that failed: charge#compensate (card gone)"));
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("stop; compensations that failed: charge#compensate (card gone)"));
    }

    @Test
    void an_uncaught_step_failure_compensates_and_fails_g10() {
        var result = shadow((in, ctx) -> {
            ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release"));
            ctx.step("charge", new Ping("card"), String.class);
            return "never";
        }).stub(Ping.class, r -> {throw new IllegalStateException("declined");}).run();

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Failed.class);
        assertThat(((ShadowOutcome.Failed) result.outcome()).reason()).contains("charge").contains("declined");
        assertThat(effectsOf(result, 2)).containsExactly(schedule("reserve#compensate", new Undo("release")));
    }

    @Test
    void a_failed_compensation_is_named_in_the_failure_reason() {
        var result = shadow((in, ctx) -> {
            ctx.step("reserve", new Req("r"), String.class, r -> new Undo("release"));
            throw ctx.failAndCompensate("stop");
        }).stub(Undo.class, r -> {throw new IllegalStateException("gone");}).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("stop; compensations that failed: reserve#compensate (gone)"));
    }

    @Test
    void a_failure_waits_for_an_async_step_that_is_still_open() {
        var result = shadow((in, ctx) -> {
            ctx.async("reserve", new Req("r"), String.class);
            throw ctx.failAndCompensate("stop");
        }).run();

        assertThat(effectsOf(result, 0)).containsExactly(schedule("reserve", new Req("r")));      // no Fail yet
        assertThat(effectsOf(result, 1)).containsExactly(new Effect.Fail("stop"));
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("stop"));
    }

    @Test
    void fail_and_compensate_without_throwing_its_exception_fails_the_transition() {
        assertThatThrownBy(() -> shadow((in, ctx) -> {
            ctx.failAndCompensate("forgot the throw");
            return "done";
        }).run()).isInstanceOf(IllegalStateException.class).hasMessageContaining("throw ctx.failAndCompensate");
    }

    @Test
    void continue_as_new_ends_the_generation_and_runs_again_with_the_new_input() {
        var result = shadow((in, ctx) -> {
            var round = in.equals("in") ? 0 : Integer.parseInt(in);
            var polled = ctx.step("poll", new Req(String.valueOf(round)), String.class);
            if (round < 3) {
                throw ctx.continueAsNew(String.valueOf(round + 1));
            }
            return "done after " + polled;
        }).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("done after ok:3"));
        // each generation: started (schedule poll), poll completed (continue), ... the last one completes
        assertThat(effectsOf(result, 1)).containsExactly(new Effect.ContinueAsNew("1"));
        assertThat(result.trace().get(2).fact()).isEqualTo(new Fact.Started("1"));
        assertThat(effectsOf(result, 2)).containsExactly(schedule("poll", new Req("1")));
        assertThat(result.trace()).hasSize(8);
    }

    /** Takes one ping per generation, the first generation after an hour, until three were taken; returns them in order */
    static Object onePingPerGeneration(String in, StepContext ctx) {
        if ("in".equals(in)) {
            ctx.sleep("nap", Duration.ofHours(1));
        }
        var taken = in + "," + ctx.awaitSignal("ping", Ping.class).value();
        if (taken.split(",").length <= 3) {
            throw ctx.continueAsNew(taken);
        }
        return taken;
    }

    @Test
    void signals_no_wait_took_before_a_continue_as_new_are_carried_over_in_order() {
        var result = shadow(StepWorkflowTest::onePingPerGeneration)
                .signal(Duration.ofMinutes(1), new Ping("a"))
                .signal(Duration.ofMinutes(2), new Ping("b"))
                .signal(Duration.ofMinutes(3), new Ping("c"))
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("in,a,b,c"));
        // generation 0: started, a, b, c, the nap's timer; generation 1: started, b, c left over; generation 2: started, c
        assertThat(result.trace().stream().skip(5).map(TraceEntry::fact))
                .containsExactly(new Fact.Started("in,a"), new Fact.SignalReceived(new Ping("b")),
                                 new Fact.Started("in,a,b"), new Fact.SignalReceived(new Ping("c")));
    }

    @Test
    void a_signal_of_another_type_is_carried_over_until_a_wait_for_its_type_takes_it() {
        var result = shadow((in, ctx) -> {
            if ("in".equals(in)) {
                ctx.sleep("nap", Duration.ofHours(1));
                throw ctx.continueAsNew("round 1");
            }
            if ("round 1".equals(in)) {
                ctx.awaitSignal("ping", Ping.class);
                throw ctx.continueAsNew("round 2");
            }
            return ctx.awaitSignal("req", Req.class);
        }).signal(Duration.ofMinutes(1), new Req("early")).signal(Duration.ofHours(2), new Ping("p")).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Req("early")));
    }

    @Test
    void continue_as_new_without_throwing_its_exception_fails_the_transition() {
        assertThatThrownBy(() -> shadow((in, ctx) -> {
            ctx.continueAsNew("next");
            return "done";
        }).run()).isInstanceOf(IllegalStateException.class).hasMessageContaining("continueAsNew");
    }

    // ------------------------------------------------------------------------------------------------ parallel steps

    @Test
    void async_steps_go_out_in_one_transition_and_all_waits_for_every_one() {
        var result = shadow((in, ctx) -> {
            var a = ctx.async("a", new Req("1"), String.class);
            var b = ctx.async("b", new Req("2"), String.class);
            ctx.all(a, b);
            return a.result() + "+" + b.result();
        }).run();

        assertThat(effectsOf(result, 0)).containsExactly(schedule("a", new Req("1")), schedule("b", new Req("2")));
        assertThat(effectsOf(result, 1)).isEmpty();
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ok:1+ok:2"));
    }

    @Test
    void any_returns_the_step_whose_result_arrived_first_on_every_re_run() {
        var result = shadow((in, ctx) -> {
            var slow = ctx.async("slow", new Ping("s"), String.class);
            var fast = ctx.async("fast", new Req("f"), String.class);
            var first = ctx.any(slow, fast);
            var winner = (String) first.result();
            assertThat(slow.isDone() && fast.isDone()).isFalse();   // only the first is done at the run's position
            ctx.awaitSignal("go", Ping.class);                       // a later re-run sees both results in the history
            return winner;
        }).stub(Ping.class, r -> "ping").signal(Duration.ofHours(1), new Ping("go")).run();

        // the shadow runner resolves activities in scheduling order, so 'slow' completes first
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ping"));
    }

    @Test
    void all_throws_for_a_failed_handle_once_every_handle_is_done() {
        var result = shadow((in, ctx) -> {
            var a = ctx.async("a", new Req("1"), String.class);
            var b = ctx.async("b", new Ping("2"), String.class);
            try {
                ctx.all(a, b);
                return "both";
            } catch (StepFailedException e) {
                return "failed:" + e.step() + ",a done:" + a.isDone();
            }
        }).stub(Ping.class, r -> {throw new IllegalStateException("x");}).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("failed:b,a done:true"));
    }

    @Test
    void for_each_chunk_keeps_at_most_max_parallel_in_flight_and_returns_results_in_chunk_order() {
        var result = shadow((in, ctx) -> ctx.forEachChunk("apply", 5, 2, 2, chunk -> new Req("chunk " + chunk), String.class)).run();

        assertThat(effectsOf(result, 0)).containsExactly(schedule("apply#chunk-0000", new Req("chunk 0")),
                                                         schedule("apply#chunk-0001", new Req("chunk 1")));
        assertThat(effectsOf(result, 1)).containsExactly(schedule("apply#chunk-0002", new Req("chunk 2")));
        assertThat(effectsOf(result, 2)).isEmpty();
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(List.of("ok:chunk 0", "ok:chunk 1", "ok:chunk 2")));
    }

    @Test
    void for_each_chunk_over_no_items_returns_at_once() {
        var result = shadow((in, ctx) -> ctx.forEachChunk("apply", 0, 10, 4, chunk -> new Req("c"), String.class)).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(List.of()));
    }

    @Test
    void a_failed_chunk_throws_step_failed_exception_naming_the_chunk() {
        var result = shadow((in, ctx) -> {
            try {
                return ctx.forEachChunk("apply", 3, 1, 3, chunk -> chunk == 1 ? new Ping("bad") : new Req("c" + chunk), String.class);
            } catch (StepFailedException e) {
                return "failed " + e.step();
            }
        }).stub(Ping.class, r -> {throw new IllegalStateException("x");}).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("failed apply#chunk-0001"));
    }

    // ------------------------------------------------------------------------------------------------ signals and timers

    @Test
    void await_signal_returns_empty_when_its_timer_fires_first() {
        var result = shadow((in, ctx) -> ctx.awaitSignal("approval", Ping.class, Duration.ofHours(4)).map(Ping::value).orElse("timed out"))
                .signal(Duration.ofHours(5), new Ping("late")).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("timed out"));
        assertThat(effectsOf(result, 0)).containsExactly(new Effect.StartTimer(TimerId.of("approval"), Duration.ofHours(4)));
    }

    @Test
    void a_signal_before_the_timeout_is_returned_and_cancels_the_timer() {
        var result = shadow((in, ctx) -> ctx.awaitSignal("approval", Ping.class, Duration.ofHours(4)).map(Ping::value).orElse("timed out"))
                .signal(Duration.ofHours(1), new Ping("ok")).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ok"));
        assertThat(effectsOf(result, 1)).containsExactly(new Effect.CancelTimer(TimerId.of("approval")), new Effect.Complete("ok"));
    }

    @Test
    void a_signal_that_arrived_before_the_wait_is_kept_for_it() {
        var result = shadow((in, ctx) -> {
            ctx.sleep("nap", Duration.ofHours(2));
            var first = ctx.awaitSignal("first", Ping.class);
            var second = ctx.awaitSignal("second", Ping.class, Duration.ofHours(1));
            return first.value() + "," + second.map(Ping::value).orElse("none");
        }).signal(Duration.ofHours(1), new Ping("early")).run();

        // one signal, two waits: the first takes it, the second times out
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("early,none"));
    }

    /** Two approvals of one signal type; the second expires after a day */
    static Object twoApprovals(String in, StepContext ctx) {
        var first = ctx.awaitSignal("first", Ping.class);
        var second = ctx.awaitSignal("second", Ping.class, Duration.ofDays(1));
        return first.value() + "," + second.map(Ping::value).orElse("none");
    }

    @Test
    void a_redelivered_signal_without_an_id_satisfies_the_next_wait_of_its_type() {
        var result = shadow(StepWorkflowTest::twoApprovals)
                .signal(Duration.ofHours(1), new Ping("ann"))
                .signal(Duration.ofHours(2), new Ping("ann")).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ann,ann"));
    }

    @Test
    void a_redelivered_signal_with_an_id_does_not_satisfy_the_next_wait_of_its_type() {
        var result = shadow(StepWorkflowTest::twoApprovals)
                .signal(Duration.ofHours(1), new Ping("ann"), "event-1")
                .signal(Duration.ofHours(2), new Ping("ann"), "event-1").run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ann,none"));
        assertThat(effectsOf(result, 2)).as("the redelivery").isEmpty();
    }

    @Test
    void two_signals_with_an_equal_payload_and_ids_of_their_own_satisfy_two_waits() {
        var result = shadow(StepWorkflowTest::twoApprovals)
                .signal(Duration.ofHours(1), new Ping("ann"), "event-1")
                .signal(Duration.ofHours(2), new Ping("ann"), "event-2").run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ann,ann"));
    }

    @Test
    void carried_signals_with_ids_are_taken_once_each_across_two_continues_and_redeliveries_are_ignored() {
        var result = shadow((in, ctx) -> onePingPerGeneration(in, ctx) + "," + ctx.awaitSignal("extra", Ping.class, Duration.ofDays(1)).map(Ping::value).orElse("none"))
                .signal(Duration.ofMinutes(1), new Ping("a"), "event-1")
                .signal(Duration.ofMinutes(2), new Ping("a"), "event-2")
                .signal(Duration.ofMinutes(3), new Ping("c"), "event-3")
                .signal(Duration.ofHours(2), new Ping("a"), "event-1")
                .signal(Duration.ofHours(3), new Ping("a"), "event-2")
                .signal(Duration.ofHours(4), new Ping("c"), "event-3")
                .snapshotEvery(1)
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("in,a,a,c,none"));
    }

    @Test
    void a_shadow_run_from_a_generation_that_was_given_a_carried_signal_replays_it() {
        var flow = new Flow((in, ctx) -> {
            var first = ctx.awaitSignal("first", Ping.class).value();
            if ("in".equals(in)) {
                ctx.awaitSignal("go", Req.class);
                throw ctx.continueAsNew("next");
            }
            return first + "," + ctx.awaitSignal("second", Ping.class, Duration.ofDays(1)).map(Ping::value).orElse("none");
        });
        var id = WorkflowId.of("live-2");
        var name = flow.type().name();
        var loop = TransitionLoop.inMemory();
        loop.start(flow, id, "in", START);
        loop.transition(flow, id, new Fact.SignalReceived(new Ping("ann")), START, loop.store().load(name, id), FactDetails.ofSignal("event-1"));
        loop.transition(flow, id, new Fact.SignalReceived(new Ping("bob")), START, loop.store().load(name, id), FactDetails.ofSignal("event-2"));
        var closed = loop.transition(flow, id, new Fact.SignalReceived(new Req("go")), START);
        loop.continueAsNew(flow, id, closed, null);

        var result = ShadowRun.fromHistory(flow, id, 1, loop.generation(1).store().load(name, id))
                              .signal(Duration.ofHours(1), new Ping("bob"), "event-2").run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("bob,none"));
    }

    @Test
    void a_signal_id_that_is_null_or_blank_is_refused() {
        var run = shadow(StepWorkflowTest::twoApprovals);

        assertThatThrownBy(() -> run.signal(Duration.ZERO, new Ping("ann"), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> run.signal(Duration.ZERO, new Ping("ann"), " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_shadow_run_from_a_live_instance_knows_the_signal_ids_in_its_history() {
        var flow = new Flow(StepWorkflowTest::twoApprovals);
        var id = WorkflowId.of("live-1");
        var loop = TransitionLoop.inMemory();
        loop.start(flow, id, "in", START);
        loop.transition(flow, id, new Fact.SignalReceived(new Ping("ann")), START.plusSeconds(1), loop.store().load(flow.type().name(), id),
                        FactDetails.ofSignal("event-1"));

        var result = ShadowRun.fromHistory(flow, id, 0, loop.store().load(flow.type().name(), id))
                              .signal(Duration.ofHours(1), new Ping("ann"), "event-1").run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ann,none"));
    }

    @Test
    void sleep_waits_on_the_virtual_clock() {
        var result = shadow((in, ctx) -> {
            ctx.sleep("cool-off", Duration.ofDays(2));
            return ctx.now();
        }).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(START.plus(Duration.ofDays(2))));
    }

    // ------------------------------------------------------------------------------------------------ determinism

    static Object randomFlow(String in, StepContext ctx) {
        var id = ctx.uuid();
        var a = ctx.step("a", new Req(id.toString()), String.class);
        return a + "/" + ctx.random().nextInt(1_000_000) + "/" + ctx.workflowId();
    }

    @Test
    void random_and_uuid_are_the_same_on_every_re_run_and_seeded_by_the_workflow_id() {
        var first = shadow(StepWorkflowTest::randomFlow).workflowId(WorkflowId.of("wf-1")).run().outcome();
        var again = shadow(StepWorkflowTest::randomFlow).workflowId(WorkflowId.of("wf-1")).run().outcome();
        var other = shadow(StepWorkflowTest::randomFlow).workflowId(WorkflowId.of("wf-2")).run().outcome();

        assertThat(first).isInstanceOf(ShadowOutcome.Completed.class).isEqualTo(again).isNotEqualTo(other);
        var uuid = UUID.fromString(((String) ((ShadowOutcome.Completed) first).result()).substring(3, 39));
        assertThat(uuid.version()).isEqualTo(4);
    }

    /**
     * Guard: {@code Instant.now()} in {@code run} is caught by the double run on the very first transition.
     */
    @Test
    void the_double_run_catches_a_clock_call_in_run() {
        var result = assertThatThrownBy(() -> shadow((in, ctx) -> {
            // Wait until the wall clock moves on, so the two runs of one transition cannot read the same instant
            var read = Instant.now();
            while (Instant.now().equals(read)) {
                Thread.onSpinWait();
            }
            return ctx.step("stamp", new Req(read.toString()), String.class);
        }).run());

        result.isInstanceOf(NonDeterministicWorkflowException.class).hasMessageContaining("Flow");
    }

    /**
     * Guard: a {@code catch (Throwable)} around a step swallows the suspension; the runner detects it.
     */
    @Test
    void a_run_that_swallows_the_suspension_fails_the_transition_naming_the_step() {
        assertThatThrownBy(() -> shadow((in, ctx) -> {
            try {
                ctx.step("reserve", new Req("r"), String.class);
            } catch (Throwable t) {
                // swallowed
            }
            return "went on without the result";
        }).run()).isInstanceOf(SuspensionSwallowedException.class)
                 .hasMessageContaining("'reserve'")
                 .hasMessageContaining("returned normally");
    }

    @Test
    void a_swallowed_suspension_followed_by_another_exception_is_detected_too() {
        assertThatThrownBy(() -> shadow((in, ctx) -> {
            try {
                ctx.step("reserve", new Req("r"), String.class);
            } catch (Error e) {
                throw new IllegalStateException("translated");
            }
            return "x";
        }).run()).isInstanceOf(SuspensionSwallowedException.class).hasMessageContaining("'reserve'").hasMessageContaining("translated");
    }

    @Test
    void catch_exception_does_not_swallow_the_suspension() {
        var result = shadow((in, ctx) -> {
            try {
                return ctx.step("reserve", new Req("r"), String.class);
            } catch (Exception e) {
                return "not reached";
            }
        }).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("ok:r"));
    }
}
