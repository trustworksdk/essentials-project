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

package dk.trustworks.essentials.components.workflows.engine;

import ch.qos.logback.classic.*;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.Fact.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.ActivityScheduled;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.FactIgnored;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.TimerCancelled;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.WorkflowDiverged;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.WorkflowStarted;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.*;
import java.util.*;
import java.util.function.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Given facts, expect effects: the transition loop against a small scripted definition.
 */
class TransitionLoopTest {
    static final Instant    T0 = Instant.parse("2026-12-14T09:00:00Z");
    static final WorkflowId ID = WorkflowId.of("wf-1");

    record Req(String value) {}

    /**
     * A definition whose state is the list of facts seen and whose decide is a function given by the test.
     */
    static class Scripted implements WorkflowDefinition<String, List<Fact>> {
        final BiFunction<List<Fact>, Fact, List<Effect>> decider;

        Scripted(BiFunction<List<Fact>, Fact, List<Effect>> decider) {
            this.decider = decider;
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of("Scripted", 1);
        }

        @Override
        public List<Fact> initialState(String input) {
            return List.of();
        }

        @Override
        public List<Fact> evolve(List<Fact> state, Fact fact, Instant at) {
            var next = new ArrayList<>(state);
            next.add(fact);
            return List.copyOf(next);
        }

        @Override
        public List<Effect> decide(List<Fact> state, Fact fact, Instant at) {
            return decider.apply(state, fact);
        }
    }

