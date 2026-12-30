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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.dsl.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import dk.trustworks.essentials.components.workflows.upgrade.StepIdMap;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Phase 8: history snapshots and {@code maxHistoryEvents}, at unit level.
 */
class HistorySnapshotsTest {
    static final Instant    START = Instant.parse("2026-12-11T08:00:00Z");
    static final WorkflowId ID    = WorkflowId.of("long-1");

    public record Work(int i) {
    }

    public record Go(String by) {
    }

    /** {@code n} sequential steps, with a sleep and a signal wait half way */
    static final class LongFlow extends StepWorkflow<Integer, Integer> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("LongFlow", 1);
        }

        @Override
        protected Integer run(Integer n, StepContext ctx) {
            int sum = 0;
            for (int i = 0; i < n; i++) {
                if (i == n / 2) {
                    ctx.sleep("nap", Duration.ofMinutes(5));
                    var go = ctx.awaitSignal("go", Go.class, Duration.ofHours(1));
                    sum += go.isPresent() ? 1000 : 0;
                }
                sum += ctx.step("s" + i, new Work(i), Integer.class);
            }
            return sum;
        }
    }

    ShadowRun longRun(int steps) {
        return ShadowRun.of(new LongFlow()).startingAt(START).input(steps)
                        .stub(Work.class, w -> w.i() * 2)
                        .signal(Duration.ofMinutes(20), new Go("ops"));
    }

    @Test
    void a_long_dsl_flow_from_snapshots_gives_the_same_result_and_trace_as_from_the_full_history() {
        var full = longRun(64).run();
        assertThat(full.outcome()).isEqualTo(new ShadowOutcome.Completed(1000 + 63 * 64));
        for (int every = 1; every <= 70; every += (every < 10 ? 1 : 7)) {
            var snapshotted = longRun(64).snapshotEvery(every).run();
            assertThat(snapshotted.outcome()).as("snapshot every %d", every).isEqualTo(full.outcome());
            assertThat(snapshotted.trace()).as("snapshot every %d", every).isEqualTo(full.trace());
        }
    }

    /** Runs {@code steps} steps of LongFlow through a loop and returns the loop; the instance then waits for step {@code s<steps-1>} */
    static TransitionLoop runTo(int completed, int steps) {
        var loop = TransitionLoop.inMemory();
        var flow = new LongFlow();
        var at = START;
        loop.start(flow, ID, steps, at);
        for (int i = 0; i < completed; i++) {
            if (i == steps / 2) {
                loop.transition(flow, ID, new Fact.TimerFired(TimerId.of("nap")), at = at.plusSeconds(300));
                loop.transition(flow, ID, new Fact.SignalReceived(new Go("ops")), at = at.plusSeconds(1));
            }
            loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s" + i), i * 2), at = at.plusSeconds(1));
        }
        return loop;
    }

    static HistorySnapshot snapshotOf(TransitionLoop loop) {
        var flow = new LongFlow();
        var history = loop.store().load(flow.type().name(), ID);
        var encoded = WorkflowSnapshots.encode(flow, HistoryView.of(history), loop.state(flow, ID).orElseThrow(), HistorySnapshot.upgradesIn(history, 0))
                                       .orElseThrow();
        return WorkflowSnapshots.decode(encoded).orElseThrow();
    }

    @Test
    void the_snapshot_restores_the_view_and_the_journal_exactly() {
        var loop = runTo(40, 64);
        var history = loop.store().load(WorkflowName.of("LongFlow"), ID);
        var snapshot = snapshotOf(loop);

        assertThat(snapshot.size()).isEqualTo(history.size());
        assertThat(HistoryView.restore(snapshot.view()).memento()).isEqualTo(HistoryView.of(history).memento());
        var journal = (StepJournal) snapshot.state().get();
        assertThat(journal.memento()).isEqualTo(((StepJournal) loop.state(new LongFlow(), ID).orElseThrow()).memento());
        assertThat(snapshot.state().get()).as("a new copy per call").isNotSameAs(journal);
    }

    /** A state that counts how often it is created, and so how often its JSON is parsed */
    public record CountedState(int value) {
        static final AtomicInteger CREATED = new AtomicInteger();

        public CountedState {
            CREATED.incrementAndGet();
        }
    }

    @Test
    void the_first_read_of_a_snapshots_state_does_not_parse_it_again() {
        var view = HistoryView.of(runTo(1, 8).store().load(WorkflowName.of("LongFlow"), ID));
        var encoded = WorkflowSnapshots.encode(new LongFlow(), view, new CountedState(7), List.of()).orElseThrow();
        var before = CountedState.CREATED.get();

        var snapshot = WorkflowSnapshots.decode(encoded).orElseThrow();
        var first = snapshot.state().get();
        assertThat(CountedState.CREATED.get() - before).as("parsed by decode only").isEqualTo(1);

        var second = snapshot.state().get();
        assertThat(CountedState.CREATED.get() - before).as("a later read parses a new copy").isEqualTo(2);
        assertThat(second).isEqualTo(first).isNotSameAs(first);
    }

    @Test
    void changing_the_state_one_read_returned_does_not_change_the_state_of_the_next() {
        var snapshot = snapshotOf(runTo(3, 8));
        var first = (StepJournal) snapshot.state().get();
        var untouched = first.memento();

        new LongFlow().evolve(first, new Fact.ActivityCompleted(StepId.of("s3"), 6), START.plusSeconds(60));

        assertThat(first.memento()).as("evolve changes the journal in place").isNotEqualTo(untouched);
        var second = (StepJournal) snapshot.state().get();
        assertThat(second.memento()).isEqualTo(untouched);
        assertThat(snapshot.state().get()).isNotSameAs(second);
    }

    @Test
    void a_transition_from_snapshot_and_tail_appends_what_one_from_the_full_history_appends_without_loading_the_prefix() {
        var flow = new LongFlow();
        for (int at : new int[]{1, 10, 31, 33, 50, 62}) {
            var base = runTo(at, 64);
            var snapshot = snapshotOf(base);
            var tailLoop = runTo(at, 64);
            for (int i = at; i < at + 2 && i < 64; i++) {
                if (i == 32) {
                    continue;
                }
                var fact = new Fact.ActivityCompleted(StepId.of("s" + i), i * 2);
                var when = START.plusSeconds(10_000 + i);
                var fullHistory = tailLoop.store().load(flow.type().name(), ID);
                var snapshotted = new SnapshottedHistory(snapshot, fullHistory.subList(snapshot.size(), fullHistory.size()), () -> fullHistory);
                var fromFull = base.transition(flow, ID, fact, when, base.store().load(flow.type().name(), ID));
                var fromSnapshot = tailLoop.transition(flow, ID, fact, when, snapshotted);
                assertThat(fromSnapshot.appended()).as("step %d", i).isEqualTo(fromFull.appended());
                assertThat(fromSnapshot.recorded()).isEqualTo(fromFull.recorded());
                assertThat(fromSnapshot.view().memento()).isEqualTo(fromFull.view().memento());
                assertThat(snapshotted.isMaterialized()).as("the prefix was not loaded").isFalse();
            }
        }
    }

    @Test
    void a_snapshot_keeps_the_signal_ids_the_covered_history_received() {
        var history = List.<HistoryEvent>of(new HistoryEvent.WorkflowStarted(WorkflowType.of("LongFlow", 1), 8, START, null, List.of("e-1")),
                                            new HistoryEvent.SignalReceived(new Go("ops"), START, "e-2"));
        var encoded = WorkflowSnapshots.encode(new LongFlow(), HistoryView.of(history), runTo(1, 8).state(new LongFlow(), ID).orElseThrow(), List.of())
                                       .orElseThrow();

        var restored = HistoryView.restore(WorkflowSnapshots.decode(encoded).orElseThrow().view());

        assertThat(restored.signalIds()).containsExactly("e-2");
        assertThat(restored.hasReceivedSignal("e-1")).isTrue();
        assertThat(restored.hasReceivedSignal("e-3")).isFalse();
    }

    @Test
    void a_snapshot_keeps_which_attempts_have_an_ignored_answer_from_outside() {
        var step = StepId.of("pay");
        var history = List.<HistoryEvent>of(new HistoryEvent.WorkflowStarted(WorkflowType.of("LongFlow", 1), 8, START),
                                            new HistoryEvent.FactIgnored(new Fact.ActivityCompleted(step, "late"), "closed", START, 1),
                                            new HistoryEvent.FactIgnored(new Fact.ActivityFailed(step, new Failure("x.Y", "late", false)), "closed", START, 2),
                                            new HistoryEvent.FactIgnored(new Fact.ActivityCompleted(step, "the engine's own"), "closed", START));
        var encoded = WorkflowSnapshots.encode(new LongFlow(), HistoryView.of(history), runTo(1, 8).state(new LongFlow(), ID).orElseThrow(), List.of())
                                       .orElseThrow();

        var restored = HistoryView.restore(WorkflowSnapshots.decode(encoded).orElseThrow().view());

        assertThat(restored.memento().ignoredAnswers()).containsExactly(new HistoryView.IgnoredAnswer(step, 1), new HistoryView.IgnoredAnswer(step, 2));
        assertThat(restored.hasIgnoredAnswer(step, 2)).isTrue();
        assertThat(restored.hasIgnoredAnswer(step, 3)).isFalse();
    }

    @Test
    void a_snapshot_knows_where_open_steps_and_pending_timers_were_recorded_also_after_an_upgrade_renamed_them() {
        var options = ActivityOptions.defaults();
        var v1 = WorkflowType.of("LongFlow", 1);
        var v2 = WorkflowType.of("LongFlow", 2);
        var renames = StepIdMap.builder().drop("gone").rename("open", "open-2").rename("nap", "nap-2").build();
        var covered = List.<HistoryEvent>of(new HistoryEvent.WorkflowStarted(v1, 8, START),
                                            new HistoryEvent.ActivityScheduled(StepId.of("gone"), "A", 0, options, START),
                                            new HistoryEvent.ActivityScheduled(StepId.of("closed"), "A", 1, options, START),
                                            new HistoryEvent.ActivityScheduled(StepId.of("open"), "A", 2, options, START),
                                            new HistoryEvent.TimerStarted(TimerId.of("nap"), START.plusSeconds(60), START),
                                            new HistoryEvent.TimerStarted(TimerId.of("fired"), START.plusSeconds(1), START),
                                            new HistoryEvent.ActivityCompleted(StepId.of("closed"), 1, START),
                                            new WorkflowUpgraded(v1, v2, renames, START));
        var tail = List.<HistoryEvent>of(new HistoryEvent.TimerFired(TimerId.of("fired"), START.plusSeconds(1)),
                                         new HistoryEvent.ActivityScheduled(StepId.of("late"), "A", 3, options, START.plusSeconds(1)));
        var encoded = WorkflowSnapshots.encode(new LongFlow(), HistoryView.of(covered), runTo(1, 8).state(new LongFlow(), ID).orElseThrow(),
                                               HistorySnapshot.upgradesIn(covered, 0)).orElseThrow();
        var full = new ArrayList<>(covered);
        full.addAll(tail);
        var snapshotted = new SnapshottedHistory(WorkflowSnapshots.decode(encoded).orElseThrow(), tail, () -> full);

        for (var view : List.of(HistoryView.of(full), HistoryView.of(snapshotted))) {
            assertThat(view.openStepOrder(StepId.of("open-2"))).hasValue(3);
            assertThat(view.openStepOrder(StepId.of("open-2"))).isEqualTo(UpgradedHistory.scheduledIndex(full, StepId.of("open-2")));
            assertThat(view.openStepOrder(StepId.of("late"))).hasValue(9);
            assertThat(view.pendingTimerOrder(TimerId.of("nap-2"))).hasValue(4);
            assertThat(view.openStepOrder(StepId.of("closed"))).as("closed").isEmpty();
            assertThat(view.openStepOrder(StepId.of("gone"))).as("dropped by the upgrade").isEmpty();
            assertThat(view.openStepOrder(StepId.of("open"))).as("the old id").isEmpty();
            assertThat(view.pendingTimerOrder(TimerId.of("fired"))).as("fired").isEmpty();
        }
        assertThat(snapshotted.isMaterialized()).as("the prefix was not loaded").isFalse();
    }

    @Test
    void a_step_scheduled_under_the_id_of_a_dropped_or_renamed_step_counts_as_a_second_scheduling_of_that_id() {
        var options = ActivityOptions.defaults();
        var v1 = WorkflowType.of("LongFlow", 1);
        var v2 = WorkflowType.of("LongFlow", 2);
        var dropped = StepId.of("dropped");
        var renamed = StepId.of("renamed");
        var covered = List.<HistoryEvent>of(new HistoryEvent.WorkflowStarted(v1, 8, START),
                                            new HistoryEvent.ActivityScheduled(dropped, "A", 0, options, START),
                                            new HistoryEvent.ActivityScheduled(renamed, "A", 1, options, START),
                                            new WorkflowUpgraded(v1, v2, StepIdMap.builder().drop("dropped").rename("renamed", "renamed-2").build(), START),
                                            new HistoryEvent.ActivityScheduled(StepId.of("new"), "A", 2, options, START));
        var tail = List.<HistoryEvent>of(new HistoryEvent.ActivityScheduled(dropped, "A", 3, options, START.plusSeconds(1)),
                                         new HistoryEvent.ActivityScheduled(renamed, "A", 4, options, START.plusSeconds(1)),
                                         new HistoryEvent.ActivityAttemptFailed(dropped, 1, new Failure("x.Y", "retry", false), START.plusSeconds(3), START.plusSeconds(2)));
        var encoded = WorkflowSnapshots.encode(new LongFlow(), HistoryView.of(covered), runTo(1, 8).state(new LongFlow(), ID).orElseThrow(),
                                               HistorySnapshot.upgradesIn(covered, 0)).orElseThrow();
        var full = new ArrayList<>(covered);
        full.addAll(tail);
        var snapshotted = new SnapshottedHistory(WorkflowSnapshots.decode(encoded).orElseThrow(), tail, () -> full);

        for (var view : List.of(HistoryView.of(full), HistoryView.of(snapshotted))) {
            assertThat(view.openStepScheduling(StepId.of("renamed-2"))).as("the renamed step keeps its own").hasValue(1);
            assertThat(view.openStepScheduling(StepId.of("new"))).hasValue(1);
            assertThat(view.openStepScheduling(dropped)).as("also after a failed attempt").hasValue(2);
            assertThat(view.openStepScheduling(renamed)).hasValue(2);
        }
        assertThat(snapshotted.isMaterialized()).as("the prefix was not loaded").isFalse();
        assertThat(HistoryView.of(snapshotted).memento()).isEqualTo(HistoryView.of(full).memento());

        // a second upgrade renames the second scheduling: it stays the second under the id it was recorded under
        full.add(new WorkflowUpgraded(v2, WorkflowType.of("LongFlow", 3), StepIdMap.builder().rename("dropped", "dropped-3").drop("renamed").build(), START.plusSeconds(4)));
        full.add(new HistoryEvent.ActivityScheduled(renamed, "A", 5, options, START.plusSeconds(5)));
        assertThat(HistoryView.of(full).openStepScheduling(StepId.of("dropped-3"))).hasValue(2);
        assertThat(HistoryView.of(full).openStepScheduling(renamed)).hasValue(3);
    }

    @Test
    void a_snapshot_that_cannot_be_read_is_ignored() {
        var encoded = WorkflowSnapshots.encode(new LongFlow(), HistoryView.of(runTo(3, 8).store().load(WorkflowName.of("LongFlow"), ID)),
                                               runTo(3, 8).state(new LongFlow(), ID).orElseThrow(), List.of()).orElseThrow();
        assertThat(WorkflowSnapshots.decode(WorkflowSnapshots.FORMAT + 1, encoded.size(), encoded.view(), encoded.state())).as("old format").isEmpty();
        assertThat(WorkflowSnapshots.decode(WorkflowSnapshots.FORMAT, encoded.size(), "{not json", encoded.state())).as("corrupt view").isEmpty();
        assertThat(WorkflowSnapshots.decode(WorkflowSnapshots.FORMAT, encoded.size(), encoded.view(), "{\"state\":{\"com.acme.Gone\":{}}}")).as("unknown state class").isEmpty();
        assertThat(WorkflowSnapshots.decode(WorkflowSnapshots.FORMAT, encoded.size() + 1, encoded.view(), encoded.state())).as("size mismatch").isEmpty();
    }

    @Test
    void a_definition_that_does_not_opt_in_is_never_snapshotted() {
        var view = HistoryView.of(runTo(3, 8).store().load(WorkflowName.of("LongFlow"), ID));
        assertThat(WorkflowSnapshots.encode(new TestFlow(), view, new TestFlow.Input("x", 0, 1, false, false, null), List.of())).isEmpty();
    }

    @Test
    void an_upgrade_in_the_tail_or_another_version_makes_the_loop_fold_the_full_history() {
        var loop = runTo(5, 16);
        var snapshot = snapshotOf(loop);
        var full = new ArrayList<>(loop.store().load(WorkflowName.of("LongFlow"), ID));
        var v1 = new LongFlow().type();
        full.add(new WorkflowUpgraded(v1, WorkflowType.of("LongFlow", 2), StepIdMap.identity(), START.plusSeconds(99)));
        var upgraded = new SnapshottedHistory(snapshot, full.subList(snapshot.size(), full.size()), () -> full);
        assertThat(upgraded.usable()).isFalse();
        assertThat(HistoryView.of(upgraded).memento()).isEqualTo(HistoryView.of(full).memento());
        assertThat(upgraded.isMaterialized()).isTrue();

        var unchanged = loop.store().load(WorkflowName.of("LongFlow"), ID);
        var sameTail = new SnapshottedHistory(snapshot, List.of(), () -> unchanged);
        assertThat(sameTail.usable()).isTrue();
        assertThat((Object) UpgradedHistory.originalStep(sameTail, StepId.of("s4"))).isEqualTo(StepId.of("s4"));
        assertThat(sameTail.isMaterialized()).isFalse();
    }

    @Test
    void a_transition_past_max_history_events_fails_and_appends_nothing() {
        var store = new InMemoryHistoryStore();
        var loop = new TransitionLoop(store, ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(), DeterminismVerification.off(),
                                      TransitionLimits.of(1000, Integer.MAX_VALUE, 6, payload -> 0));
        var flow = new LongFlow();
        loop.start(flow, ID, 8, START);
        loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s0"), 0), START.plusSeconds(1));
        var size = store.load(flow.type().name(), ID).size();
        assertThat(size).isEqualTo(4);
        loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s1"), 2), START.plusSeconds(2));
        assertThatThrownBy(() -> loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s2"), 4), START.plusSeconds(3)))
                .isInstanceOf(WorkflowLimitExceededException.class)
                .hasMessageContaining("maxHistoryEvents (6)")
                .hasMessageContaining("continueAsNew");
        assertThat(store.load(flow.type().name(), ID)).hasSize(6);
        assertThat((Object) loop.terminate(flow.type().name(), ID, "too long", START.plusSeconds(4), store.load(flow.type().name(), ID)).status())
                .as("a terminate is always allowed").isEqualTo(WorkflowInstanceStatus.TERMINATED);
    }

    /** {@code n} sequential steps per generation, then a continue as new with one round fewer, until the last round */
    static final class RoundsFlow extends StepWorkflow<Integer, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("RoundsFlow", 1);
        }

        @Override
        protected String run(Integer rounds, StepContext ctx) {
            for (int i = 0; i < 3; i++) {
                ctx.step("s" + i, new Work(i), Integer.class);
            }
            if (rounds > 1) {
                throw ctx.continueAsNew(rounds - 1);
            }
            return "done";
        }
    }

    /**
     * G104: a continue is exempt from {@code maxHistoryEvents} (as terminate is), so a generation at the limit can
     * still continue; the transition is the way out the limit's own message points to.
     */
    @Test
    void a_generation_at_max_history_events_can_still_continue_as_new() {
        var store = new InMemoryHistoryStore();
        var loop = new TransitionLoop(store, ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(), DeterminismVerification.off(),
                                      TransitionLimits.of(1000, Integer.MAX_VALUE, 6, payload -> 0));
        var flow = new RoundsFlow();
        var name = flow.type().name();
        loop.start(flow, ID, 2, START);
        loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s0"), 0), START.plusSeconds(1));
        loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s1"), 2), START.plusSeconds(2));
        assertThat(store.load(name, ID)).as("generation 0 is at the limit").hasSize(6);

        var closed = loop.transition(flow, ID, new Fact.ActivityCompleted(StepId.of("s2"), 4), START.plusSeconds(3));
        assertThat(TransitionLoop.continuedAsNew(closed)).hasValueSatisfying(c -> assertThat(c.nextGeneration()).isEqualTo(1));
        assertThat(store.load(name, ID)).hasSize(8).last().isInstanceOf(WorkflowContinuedAsNew.class);

        var next = loop.continueAsNew(flow, ID, closed, null).lastGeneration();
        assertThat(next.appended()).first().isInstanceOf(WorkflowStarted.class);
        assertThat(store.generation(1).load(name, ID)).hasSize(2);
        assertThat(store.load(name, ID)).as("generation 0 is closed and unchanged").hasSize(8);
    }

    /**
     * Open question 2: a transition at step 60 of a 60-step DSL workflow, from the full history vs. from a snapshot
     * plus a short tail. Each round reads the history from JSON (as the event store hands it back) and runs the
     * transition; numbers are printed, not asserted.
     */
    @Test
    void measure_a_transition_at_step_60_with_and_without_a_snapshot() {
        var flow = new LongFlow();
        var loop = runTo(59, 60);
        var history = loop.store().load(flow.type().name(), ID);
        var mapper = WorkflowJson.mapper();
        var rows = history.stream().map(mapper::writeValueAsString).toList();
        List<Class<? extends HistoryEvent>> classes = history.stream().<Class<? extends HistoryEvent>>map(HistoryEvent::getClass).toList();
        var snapshotTaken = runTo(50, 60);
        var snapshotHistory = snapshotTaken.store().load(flow.type().name(), ID);
        var encoded = WorkflowSnapshots.encode(flow, HistoryView.of(snapshotHistory), snapshotTaken.state(flow, ID).orElseThrow(),
                                               List.of()).orElseThrow();
        var fact = new Fact.ActivityCompleted(StepId.of("s59"), 118);
        long[] fullNanos = new long[2];
        long[] snapNanos = new long[2];
        int rounds = 400;
        for (int round = 0; round < 2 * rounds; round++) {
            var measured = round >= rounds ? 1 : 0;
            var store = new InMemoryHistoryStore();
            store.append(flow.type().name(), ID, 0, history);
            var target = new TransitionLoop(store, ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals());
            long t0 = System.nanoTime();
            var loaded = new ArrayList<HistoryEvent>(rows.size());
            for (int i = 0; i < rows.size(); i++) {
                loaded.add((HistoryEvent) mapper.readValue(rows.get(i), classes.get(i)));
            }
            var fromFull = target.transition(flow, ID, fact, START.plusSeconds(99_999), loaded);
            fullNanos[measured] += System.nanoTime() - t0;

            var store2 = new InMemoryHistoryStore();
            store2.append(flow.type().name(), ID, 0, history);
            var target2 = new TransitionLoop(store2, ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals());
            long t1 = System.nanoTime();
            var snapshot = WorkflowSnapshots.decode(encoded).orElseThrow();
            var tail = new ArrayList<HistoryEvent>();
            for (int i = snapshot.size(); i < rows.size(); i++) {
                tail.add((HistoryEvent) mapper.readValue(rows.get(i), classes.get(i)));
            }
            var fromSnapshot = target2.transition(flow, ID, fact, START.plusSeconds(99_999), new SnapshottedHistory(snapshot, tail, () -> history));
            snapNanos[measured] += System.nanoTime() - t1;
            assertThat(fromSnapshot.appended()).isEqualTo(fromFull.appended());
        }
        System.out.printf("Open question 2, transition at step 60 (%d history entries, snapshot at %d + tail %d): full fold %.1f us, snapshot + tail %.1f us (mean of %d)%n",
                          history.size(), encoded.size(), history.size() - encoded.size(), fullNanos[1] / 1000.0 / rounds, snapNanos[1] / 1000.0 / rounds, rounds);
    }
}
