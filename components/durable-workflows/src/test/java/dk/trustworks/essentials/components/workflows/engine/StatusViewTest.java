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
import dk.trustworks.essentials.components.workflows.upgrade.StepIdMap;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link StatusView} must give the status {@link HistoryView} gives for the same history, and hold no payload and
 * nothing of a closed step.
 */
class StatusViewTest {
    private static final WorkflowType V1   = WorkflowType.of("Flow", 1);
    private static final WorkflowType V2   = WorkflowType.of("Flow", 2);
    private static final WorkflowId   ID   = WorkflowId.of("wf-1");
    private static final Instant      T0   = Instant.parse("2026-12-11T10:00:00Z");
    private static final StepId       PAY  = StepId.of("pay");
    private static final StepId       SHIP = StepId.of("ship");
    private static final StepId       SEND = StepId.of("send");
    private static final TimerId      WAIT = TimerId.of("wait");

    private static Instant at(int second) {
        return T0.plusSeconds(second);
    }

    private static ActivityScheduled scheduled(StepId step, int second) {
        return new ActivityScheduled(step, "activity", "request", ActivityOptions.defaults(), at(second));
    }

    /** Two steps, the first closed after a retry and the second open with a failed attempt, a timer and a signal */
    private static List<HistoryEvent> running() {
        return List.of(new WorkflowStarted(V1, "in", at(0), "key", List.of("earlier-signal")),
                       scheduled(PAY, 1),
                       new ActivityStarted(PAY, 1, "w", at(30), at(2)),
                       new ActivityAttemptFailed(PAY, 1, new Failure("java.io.IOException", "down", false), at(4), at(3)),
                       new ActivityCompleted(PAY, "paid", at(5)),
                       new FactIgnored(new Fact.ActivityCompleted(PAY, "paid again"), "closed", at(6), 1),
                       scheduled(SHIP, 7),
                       new ActivityStarted(SHIP, 1, "w", at(30), at(8)),
                       new ActivityAttemptFailed(SHIP, 1, new Failure("java.io.IOException", "late", false), at(10), at(9)),
                       new TimerStarted(WAIT, at(60), at(9)),
                       new SignalReceived("go", at(10), "signal-1"));
    }

    private static List<HistoryEvent> join(List<HistoryEvent> head, HistoryEvent... tail) {
        var whole = new ArrayList<>(head);
        whole.addAll(List.of(tail));
        return whole;
    }

    /** Every history the equivalence is checked on: each way to stop, a continue, upgrades and a reused step id */
    private static List<List<HistoryEvent>> histories() {
        var renamed = join(running(), new WorkflowUpgraded(V1, V2, StepIdMap.builder().rename("ship", "send").build(), at(11)));
        var dropped = join(running(), new WorkflowUpgraded(V1, V2, StepIdMap.builder().drop("pay").build(), at(11)));
        return List.of(join(running(), new ActivityCompleted(SHIP, "shipped", at(11)), new TimerFired(WAIT, at(60)), new WorkflowCompleted("done", at(61))),
                       join(running(), new ActivityFailed(SHIP, new Failure(null, "no", true), at(11)), new TimerCancelled(WAIT, at(12)), new WorkflowFailed("broke", at(13))),
                       join(running(), new CancelRequested("stop", at(11)), new WorkflowTerminated("enough", at(12))),
                       join(running(), new WorkflowContinuedAsNew("next", 1, at(11))),
                       join(running(), new CancelRequested("stop", at(11)), new WorkflowDiverged("changed", at(12)), new WorkflowResumed("fixed", at(13))),
                       join(renamed, new ActivityCompleted(SEND, "sent", at(12)), scheduled(SHIP, 13), new ActivityCompleted(SHIP, "shipped", at(14))),
                       join(dropped, scheduled(PAY, 12), new ActivityCompleted(SHIP, "shipped", at(13)), new ActivityCompleted(PAY, "paid", at(14))));
    }

    @Test
    void every_prefix_has_the_status_of_the_full_view_however_it_is_split() {
        for (var history : histories()) {
            for (int size = 0; size <= history.size(); size++) {
                var prefix = history.subList(0, size);
                var full = HistoryView.of(prefix);
                for (int split = 0; split <= size; split++) {
                    var view = StatusView.of(prefix.subList(0, split));
                    if (!view.extend(prefix.subList(split, size))) {
                        assertThat(prefix.subList(split, size)).hasAtLeastOneElementOfType(WorkflowUpgraded.class);
                        continue;
                    }
                    assertThat(view.toStatus(ID, 0)).as("%s split at %d", prefix, split).isEqualTo(full.toStatus(ID, 0));
                    assertThat(view.isStopped()).isEqualTo(full.isStopped());
                    assertThat(view.size()).isEqualTo(full.size());
                    assertThat(view.held()).as("%s split at %d", prefix, split).isEqualTo(StatusView.of(prefix).held());
                }
            }
        }
    }

    @Test
    void it_holds_no_payload_and_nothing_of_a_closed_step() {
        var folded = StatusView.of(List.of());
        assertThat(folded.extend(running())).isTrue();
        for (var held : List.of(folded.held(), StatusView.of(running()).held())) {
            assertThat(held.scheduled()).containsExactly(new ActivityScheduled(SHIP, "activity", null, null, at(7)));
            assertThat(held.failedAttempts()).containsExactly(new HistoryView.StepAttempts(SHIP, 1));
            assertThat(held.closedSteps()).isEmpty();
            assertThat(held.started()).isEmpty();
            assertThat(held.signalIds()).isEmpty();
            assertThat(held.previousSignalIds()).isEmpty();
            assertThat(held.ignoredAnswers()).isEmpty();
        }
        assertThat(folded.extend(List.of(new WorkflowCompleted("done", at(11))))).isTrue();
        assertThat(folded.held().result()).isNull();
    }

    @Test
    void a_tail_with_an_upgrade_is_refused_and_leaves_the_view_unchanged() {
        var view = StatusView.of(running());
        var before = view.held();
        assertThat(view.extend(List.of(new SignalReceived("go", at(11)), new WorkflowUpgraded(V1, V2, StepIdMap.identity(), at(12))))).isFalse();
        assertThat(view.held()).isEqualTo(before);
    }
}