    /**
     * Without the double run, so a test can count {@code decide} calls; the double run has its own tests below.
     */
    TransitionLoop loop = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals());

    @Test
    void started_runs_decide_with_the_transition_timestamp_and_records_the_effects() {
        var seenAt = new ArrayList<Instant>();
        var definition = new WorkflowDefinition<String, String>() {
            public WorkflowType type() {return WorkflowType.of("At", 1);}

            public String initialState(String input) {return input;}

            public String evolve(String s, Fact f, Instant at) {return s;}

            public List<Effect> decide(String s, Fact f, Instant at) {
                seenAt.add(at);
                return List.of(schedule("a", new Req(s)), startTimer("t", Duration.ofHours(1)));
            }
        };

        var result = loop.start(definition, ID, "x", T0);

        assertThat(seenAt).containsExactly(T0);
        assertThat(result.recorded()).containsExactly(schedule("a", new Req("x")), startTimer("t", Duration.ofHours(1)));
        assertThat(result.appended()).hasSize(3);
        assertThat(result.appended().get(0)).isEqualTo(new WorkflowStarted(WorkflowType.of("At", 1), "x", T0));
        assertThat(result.view().pendingTimers()).containsEntry(TimerId.of("t"), T0.plus(Duration.ofHours(1)));
        assertThat(result.view().isOpen(StepId.of("a"))).isTrue();
    }

    @Test
    void a_business_key_is_recorded_in_workflow_started_and_reported_by_the_status() {
        var store = new InMemoryHistoryStore();
        var keyed = new TransitionLoop(store, ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals());
        var definition = new Scripted((state, fact) -> List.of());

        var result = keyed.transition(definition, ID, new Fact.Started("x"), T0, List.of(), "order-42");

        assertThat(result.appended().getFirst()).isEqualTo(new WorkflowStarted(WorkflowType.of("Scripted", 1), "x", T0, "order-42"));
        assertThat(result.view().businessKey()).contains("order-42");
        assertThat(keyed.view(WorkflowName.of("Scripted"), ID).toStatus(ID, 0).orElseThrow().businessKey()).isEqualTo("order-42");
        // the business key only applies to a start
        var signalled = keyed.transition(definition, ID, new Fact.SignalReceived("s"), T0, store.load(WorkflowName.of("Scripted"), ID), "ignored");
        assertThat(signalled.appended().getFirst()).isEqualTo(new HistoryEvent.SignalReceived("s", T0));
    }

    @Test
    void a_start_without_a_business_key_records_none() {
        var result = loop.start(new Scripted((state, fact) -> List.of()), ID, "x", T0);

        assertThat(((WorkflowStarted) result.appended().getFirst()).businessKey()).isNull();
        assertThat(result.view().businessKey()).isEmpty();
        assertThat(result.view().toStatus(ID, 0).orElseThrow().businessKey()).isNull();
    }

    @Test
    void the_state_is_folded_from_the_history_on_every_transition() {
        var definition = new Scripted((s, f) -> f instanceof Started ? List.of(schedule("a", new Req("1"))) : List.of());
        loop.start(definition, ID, "in", T0);
        loop.transition(definition, ID, new SignalReceived("s1"), T0.plusSeconds(1));

        var result = loop.transition(definition, ID, new ActivityCompleted(StepId.of("a"), "done"), T0.plusSeconds(2));

        assertThat(result.state()).containsExactly(new Started("in"), new SignalReceived("s1"), new ActivityCompleted(StepId.of("a"), "done"));
        assertThat(loop.state(definition, ID)).contains(result.state());
    }

    @Test
    void a_re_issued_schedule_with_an_equal_request_is_dropped() {
        var definition = new Scripted((s, f) -> List.of(schedule("a", new Req("same"))));
        loop.start(definition, ID, "in", T0);

        var result = loop.transition(definition, ID, new SignalReceived("again"), T0.plusSeconds(1));

        assertThat(result.recorded()).isEmpty();
        assertThat(result.dropped()).containsExactly(schedule("a", new Req("same")));
        assertThat(result.appended()).containsExactly(new HistoryEvent.SignalReceived("again", T0.plusSeconds(1)));
        assertThat(result.view().isStopped()).isFalse();
    }

    @Test
    void a_re_issued_schedule_after_the_step_completed_is_still_dropped() {
        var definition = new Scripted((s, f) -> List.of(schedule("a", new Req("same"))));
        loop.start(definition, ID, "in", T0);

        var result = loop.transition(definition, ID, new ActivityCompleted(StepId.of("a"), "r"), T0.plusSeconds(1));

        assertThat(result.dropped()).hasSize(1);
        assertThat(result.view().scheduled(StepId.of("a"))).isPresent();
        assertThat(result.view().isOpen(StepId.of("a"))).isFalse();
    }

    @Test
    void a_re_issued_schedule_with_a_different_request_diverges_and_records_no_effect() {
        var definition = new Scripted((s, f) -> f instanceof Started
                                               ? List.of(schedule("a", new Req("first")))
                                               : List.of(startTimer("t", Duration.ofMinutes(1)), schedule("a", new Req("second"))));
        loop.start(definition, ID, "in", T0);

        var result = loop.transition(definition, ID, new SignalReceived("s"), T0.plusSeconds(1));

        assertThat(result.view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
        assertThat(result.view().stopReason()).get().asString().contains("step 'a'").contains(Req.class.getName()).doesNotContain("first", "second");
        assertThat(result.view().toStatus(ID, 0).orElseThrow().lastError()).contains("step 'a'").doesNotContain("first", "second");
        assertThat(result.recorded()).isEmpty();
        assertThat(result.view().pendingTimers()).isEmpty();
        assertThat(result.appended()).hasSize(2).last().isInstanceOf(WorkflowDiverged.class);
    }

    @Test
    void the_same_step_twice_in_one_decide_result_is_checked_against_the_first() {
        var equal = new Scripted((s, f) -> List.of(schedule("a", new Req("x")), schedule("a", new Req("x"))));
        assertThat(loop.start(equal, ID, "in", T0).dropped()).hasSize(1);

        var different = new Scripted((s, f) -> List.of(schedule("a", new Req("x")), schedule("a", new Req("y"))));
        assertThat(loop.start(different, WorkflowId.of("wf-2"), "in", T0).view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
    }

    @Test
    void a_request_no_activity_handles_diverges() {
        loop = new TransitionLoop(new InMemoryHistoryStore(), requestType -> Optional.empty(), RequestEquality.typeNameAndEquals());
        var definition = new Scripted((s, f) -> List.of(schedule("a", new Req("x"))));

        var result = loop.start(definition, ID, "in", T0);

        assertThat(result.view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
        assertThat(result.view().stopReason()).get().asString().contains(Req.class.getName()).contains("no registered activity");
    }

    @Test
    void the_resolved_activity_type_is_recorded_with_the_schedule() {
        loop = new TransitionLoop(new InMemoryHistoryStore(), requestType -> Optional.of("Test.Activity"), RequestEquality.typeNameAndEquals());
        var definition = new Scripted((s, f) -> List.of(schedule("a", new Req("x"))));

        var result = loop.start(definition, ID, "in", T0);

        assertThat(result.view().scheduled(StepId.of("a"))).get().extracting(ActivityScheduled::activityType).isEqualTo("Test.Activity");
    }

    @Test
    void after_complete_every_further_fact_is_recorded_as_ignored() {
        var decided = new ArrayList<Fact>();
        var definition = new Scripted((s, f) -> {
            decided.add(f);
            return f instanceof SignalReceived ? List.of(complete("done")) : List.of(schedule("a", new Req("x")));
        });
        loop.start(definition, ID, "in", T0);
        var completed = loop.transition(definition, ID, new SignalReceived("go"), T0.plusSeconds(1));
        assertThat(completed.view().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThat(completed.view().result()).contains("done");

        var late = loop.transition(definition, ID, new ActivityCompleted(StepId.of("a"), "late"), T0.plusSeconds(2));

        assertThat(late.ignored()).isTrue();
        assertThat(late.appended()).containsExactly(new FactIgnored(new ActivityCompleted(StepId.of("a"), "late"), "instance is COMPLETED", T0.plusSeconds(2)));
        assertThat(decided).hasSize(2);
        assertThat(late.state()).doesNotContain(new ActivityCompleted(StepId.of("a"), "late"));
    }

    @Test
    void after_fail_every_further_fact_is_recorded_as_ignored() {
        var definition = new Scripted((s, f) -> List.of(fail("no")));
        loop.start(definition, ID, "in", T0);

        var late = loop.transition(definition, ID, new SignalReceived("x"), T0.plusSeconds(1));

        assertThat(late.ignored()).isTrue();
        assertThat(late.view().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
        assertThat(late.view().stopReason()).contains("no");
    }

    @Test
    void after_a_divergence_every_further_fact_is_recorded_as_ignored() {
        loop = new TransitionLoop(new InMemoryHistoryStore(), requestType -> Optional.empty(), RequestEquality.typeNameAndEquals());
        var definition = new Scripted((s, f) -> List.of(schedule("a", new Req("x"))));
        loop.start(definition, ID, "in", T0);

        assertThat(loop.transition(definition, ID, new SignalReceived("x"), T0.plusSeconds(1)).ignored()).isTrue();
    }

    @Test
    void an_effect_after_a_terminal_effect_in_the_same_list_diverges() {
        var definition = new Scripted((s, f) -> List.of(complete("secret-result"), schedule("a", new Req("secret-request"))));

        var result = loop.start(definition, ID, "in", T0);

        assertThat(result.view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
        assertThat(result.view().stopReason()).contains("decide returned ScheduleActivity of step 'a' after the terminal effect Complete in the same list");
    }

    @Test
    void effects_before_a_terminal_effect_are_recorded() {
        var definition = new Scripted((s, f) -> List.of(schedule("refund", new Req("x")), fail("not fulfilled")));

        var result = loop.start(definition, ID, "in", T0);

        assertThat(result.recorded()).containsExactly(schedule("refund", new Req("x")), fail("not fulfilled"));
        assertThat(result.view().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
    }

    /** Continues once from input "in" to "next"; generation "next" schedules a poll */
    static Scripted continuing() {
        return new Scripted((s, f) -> f instanceof Started started
                                      ? started.input().equals("in") ? List.of(new Effect.ContinueAsNew("next")) : List.of(schedule("poll", new Req("x")))
                                      : List.of());
    }

    @Test
    void continue_as_new_closes_the_generation_and_the_next_one_starts_with_the_new_input_and_business_key() {
        var definition = continuing();

        var closed = loop.transition(definition, ID, new Started("in"), T0, List.of(), "order-42");

        assertThat(closed.appended().getLast()).isEqualTo(new HistoryEvent.WorkflowContinuedAsNew("next", 1, T0));
        assertThat(closed.recorded()).containsExactly(new Effect.ContinueAsNew("next"));
        assertThat(closed.view().isStopped()).isTrue();
        assertThat(TransitionLoop.continuedAsNew(closed)).isPresent();

        var continuation = loop.continueAsNew(definition, ID, closed, "order-42");

        assertThat(continuation.generation()).isEqualTo(1);
        assertThat(continuation.transitions()).hasSize(1);
        var started = continuation.lastGeneration();
        assertThat(started.appended()).hasSize(2);
        assertThat(started.appended().getFirst()).isEqualTo(new WorkflowStarted(WorkflowType.of("Scripted", 1), "next", T0, "order-42"));
        assertThat(((ActivityScheduled) started.appended().get(1)).step().toString()).isEqualTo("poll");
        assertThat(TransitionLoop.continuedAsNew(started)).isEmpty();
        assertThat(loop.generation(1).generation()).isEqualTo(1);
        assertThat(loop.store().load(WorkflowName.of("Scripted"), ID)).hasSize(2);
        assertThat(loop.generation(1).store().load(WorkflowName.of("Scripted"), ID)).isEqualTo(started.appended());

        // a later generation continues to the one after it
        var secondDefinition = new Scripted((s, f) -> f instanceof SignalReceived ? List.of(new Effect.ContinueAsNew("in")) : List.of(schedule("poll", new Req("x"))));
        var second = loop.generation(1).transition(secondDefinition, ID, new SignalReceived("again"), T0.plusSeconds(1));
        assertThat(second.appended().getLast()).isEqualTo(new HistoryEvent.WorkflowContinuedAsNew("in", 2, T0.plusSeconds(1)));
    }

    private TransitionResult<List<Fact>> signal(TransitionLoop generation, Scripted definition, String signalId) {
        return generation.transition(definition, ID, new SignalReceived("go"), T0, generation.store().load(WorkflowName.of("Scripted"), ID),
                                     FactDetails.ofSignal(signalId));
    }

    @Test
    void a_repeated_signal_id_is_recorded_as_ignored_also_after_the_instance_stopped() {
        var definition = new Scripted((s, f) -> s.size() == 3 ? List.of(complete("done")) : List.of());
        loop.start(definition, ID, "in", T0);

        var first = signal(loop, definition, "e-1");
        var repeated = signal(loop, definition, "e-1");
        var second = signal(loop, definition, "e-2");
        var afterStop = signal(loop, definition, "e-2");

        assertThat(first.appended()).containsExactly(new HistoryEvent.SignalReceived("go", T0, "e-1"));
        assertThat(repeated.appended()).containsExactly(new FactIgnored(new SignalReceived("go"), "signal id 'e-1' was already received", T0));
        assertThat(repeated.state()).as("not folded").hasSize(2);
        assertThat(second.view().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThat(afterStop.appended()).containsExactly(new FactIgnored(new SignalReceived("go"), "signal id 'e-2' was already received", T0));
    }

    @Test
    void a_signal_id_is_remembered_for_the_generation_after_the_one_that_received_it() {
        var definition = new Scripted((s, f) -> f instanceof SignalReceived ? List.of(new Effect.ContinueAsNew("in")) : List.of());
        loop.start(definition, ID, "in", T0);
        var next = loop.continueAsNew(definition, ID, signal(loop, definition, "e-1"), null).lastGeneration();

        assertThat(next.appended().getFirst()).isEqualTo(new WorkflowStarted(WorkflowType.of("Scripted", 1), "in", T0, null, List.of("e-1")));
        assertThat(signal(loop.generation(1), definition, "e-1").ignored()).isTrue();

        // generation 2 carries generation 1's own ids only, so the list does not grow with every generation
        var third = loop.generation(1).continueAsNew(definition, ID, signal(loop.generation(1), definition, "e-2"), null).lastGeneration();
        assertThat(((WorkflowStarted) third.appended().getFirst()).previousSignalIds()).containsExactly("e-2");
        assertThat(signal(loop.generation(2), definition, "e-1").ignored()).isFalse();
    }

    private Scripted carryingWithIds(List<Object> carried, Function<Fact, List<Effect>> decider) {
        return new Scripted((s, f) -> s.getFirst().equals(new Started("in")) ? (s.size() == 4 ? List.of(new Effect.ContinueAsNew("next")) : List.of()) : decider.apply(f)) {
            @Override
            public List<Object> unconsumedSignals(List<Fact> state) {
                return state.getFirst().equals(new Started("in")) ? carried : List.of();
            }
        };
    }

    /** Generation 0 receives the equal signals "go" with the ids e-1, e-2 and e-3 and continues as new on the third */
    private Continuation<List<Fact>> continueWithIds(Scripted definition) {
        loop.start(definition, ID, "in", T0);
        signal(loop, definition, "e-1");
        signal(loop, definition, "e-2");
        return loop.continueAsNew(definition, ID, signal(loop, definition, "e-3"), null);
    }

    @Test
    void a_carried_signal_keeps_its_id_and_a_redelivery_of_it_or_of_a_consumed_one_is_ignored() {
        var definition = carryingWithIds(List.of("go", "go"), f -> List.of());

        var newest = continueWithIds(definition).lastGeneration();

        assertThat(newest.appended()).as("the consumed one of equal signals is the oldest")
                                     .containsExactly(new WorkflowStarted(definition.type(), "next", T0, null, List.of("e-1", "e-2", "e-3")),
                                                      new HistoryEvent.SignalReceived("go", T0, "e-2"),
                                                      new HistoryEvent.SignalReceived("go", T0, "e-3"));
        assertThat(List.of("e-1", "e-2", "e-3")).allMatch(id -> signal(loop.generation(1), definition, id).ignored());
        assertThat(signal(loop.generation(1), definition, "e-4").ignored()).isFalse();
    }

    @Test
    void signal_ids_survive_a_generation_that_starts_and_ends_within_one_continue() {
        var definition = carryingWithIds(List.of("go"), f -> f instanceof SignalReceived ? List.of(new Effect.ContinueAsNew("last")) : List.of());

        var continuation = continueWithIds(definition);

        assertThat(continuation.generation()).isEqualTo(2);
        assertThat(continuation.lastGeneration().appended()).containsExactly(new WorkflowStarted(definition.type(), "last", T0, null, List.of("e-1", "e-2", "e-3")));
        assertThat(List.of("e-1", "e-2", "e-3")).allMatch(id -> signal(loop.generation(2), definition, id).ignored());
    }

    @Test
    void a_redelivery_of_a_carried_signal_the_stopped_generation_never_took_is_ignored_as_already_received() {
        var definition = carryingWithIds(List.of("go"), f -> List.of(complete("done")));
        continueWithIds(definition);

        assertThat(signal(loop.generation(1), definition, "e-3").appended())
                .containsExactly(new FactIgnored(new SignalReceived("go"), "signal id 'e-3' was already received", T0));
    }

    @Test
    void a_carried_payload_that_equals_no_received_signal_is_delivered_without_an_id() {
        var definition = carryingWithIds(List.of("changed"), f -> List.of());

        var newest = continueWithIds(definition).lastGeneration();

        assertThat(newest.appended().getLast()).isEqualTo(new HistoryEvent.SignalReceived("changed", T0));
        assertThat(signal(loop.generation(1), definition, "e-3").ignored()).isTrue();
    }

    @Test
    void a_signal_id_above_the_maximum_length_is_refused_with_nothing_recorded() {
        var definition = new Scripted((s, f) -> List.of());
        loop.start(definition, ID, "in", T0);
        var longest = "e".repeat(FactDetails.MAX_SIGNAL_ID_LENGTH);

        assertThatThrownBy(() -> signal(loop, definition, longest + "e"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A signal id must be at most 256 characters long, but this one has 257");
        assertThat(loop.store().load(WorkflowName.of("Scripted"), ID)).hasSize(1);

        assertThat(signal(loop, definition, longest).appended()).containsExactly(new HistoryEvent.SignalReceived("go", T0, longest));
    }

    @Test
    void a_recorded_signal_id_above_the_maximum_length_is_still_replayed_and_handed_on() {
        var recordedId = "e".repeat(FactDetails.MAX_SIGNAL_ID_LENGTH + 1);
        var recorded = new HistoryEvent.SignalReceived("go", T0, recordedId);
        assertThat(FactDetails.of(recorded).signalId()).isEqualTo(recordedId);

        var definition = carryingWithIds(List.of("go", "go", "go"), f -> List.of());
        loop.start(definition, ID, "in", T0);
        loop.store().append(WorkflowName.of("Scripted"), ID, 1, List.of(recorded));
        signal(loop, definition, "e-2");
        var newest = loop.continueAsNew(definition, ID, signal(loop, definition, "e-3"), null).lastGeneration();

        assertThat(newest.appended()).containsExactly(new WorkflowStarted(definition.type(), "next", T0, null, List.of(recordedId, "e-2", "e-3")),
                                                      recorded,
                                                      new HistoryEvent.SignalReceived("go", T0, "e-2"),
                                                      new HistoryEvent.SignalReceived("go", T0, "e-3"));
    }

    @Test
    void a_first_decide_that_continues_as_new_again_is_refused() {
        var definition = new Scripted((s, f) -> List.of(new Effect.ContinueAsNew("again")));
        var closed = loop.start(definition, ID, "in", T0);

        assertThatThrownBy(() -> loop.continueAsNew(definition, ID, closed, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("first decide of generation 1");
    }

    /** Continues as new on every signal; its unconsumed signals are those {@code unconsumed} picks from its state */
    static Scripted continuingOnSignal(Function<List<Object>, List<Object>> unconsumed) {
        return new Scripted((s, f) -> f instanceof SignalReceived ? List.of(new Effect.ContinueAsNew("next")) : List.of()) {
            @Override
            public List<Object> unconsumedSignals(List<Fact> state) {
                return unconsumed.apply(state.stream().filter(SignalReceived.class::isInstance).map(f -> ((SignalReceived) f).signal()).toList());
            }
        };
    }

    @Test
    void a_generation_that_continues_again_on_a_carried_signal_without_consuming_it_is_refused() {
        var definition = continuingOnSignal(received -> received);
        loop.start(definition, ID, "in", T0);
        var closed = loop.transition(definition, ID, new SignalReceived("never taken"), T0);

        assertThatThrownBy(() -> loop.continueAsNew(definition, ID, closed, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("generation 1 on a signal carried over");
    }

    @Test
    void a_definition_that_reports_no_unconsumed_signals_starts_the_next_generation_without_any() {
        var definition = continuingOnSignal(received -> List.of());
        loop.start(definition, ID, "in", T0);
        var closed = loop.transition(definition, ID, new SignalReceived("handled"), T0);

        assertThat(loop.continueAsNew(definition, ID, closed, null).lastGeneration().appended())
                .containsExactly(new WorkflowStarted(WorkflowType.of("Scripted", 1), "next", T0, null));
    }

    /**
     * Generation 0 (input "in") continues at once with input "next" and leaves {@code carried} unconsumed; later
     * generations are decided by {@code decider} and consume every signal they receive
     */
    static Scripted carrying(List<Object> carried, Function<Fact, List<Effect>> decider) {
        var generation0 = new Started("in");
        return new Scripted((s, f) -> generation0.equals(f) ? List.of(new Effect.ContinueAsNew("next")) : decider.apply(f)) {
            @Override
            public List<Object> unconsumedSignals(List<Fact> state) {
                return generation0.equals(state.getFirst()) ? carried : List.of();
            }
        };
    }

    @Test
    void a_continuation_over_two_generations_reports_only_the_newest_ones_entries_and_effects_as_its_last_generation() {
        var definition = carrying(List.of("again"), f -> f instanceof Started started
                                                         ? List.of(schedule("poll", new Req(started.input().toString())))
                                                         : List.of(new Effect.ContinueAsNew("last")));
        var closed = loop.start(definition, ID, "in", T0);

        var continuation = loop.continueAsNew(definition, ID, closed, null);

        assertThat(continuation.generation()).isEqualTo(2);
        assertThat(continuation.transitions().stream().map(TransitionResult::fact))
                .containsExactly(new Started("next"), new SignalReceived("again"), new Started("last"));
        var newest = continuation.lastGeneration();
        assertThat(newest.fact()).isEqualTo(new Started("last"));
        assertThat(newest.recorded()).containsExactly(schedule("poll", new Req("last")));
        assertThat(newest.appended()).hasSize(2).isEqualTo(loop.generation(2).store().load(definition.type().name(), ID));
    }

    @Test
    void carried_signals_after_one_that_stops_the_new_generation_are_recorded_as_ignored() {
        var definition = carrying(List.of("first", "second"), f -> f instanceof SignalReceived ? List.of(complete("done")) : List.of());
        var closed = loop.start(definition, ID, "in", T0);

        var newest = loop.continueAsNew(definition, ID, closed, null).lastGeneration();

        assertThat(newest.appended().getLast()).isEqualTo(new FactIgnored(new SignalReceived("second"), "instance is COMPLETED", T0));
        assertThat(newest.view().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
    }

    @Test
    void carried_signals_are_recorded_as_ignored_when_the_first_decide_stops_the_new_generation() {
        var definition = carrying(List.of("first", "second"), f -> List.of(complete("done")));
        var closed = loop.start(definition, ID, "in", T0);

        var newest = loop.continueAsNew(definition, ID, closed, null).lastGeneration();

        assertThat(newest.appended()).endsWith(new FactIgnored(new SignalReceived("first"), "instance is COMPLETED", T0),
                                               new FactIgnored(new SignalReceived("second"), "instance is COMPLETED", T0));
        assertThat(newest.view().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
    }

    @Test
    void carried_signals_count_towards_the_new_generations_history_limit() {
        loop = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(),
                                  DeterminismVerification.off(), TransitionLimits.of(1, 1, 3, payload -> 0));
        var fits = carrying(List.of("1", "2"), f -> List.of());
        var closed = loop.start(fits, ID, "in", T0);
        assertThat(loop.continueAsNew(fits, ID, closed, null).lastGeneration().appended()).hasSize(3);

        var tooMany = carrying(List.of("1", "2", "3"), f -> List.of());
        var other = WorkflowId.of("wf-2");
        var otherClosed = loop.start(tooMany, other, "in", T0);
        assertThatThrownBy(() -> loop.continueAsNew(tooMany, other, otherClosed, null))
                .isInstanceOf(WorkflowLimitExceededException.class)
                .hasMessageContaining("maxHistoryEvents (3)");
    }

    @Test
    void an_effect_after_continue_as_new_in_the_same_list_diverges() {
        var definition = new Scripted((s, f) -> List.of(new Effect.ContinueAsNew("next"), schedule("late", new Req("x"))));

        assertThat(loop.start(definition, ID, "in", T0).view().stopReason()).get().asString().contains("after the terminal effect");
    }

    @Test
    void continue_as_new_with_another_input_on_the_second_run_is_not_deterministic() {
        var calls = new int[1];
        var definition = new Scripted((s, f) -> List.of(new Effect.ContinueAsNew("next-" + calls[0]++)));

        assertThatThrownBy(() -> TransitionLoop.inMemory().start(definition, ID, "in", T0))
                .isInstanceOf(NonDeterministicWorkflowException.class);
    }

    @Test
    void the_same_continue_as_new_on_both_runs_passes_the_double_run() {
        var inMemory = TransitionLoop.inMemory();

        var closed = inMemory.start(continuing(), ID, "in", T0);
        var started = inMemory.continueAsNew(continuing(), ID, closed, null).lastGeneration();

        assertThat(started.view().status()).isEqualTo(WorkflowInstanceStatus.RUNNING);
    }

    @Test
    void a_cancelled_timer_that_fires_is_ignored() {
        var definition = new Scripted((s, f) -> f instanceof Started ? List.of(startTimer("t", Duration.ofHours(1))) : List.of(cancelTimer("t")));
        loop.start(definition, ID, "in", T0);
        var cancelled = loop.transition(definition, ID, new SignalReceived("stop"), T0.plusSeconds(1));
        assertThat(cancelled.appended()).contains(new TimerCancelled(TimerId.of("t"), T0.plusSeconds(1)));

        var fired = loop.transition(definition, ID, new TimerFired(TimerId.of("t")), T0.plus(Duration.ofHours(1)));

        assertThat(fired.ignored()).isTrue();
        assertThat(((FactIgnored) fired.appended().getFirst()).reason()).contains("timer 't' is not pending");
    }

    @Test
    void starting_a_pending_timer_again_is_dropped_and_keeps_its_due_time() {
        var definition = new Scripted((s, f) -> List.of(startTimer("t", Duration.ofHours(1))));
        loop.start(definition, ID, "in", T0);

        var result = loop.transition(definition, ID, new SignalReceived("s"), T0.plus(Duration.ofMinutes(30)));

        assertThat(result.dropped()).containsExactly(startTimer("t", Duration.ofHours(1)));
        assertThat(result.view().pendingTimers()).containsEntry(TimerId.of("t"), T0.plus(Duration.ofHours(1)));
    }

    @Test
    void a_fired_timer_can_be_started_again_by_the_transition_it_fires() {
        var definition = new Scripted((s, f) -> List.of(startTimer("poll", Duration.ofMinutes(5))));
        loop.start(definition, ID, "in", T0);

        var result = loop.transition(definition, ID, new TimerFired(TimerId.of("poll")), T0.plus(Duration.ofMinutes(5)));

        assertThat(result.recorded()).hasSize(1);
        assertThat(result.view().pendingTimers()).containsEntry(TimerId.of("poll"), T0.plus(Duration.ofMinutes(10)));
    }

    @Test
    void cancelling_a_timer_that_is_not_pending_is_dropped() {
        var definition = new Scripted((s, f) -> List.of(cancelTimer("never")));

        assertThat(loop.start(definition, ID, "in", T0).dropped()).containsExactly(cancelTimer("never"));
    }

    @Test
    void a_result_for_a_step_that_is_not_open_is_ignored() {
        var definition = new Scripted((s, f) -> f instanceof Started ? List.of(schedule("a", new Req("x"))) : List.of());
        loop.start(definition, ID, "in", T0);

        assertThat(loop.transition(definition, ID, new ActivityCompleted(StepId.of("unknown"), "r"), T0).ignored()).isTrue();
        assertThat(loop.transition(definition, ID, new ActivityCompleted(StepId.of("a"), "r"), T0).ignored()).isFalse();
        var duplicate = loop.transition(definition, ID, new ActivityFailed(StepId.of("a"), Failure.timeout("late")), T0);
        assertThat(duplicate.ignored()).isTrue();
        assertThat(((FactIgnored) duplicate.appended().getFirst()).reason()).contains("already completed or failed");
    }

    @Test
    void an_exception_from_decide_appends_nothing() {
        var definition = new Scripted((s, f) -> {
            if (f instanceof SignalReceived) {
                throw new IllegalStateException("boom");
            }
            return List.of();
        });
        loop.start(definition, ID, "in", T0);

        assertThatThrownBy(() -> loop.transition(definition, ID, new SignalReceived("x"), T0)).hasMessage("boom");
        assertThat(loop.store().load(definition.type().name(), ID)).hasSize(1);
    }

    @Test
    void start_is_refused_for_an_existing_instance_and_other_facts_for_a_missing_one() {
        var definition = new Scripted((s, f) -> List.of());
        assertThatThrownBy(() -> loop.transition(definition, ID, new SignalReceived("x"), T0)).isInstanceOf(IllegalStateException.class);
        loop.start(definition, ID, "in", T0);
        assertThatThrownBy(() -> loop.start(definition, ID, "in", T0)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_stale_history_size_is_a_concurrent_append() {
        var store = new InMemoryHistoryStore();
        store.append(WorkflowName.of("X"), ID, 0, List.of(new HistoryEvent.SignalReceived("a", T0)));

        assertThatThrownBy(() -> store.append(WorkflowName.of("X"), ID, 0, List.of(new HistoryEvent.SignalReceived("b", T0))))
                .isInstanceOf(ConcurrentHistoryAppendException.class);
    }

    @Test
    void request_equality_compares_type_names_and_values() {
        var equality = RequestEquality.typeNameAndEquals();
        assertThat(equality.equal(new Req("a"), new Req("a"))).isTrue();
        assertThat(equality.equal(new Req("a"), new Req("b"))).isFalse();
        assertThat(equality.equal("a", new Req("a"))).isFalse();
    }

    // ------------------------------------------------------------------------------------------------ double run (layer 3)

    /**
     * Hides a counter outside the state: each decide asks for a different request.
     */
    static Scripted counting(java.util.concurrent.atomic.AtomicInteger counter) {
        return new Scripted((s, f) -> List.of(schedule("a", new Req("call-" + counter.incrementAndGet()))));
    }

    @Test
    void the_double_run_fails_a_transition_whose_decide_is_not_deterministic_and_appends_nothing() {
        var verifying = TransitionLoop.inMemory();
        var definition = counting(new java.util.concurrent.atomic.AtomicInteger());

        assertThatThrownBy(() -> verifying.start(definition, ID, "in", T0))
                .isInstanceOf(NonDeterministicWorkflowException.class)
                .hasMessageContaining("Scripted")
                .hasMessageContaining(ID.toString())
                .hasMessageContaining("fact (the start)")
                .hasMessageContaining("at effect 1: ScheduleActivity of step 'a' in both, with another type or value")
                .hasMessageNotContaining("call-");
        assertThat(verifying.store().load(definition.type().name(), ID)).isEmpty();
    }

    @Test
    void the_double_runs_message_names_the_signal_type_and_the_first_differing_effect_and_only_the_debug_log_holds_the_values() {
        var verifying = TransitionLoop.inMemory();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var definition = new Scripted((s, f) -> f instanceof Started
                                                ? List.of()
                                                : List.of(startTimer("t", Duration.ofHours(1)),
                                                          schedule(calls.getAndIncrement() == 0 ? "a" : "b", new Req("secret-request"))));
        verifying.start(definition, ID, "in", T0);
        var logged = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(TransitionLoop.class);
        var level = logger.getLevel();
        logged.start();
        logger.addAppender(logged);
        logger.setLevel(Level.DEBUG);
        try {
            assertThatThrownBy(() -> verifying.transition(definition, ID, new SignalReceived(new Req("secret-signal")), T0))
                    .isInstanceOf(NonDeterministicWorkflowException.class)
                    .hasMessageContaining("fact (signal Req)")
                    .hasMessageContaining("at effect 2: ScheduleActivity of step 'a' in the first, ScheduleActivity of step 'b' in the second")
                    .hasMessageContaining("First run: [StartTimer of timer 't', ScheduleActivity of step 'a']")
                    .hasMessageContaining("second run: [StartTimer of timer 't', ScheduleActivity of step 'b']")
                    .hasMessageNotContaining("secret");
        } finally {
            logger.setLevel(level);
            logger.detachAppender(logged);
        }
        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.DEBUG).extracting(ILoggingEvent::getFormattedMessage)
                               .anyMatch(m -> m.contains("secret-signal") && m.contains("secret-request"));
    }

    @Test
    void the_double_runs_message_names_an_effect_only_one_run_returned() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var definition = new Scripted((s, f) -> calls.getAndIncrement() % 2 == 0
                                                ? List.of(startTimer("t", Duration.ofHours(1)))
                                                : List.of(startTimer("t", Duration.ofHours(1)), schedule("a", new Req("secret"))));

        assertThatThrownBy(() -> TransitionLoop.inMemory().start(definition, ID, "in", T0))
                .isInstanceOf(NonDeterministicWorkflowException.class)
                .hasMessageContaining("at effect 2: none in the first, ScheduleActivity of step 'a' in the second")
                .hasMessageNotContaining("secret");
    }

    @Test
    void without_the_double_run_the_same_definition_passes_until_a_replay_diverges() {
        var definition = counting(new java.util.concurrent.atomic.AtomicInteger());
        loop.start(definition, ID, "in", T0);
        var next = loop.transition(definition, ID, new SignalReceived("x"), T0.plusSeconds(1));

        assertThat(next.view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
    }

    @Test
    void the_double_run_passes_a_deterministic_decide() {
        var verifying = TransitionLoop.inMemory();
        var definition = new Scripted((s, f) -> List.of(schedule("a", new Req("x")), startTimer("t", Duration.ofHours(1))));

        var result = verifying.start(definition, ID, "in", T0);

        assertThat(result.recorded()).hasSize(2);
    }

    @Test
    void the_production_opt_in_verifies_only_the_named_types() {
        var setting = DeterminismVerification.forTypes(WorkflowName.of("Other"));
        assertThat(setting.appliesTo(WorkflowName.of("Scripted"))).isFalse();
        assertThat(setting.and(WorkflowName.of("Scripted")).appliesTo(WorkflowName.of("Scripted"))).isTrue();
        assertThat(DeterminismVerification.off().appliesTo(WorkflowName.of("Scripted"))).isFalse();
        assertThat(DeterminismVerification.always().appliesTo(WorkflowName.of("Scripted"))).isTrue();

        var optedIn = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(),
                                         DeterminismVerification.forTypes(WorkflowName.of("Scripted")));
        assertThatThrownBy(() -> optedIn.start(counting(new java.util.concurrent.atomic.AtomicInteger()), ID, "in", T0))
                .isInstanceOf(NonDeterministicWorkflowException.class);

        var notOptedIn = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(), setting);
        assertThat(notOptedIn.start(counting(new java.util.concurrent.atomic.AtomicInteger()), ID, "in", T0).recorded()).hasSize(1);
    }
}
