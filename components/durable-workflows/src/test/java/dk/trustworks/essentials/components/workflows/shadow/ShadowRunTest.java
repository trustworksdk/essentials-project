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

package dk.trustworks.essentials.components.workflows.shadow;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.Fact.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.List;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShadowRunTest {
    static final Instant START = Instant.parse("2026-12-14T09:00:00Z");

    record Reserve(String sku) {}

    record Reserved(String id) {}

    record Charge(long amount) {}

    record Packed() {}

    record Ship() {}

    /**
     * Reserve, charge, then wait up to three days for the warehouse's Packed signal.
     */
    static final class Fulfilment implements WorkflowDefinition<String, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Fulfilment", 1);
        }

        @Override
        public String initialState(String sku) {
            return "new";
        }

        @Override
        public String evolve(String s, Fact fact, Instant at) {
            return switch (fact) {
                case ActivityCompleted(var step, Reserved r) -> "reserved:" + r.id();
                case SignalReceived(Packed p) -> "packed";
                default -> s;
            };
        }

        @Override
        public List<Effect> decide(String s, Fact fact, Instant at) {
            return switch (fact) {
                case Started(String sku) -> List.of(schedule("reserve", new Reserve(sku)));
                case ActivityCompleted(var step, Reserved r) -> List.of(schedule("charge", new Charge(100)));
                case ActivityCompleted(var step, var result) when step.is("charge") -> List.of(startTimer("warehouse", Duration.ofDays(3)));
                case SignalReceived(Packed p) -> List.of(cancelTimer("warehouse"), complete("shipped"));
                case TimerFired(var timer) when timer.is("warehouse") -> List.of(fail("warehouse timed out"));
                case ActivityFailed(var step, var failure) -> List.of(fail(step + ": " + failure.message()));
                default -> List.of();
            };
        }
    }

    ShadowRun base() {
        return ShadowRun.of(new Fulfilment())
                        .startingAt(START)
                        .input("sku-1")
                        .stub(Reserve.class, r -> new Reserved("R-1"))
                        .stub(Charge.class, r -> "charged");
    }

    @Test
    void a_signal_before_the_timeout_completes_and_the_cancelled_timer_never_fires() {
        var result = base().signal(Duration.ofHours(4), new Packed()).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("shipped"));
        assertThat(result.finalState()).isEqualTo("packed");
        assertThat(result.trace()).extracting(TraceEntry::fact)
                                  .containsExactly(new Started("sku-1"),
                                                   new ActivityCompleted(StepId.of("reserve"), new Reserved("R-1")),
                                                   new ActivityCompleted(StepId.of("charge"), "charged"),
                                                   new SignalReceived(new Packed()));
        assertThat(result.trace().getLast().at()).isEqualTo(START.plus(Duration.ofHours(4)));
        assertThat(result.trace().getLast().effects()).containsExactly(cancelTimer("warehouse"), complete("shipped"));
    }

    @Test
    void the_virtual_clock_jumps_to_the_next_due_timer() {
        var result = base().run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("warehouse timed out"));
        assertThat(result.trace().getLast().fact()).isEqualTo(new TimerFired(TimerId.of("warehouse")));
        assertThat(result.trace().getLast().at()).isEqualTo(START.plus(Duration.ofDays(3)));
    }

    @Test
    void a_signal_id_above_256_characters_is_refused() {
        var run = base();

        assertThatThrownBy(() -> run.signal(Duration.ofHours(4), new Packed(), "e".repeat(257)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 256 characters");
        assertThat(run.signal(Duration.ofHours(4), new Packed(), "e".repeat(256)).run().outcome()).isEqualTo(new ShadowOutcome.Completed("shipped"));
    }

    @Test
    void a_signal_after_the_timeout_is_never_delivered_because_the_instance_has_stopped() {
        var result = base().signal(Duration.ofDays(4), new Packed()).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("warehouse timed out"));
        assertThat(result.trace()).extracting(TraceEntry::fact).doesNotContain(new SignalReceived(new Packed()));
    }

    @Test
    void a_stub_that_throws_produces_activity_failed_without_retries() {
        var result = base().stub(Charge.class, r -> {
            throw new IllegalStateException("card declined");
        }).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("charge: card declined"));
        assertThat(result.trace()).extracting(TraceEntry::fact)
                                  .contains(new ActivityFailed(StepId.of("charge"), new Failure(IllegalStateException.class.getName(), "card declined", false)));
    }

    @Test
    void strict_mode_throws_on_an_unstubbed_activity_with_the_result_so_far() {
        var run = ShadowRun.of(new Fulfilment()).input("sku-1").stub(Reserve.class, r -> new Reserved("R-1"));

        assertThatThrownBy(run::run)
                .isInstanceOfSatisfying(UnstubbedActivityException.class, e -> {
                    assertThat((Object) e.step()).isEqualTo(StepId.of("charge"));
                    assertThat((Object) e.requestType()).isEqualTo(Charge.class);
                    assertThat(e.partialResult().outcome()).isEqualTo(new ShadowOutcome.Waiting());
                    assertThat(e.partialResult().unstubbed()).containsExactly(StepId.of("charge"));
                    assertThat(e.partialResult().trace()).hasSize(2);
                });
    }

    @Test
    void lenient_mode_completes_an_unstubbed_activity_with_a_placeholder_and_lists_it() {
        var result = ShadowRun.of(new Fulfilment()).lenient().input("sku-1").run();

        assertThat(result.unstubbed()).containsExactly(StepId.of("reserve"));
        assertThat(result.trace().get(1).fact()).isEqualTo(new ActivityCompleted(StepId.of("reserve"), new UnstubbedResult(StepId.of("reserve"), new Reserve("sku-1"))));
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Waiting());
    }

    @Test
    void the_default_start_is_the_epoch_never_the_wall_clock() {
        var result = ShadowRun.of(new Fulfilment()).input("sku-1").stub(Reserve.class, r -> new Reserved("R-1")).stub(Charge.class, r -> "c").run();

        assertThat(result.trace().getFirst().at()).isEqualTo(Instant.EPOCH);
    }

    @Test
    void a_stub_for_a_supertype_resolves_a_subtype_request() {
        var result = ShadowRun.of(new Fulfilment()).startingAt(START).input("sku-1")
                              .stub(Record.class, r -> r instanceof Reserve ? new Reserved("R-9") : "charged")
                              .signal(Duration.ofMinutes(1), new Packed())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("shipped"));
    }

    @Test
    void a_divergence_ends_the_run_as_diverged() {
        var diverging = new WorkflowDefinition<String, Integer>() {
            public WorkflowType type() {return WorkflowType.of("Diverging", 1);}

            public Integer initialState(String input) {return 0;}

            public Integer evolve(Integer s, Fact f, Instant at) {return s + 1;}

            public List<Effect> decide(Integer s, Fact f, Instant at) {return List.of(schedule("a", new Reserve("v" + s)));}
        };

        var result = ShadowRun.of(diverging).input("x").stub(Reserve.class, r -> new Reserved("R")).run();

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Diverged.class);
        assertThat(((ShadowOutcome.Diverged) result.outcome()).reason()).contains("step 'a'");
    }

    @Test
    void nothing_left_to_deliver_ends_the_run_as_waiting() {
        var waiting = new WorkflowDefinition<String, String>() {
            public WorkflowType type() {return WorkflowType.of("Waiting", 1);}

            public String initialState(String input) {return input;}

            public String evolve(String s, Fact f, Instant at) {return s;}

            public List<Effect> decide(String s, Fact f, Instant at) {return List.of();}
        };

        assertThat(ShadowRun.of(waiting).input("x").run().outcome()).isEqualTo(new ShadowOutcome.Waiting());
    }

    @Test
    void a_timer_that_re_arms_forever_is_stopped_by_the_transition_bound() {
        var forever = new WorkflowDefinition<String, String>() {
            public WorkflowType type() {return WorkflowType.of("Forever", 1);}

            public String initialState(String input) {return input;}

            public String evolve(String s, Fact f, Instant at) {return s;}

            public List<Effect> decide(String s, Fact f, Instant at) {return List.of(startTimer("poll", Duration.ofMinutes(1)));}
        };

        assertThatThrownBy(() -> ShadowRun.of(forever).input("x").run()).isInstanceOf(IllegalStateException.class)
                                                                        .hasMessageContaining("exceeded " + ShadowRun.MAX_TRANSITIONS);
    }

    @Test
    void run_without_input_is_refused() {
        assertThatThrownBy(() -> ShadowRun.of(new Fulfilment()).run()).isInstanceOf(IllegalStateException.class);
    }
}
