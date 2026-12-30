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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.upgrade.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Phase 7 (A): upgrading an instance across a step id map, the replay refusal, the refusal while an attempt runs,
 * reading the history through the map, and resuming or upgrading a diverged instance.
 */
class WorkflowUpgradeTest {
    static final Instant    T0 = Instant.parse("2026-12-14T09:00:00Z");
    static final WorkflowId ID = WorkflowId.of("o-1");

    /**
     * Started: schedules the reserve step (request "reserve:" + input) and starts timer "deadline" (unless timerless).
     * The reserve result schedules "ship"; the ship result completes; the timer firing fails.
     */
    static class Flow implements WorkflowDefinition<String, String> {
        final int     version;
        final String  reserveStep;
        final String  reservePrefix;
        final boolean timer;
        final String  afterReserve;

        Flow(int version, String reserveStep, String reservePrefix, boolean timer, String afterReserve) {
            this.version = version;
            this.reserveStep = reserveStep;
            this.reservePrefix = reservePrefix;
            this.timer = timer;
            this.afterReserve = afterReserve;
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of("Order", version);
        }

        @Override
        public String initialState(String input) {
            return input;
        }

        @Override
        public String evolve(String state, Fact fact, Instant at) {
            return state;
        }

        @Override
        public List<Effect> decide(String state, Fact fact, Instant at) {
            return switch (fact) {
                case Fact.Started ignored -> timer ? List.of(schedule(reserveStep, reservePrefix + state), startTimer("deadline", Duration.ofHours(1)))
                                                   : List.of(schedule(reserveStep, reservePrefix + state));
                case Fact.ActivityCompleted c when c.step().toString().equals(reserveStep) -> List.of(schedule(afterReserve, "ship:" + state));
                case Fact.ActivityCompleted c when c.step().toString().equals("ship") -> List.of(complete("done"));
                case Fact.TimerFired ignored -> List.of(Effects.fail("timeout"));
                default -> List.of();
            };
        }
    }

    // each version is its own (anonymous) class: the registry refuses one class registered for two versions (G87)
    static final Flow V1          = new Flow(1, "reserve-stock", "reserve:", true, "ship") {};
    static final Flow V2          = new Flow(2, "reserve", "reserve:", true, "ship") {};
    static final Flow V2_OTHER    = new Flow(2, "reserve", "other:", true, "ship") {};
    static final Flow V3_NO_TIMER = new Flow(3, "reserve-stock", "reserve:", false, "ship") {};
    static final Flow V2_NO_TIMER = new Flow(2, "reserve", "reserve:", false, "ship") {};
    /** Version 1 with a bug: the reserve result asks for the reserve step again, with another request */
    static final Flow V1_BUGGY    = new Flow(1, "reserve-stock", "reserve:", true, "reserve-stock") {};

    static WorkflowUpgrade upgrade(Flow from, Flow to, StepIdMap map) {
        return new WorkflowUpgrade() {
            public WorkflowType from() {
                return from.type();
            }

            public WorkflowType to() {
                return to.type();
            }

            public StepIdMap stepIds() {
                return map;
            }
        };
    }

    static final StepIdMap RENAME = StepIdMap.builder().rename("reserve-stock", "reserve").build();

    final TransitionLoop loop = TransitionLoop.inMemory();

    List<HistoryEvent> history() {
        return loop.store().load(WorkflowName.of("Order"), ID);
    }

    void started() {
        loop.start(V1, ID, "o-1", T0);
    }

    @Test
    void an_upgrade_renames_a_step_keeps_the_pending_timer_and_never_rewrites_the_history() {
        started();
        var result = loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0.plusSeconds(10), history());

        assertThat(result.appended()).hasSize(2);
        assertThat(result.appended().getFirst()).isInstanceOf(WorkflowUpgraded.class);
        assertThat(result.appended().get(1)).isEqualTo(new UpgradeAnnounced(V1.type(), V2.type(), T0.plusSeconds(10)));
        var view = HistoryView.of(history());
        assertThat(view.type()).contains(V2.type());
        assertThat(view.isOpen(StepId.of("reserve"))).isTrue();
        assertThat(view.scheduled(StepId.of("reserve-stock"))).isEmpty();
        assertThat(view.pendingTimers()).containsKey(TimerId.of("deadline"));
        assertThat(view.size()).isEqualTo(history().size());
        // the stored record keeps the old id
        assertThat(history()).filteredOn(ActivityScheduled.class::isInstance).map(e -> ((ActivityScheduled) e).step()).containsExactly(StepId.of("reserve-stock"));

        var next = loop.transition(V2, ID, new Fact.ActivityCompleted(StepId.of("reserve"), "r-1"), T0.plusSeconds(20));
        assertThat(next.ignored()).isFalse();
        assertThat(next.view().isOpen(StepId.of("ship"))).isTrue();
    }

    @Test
    void the_old_version_cannot_transition_an_upgraded_instance() {
        started();
        loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0, history());
        assertThatThrownBy(() -> loop.transition(V1, ID, new Fact.SignalReceived("x"), T0)).isInstanceOf(IllegalArgumentException.class)
                                                                                         .hasMessageContaining("runs version 2");
    }

    @Test
    void an_upgrade_whose_replay_diverges_is_refused_and_appends_nothing() {
        started();
        var before = history();
        assertThatThrownBy(() -> loop.upgrade(V2_OTHER, upgrade(V1, V2_OTHER, RENAME), ID, T0, before))
                .isInstanceOfSatisfying(WorkflowUpgradeRefusedException.class, e -> assertThat(e.retryLater()).isFalse())
                .hasMessageContaining("does not replay through version 2");
        assertThat(history()).isEqualTo(before);
        assertThat(HistoryView.of(history()).type()).contains(V1.type());
    }

    @Test
    void an_upgrade_without_the_map_it_needs_is_refused() {
        started();
        // version 2 calls the step "reserve"; without the rename the history has no such step
        assertThatThrownBy(() -> loop.upgrade(V2, upgrade(V1, V2, StepIdMap.identity()), ID, T0, history()))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageContaining("asks for step 'reserve'");
    }

    @Test
    void an_upgrade_is_refused_while_an_activity_attempt_is_running() {
        started();
        loop.store().append(WorkflowName.of("Order"), ID, history().size(),
                            List.of(new ActivityStarted(StepId.of("reserve-stock"), 1, "node-1", T0.plusSeconds(60), T0)));
        var before = history();
        assertThatThrownBy(() -> loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0, before))
                .isInstanceOfSatisfying(WorkflowUpgradeRefusedException.class, e -> assertThat(e.retryLater()).isTrue())
                .hasMessageContaining("is running");
        assertThat(history()).isEqualTo(before);

        // the attempt fails and waits for its retry: a safe point
        loop.store().append(WorkflowName.of("Order"), ID, history().size(),
                            List.of(new ActivityAttemptFailed(StepId.of("reserve-stock"), 1, Failure.timeout("x"), T0.plusSeconds(5), T0)));
        loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0, history());
        var view = HistoryView.of(history());
        assertThat(view.currentAttempt(StepId.of("reserve"))).isEqualTo(2);
        assertThat(view.runningAttempts()).isEmpty();
    }

    @Test
    void a_dropped_step_s_timer_is_cancelled() {
        started();
        var result = loop.upgrade(V3_NO_TIMER, upgrade(V1, V3_NO_TIMER, StepIdMap.builder().drop("deadline").build()), ID, T0, history());
        assertThat(result.appended()).hasSize(3);
        assertThat(result.appended().getFirst()).isEqualTo(new TimerCancelled(TimerId.of("deadline"), T0));
        assertThat(result.view().pendingTimers()).isEmpty();
        assertThat(HistoryView.of(history()).pendingTimers()).isEmpty();
    }

    @Test
    void a_stopped_instance_or_one_on_another_version_is_not_upgraded() {
        started();
        assertThatThrownBy(() -> loop.upgrade(V3_NO_TIMER, upgrade(V2, V3_NO_TIMER, StepIdMap.identity()), ID, T0, history()))
                .isInstanceOf(WorkflowUpgradeRefusedException.class).hasMessageContaining("runs version 1");
        loop.terminate(WorkflowName.of("Order"), ID, "stop", T0, history());
        assertThatThrownBy(() -> loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0, history()))
                .isInstanceOf(WorkflowUpgradeRefusedException.class).hasMessageContaining("TERMINATED");
    }

    @Test
    void a_rename_onto_a_step_the_history_already_has_is_refused() {
        started();
        loop.transition(V1, ID, new Fact.ActivityCompleted(StepId.of("reserve-stock"), "r-1"), T0);
        assertThatThrownBy(() -> loop.upgrade(V2, upgrade(V1, V2, StepIdMap.builder().rename("reserve-stock", "ship").build()), ID, T0, history()))
                .isInstanceOf(WorkflowUpgradeRefusedException.class).hasMessageContaining("merge two steps");
    }

    /**
     * A swap rename (a->b, b->a) of two steps the history both has is a one-to-one map, not a merge, so the replay's
     * merge refusal (G73) lets it through. The lease rows are therefore re-keyed in two passes
     * ({@code ActivityLeases.carryOver}), or the first rename would land on the other row's primary key; that half is
     * {@code WorkflowUpgradeIT.a_swap_rename_carries_both_lease_rows_over}.
     */
    @Test
    void a_swap_rename_is_not_a_merge_and_the_replay_accepts_it() {
        started();
        loop.transition(V1, ID, new Fact.ActivityCompleted(StepId.of("reserve-stock"), "r-1"), T0);
        var swapped = new Flow(2, "ship", "reserve:", true, "reserve-stock");
        var swap = StepIdMap.builder().rename("reserve-stock", "ship").rename("ship", "reserve-stock").build();

        loop.upgrade(swapped, upgrade(V1, swapped, swap), ID, T0, history());

        // the history reads through the swap: the reserve step is now "ship", the old "ship" is now "reserve-stock"
        assertThat(UpgradedHistory.originalStep(history(), StepId.of("ship")).toString()).isEqualTo("reserve-stock");
        assertThat(UpgradedHistory.originalStep(history(), StepId.of("reserve-stock")).toString()).isEqualTo("ship");
    }

    void diverged() {
        started();
        var result = loop.transition(V1_BUGGY, ID, new Fact.ActivityCompleted(StepId.of("reserve-stock"), "r-1"), T0.plusSeconds(5));
        assertThat(result.view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
    }

    @Test
    void resuming_a_diverged_instance_after_a_fix_runs_decide_again() {
        diverged();
        var result = loop.resumeDiverged(V1, ID, "fixed", T0.plusSeconds(60), history());
        assertThat(result.appended().getFirst()).isInstanceOf(WorkflowResumed.class);
        assertThat(result.appended()).filteredOn(ActivityScheduled.class::isInstance).singleElement()
                                     .satisfies(e -> assertThat((Object) ((ActivityScheduled) e).step()).isEqualTo(StepId.of("ship")));
        var view = HistoryView.of(history());
        assertThat(view.status()).isEqualTo(WorkflowInstanceStatus.RUNNING);
        assertThat(view.isOpen(StepId.of("ship"))).isTrue();
        // and it runs on
        assertThat(loop.transition(V1, ID, new Fact.ActivityCompleted(StepId.of("ship"), "s"), T0.plusSeconds(70)).view().status())
                .isEqualTo(WorkflowInstanceStatus.COMPLETED);
    }

    @Test
    void resuming_without_a_fix_is_refused_and_appends_nothing() {
        diverged();
        var before = history();
        assertThatThrownBy(() -> loop.resumeDiverged(V1_BUGGY, ID, "again", T0, before)).isInstanceOf(WorkflowUpgradeRefusedException.class)
                                                                                         .hasMessageContaining("still diverges");
        assertThat(history()).isEqualTo(before);
    }

    @Test
    void upgrading_a_diverged_instance_to_a_matching_version_un_diverges_it() {
        diverged();
        var result = loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0.plusSeconds(60), history());
        assertThat(result.appended()).hasSize(3);
        assertThat(result.appended().get(2)).isInstanceOf(UpgradeAnnounced.class);
        assertThat(result.appended().get(1)).isInstanceOfSatisfying(ActivityScheduled.class, s -> assertThat((Object) s.step()).isEqualTo(StepId.of("ship")));
        var view = HistoryView.of(history());
        assertThat(view.status()).isEqualTo(WorkflowInstanceStatus.RUNNING);
        assertThat(view.type()).contains(V2.type());
        assertThat(view.stopReason()).isEmpty();
    }

    @Test
    void queued_ids_are_mapped_only_through_the_upgrades_recorded_after_they_were_queued() {
        started();
        var queuedAt = history().size();
        loop.upgrade(V2_NO_TIMER, upgrade(V1, V2_NO_TIMER, StepIdMap.builder().rename("reserve-stock", "reserve").drop("deadline").build()), ID, T0, history());
        var history = history();
        assertThat(UpgradedHistory.mapStep(history, queuedAt, StepId.of("reserve-stock"))).contains(StepId.of("reserve"));
        assertThat(UpgradedHistory.mapStep(history, 0, StepId.of("reserve-stock"))).contains(StepId.of("reserve"));
        assertThat(UpgradedHistory.mapTimer(history, queuedAt, TimerId.of("deadline"))).isEmpty();
        // a message queued after the upgrade already carries the new id
        assertThat(UpgradedHistory.mapStep(history, history.size(), StepId.of("reserve-stock"))).contains(StepId.of("reserve-stock"));
        assertThat(UpgradedHistory.mapStep(history, queuedAt, StepId.of("ship"))).contains(StepId.of("ship"));
    }

    @Test
    void a_history_without_upgrades_is_read_as_it_is() {
        started();
        var history = history();
        assertThat(UpgradedHistory.map(history)).isSameAs(history);
    }

    @Test
    void the_history_reads_through_every_upgrade_in_turn() {
        var events = List.<HistoryEvent>of(new WorkflowStarted(V1.type(), "o-1", T0),
                                           new ActivityScheduled(StepId.of("a"), "act", "r", ActivityOptions.defaults(), T0),
                                           new WorkflowUpgraded(V1.type(), V2.type(), StepIdMap.builder().rename("a", "b").build(), T0),
                                           new ActivityScheduled(StepId.of("x"), "act", "r", ActivityOptions.defaults(), T0),
                                           new WorkflowUpgraded(V2.type(), V3_NO_TIMER.type(), StepIdMap.builder().rename("b", "c").drop("x").build(), T0));
        var mapped = UpgradedHistory.map(events);
        assertThat(mapped).filteredOn(ActivityScheduled.class::isInstance).map(e -> ((ActivityScheduled) e).step()).containsExactly(StepId.of("c"));
        assertThat(HistoryView.of(events).type()).contains(V3_NO_TIMER.type());
        assertThat(HistoryView.of(events).size()).isEqualTo(5);
    }

    @Test
    void a_step_id_map_refuses_contradictions() {
        assertThatThrownBy(() -> StepIdMap.builder().rename("a", "b").drop("a").build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StepIdMap.builder().rename("a", "c").rename("b", "c").build()).isInstanceOf(IllegalArgumentException.class);
        var map = StepIdMap.builder().rename("a", "b").drop("d").build();
        assertThat(map.map(StepId.of("a"))).contains(StepId.of("b"));
        assertThat(map.map(StepId.of("z"))).contains(StepId.of("z"));
        assertThat(map.map(StepId.of("d"))).isEmpty();
        assertThat(map.map(TimerId.of("d"))).isEmpty();
        assertThat(StepIdMap.identity().isIdentity()).isTrue();
    }

    @Test
    void the_registry_checks_an_upgrade() {
        var registry = new WorkflowRegistry().register(V1).register(V2);
        registry.registerUpgrade(upgrade(V1, V2, RENAME));
        assertThat(registry.upgrade(V1.type(), 2)).isPresent();
        assertThat(registry.upgrades()).hasSize(1);
        assertThatThrownBy(() -> registry.registerUpgrade(upgrade(V1, V2, RENAME))).isInstanceOf(WorkflowRegistrationException.class).hasMessageContaining("already");
        assertThatThrownBy(() -> registry.registerUpgrade(upgrade(V2, V1, RENAME))).isInstanceOf(WorkflowRegistrationException.class).hasMessageContaining("newer");
        assertThatThrownBy(() -> registry.registerUpgrade(upgrade(V1, V3_NO_TIMER, RENAME))).isInstanceOf(WorkflowRegistrationException.class)
                                                                                         .hasMessageContaining("not registered");
    }

    @Test
    void a_renamed_step_keeps_its_original_id_for_the_idempotency_key_and_the_causation_lookup() {
        started();
        var scheduledAt = 1;   // WorkflowStarted, then the reserve step's ActivityScheduled
        assertThat(history().get(scheduledAt)).isInstanceOf(ActivityScheduled.class);
        // before any upgrade the current id is the original id
        assertThat((Object) UpgradedHistory.originalStep(history(), StepId.of("reserve-stock"))).isEqualTo(StepId.of("reserve-stock"));
        assertThat(UpgradedHistory.scheduledIndex(history(), StepId.of("reserve-stock"))).hasValue(scheduledAt);

        loop.upgrade(V2, upgrade(V1, V2, RENAME), ID, T0.plusSeconds(10), history());
        assertThat((Object) UpgradedHistory.originalStep(history(), StepId.of("reserve"))).isEqualTo(StepId.of("reserve-stock"));
        assertThat(UpgradedHistory.scheduledIndex(history(), StepId.of("reserve"))).hasValue(scheduledAt);
        // the old id no longer names a step of the instance
        assertThat(UpgradedHistory.scheduledIndex(history(), StepId.of("reserve-stock"))).isEmpty();
        // a step never scheduled keeps its own id
        assertThat((Object) UpgradedHistory.originalStep(history(), StepId.of("ship"))).isEqualTo(StepId.of("ship"));

        // a second rename maps back through both upgrades
        var events = new ArrayList<>(history());
        events.add(new WorkflowUpgraded(V2.type(), V3_NO_TIMER.type(), StepIdMap.builder().rename("reserve", "reserve-v3").build(), T0.plusSeconds(20)));
        assertThat((Object) UpgradedHistory.originalStep(events, StepId.of("reserve-v3"))).isEqualTo(StepId.of("reserve-stock"));
        assertThat(UpgradedHistory.scheduledIndex(events, StepId.of("reserve-v3"))).hasValue(scheduledAt);
    }
}
