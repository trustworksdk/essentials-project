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
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.WorkflowInstanceStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reported status and the {@link WorkflowStatus} derivation shared by {@code status(...)} and the instances view.
 */
class HistoryViewStatusTest {
    private static final WorkflowType TYPE = WorkflowType.of("Flow", 2);
    private static final WorkflowId   ID   = WorkflowId.of("wf-1");
    private static final Instant      T0   = Instant.parse("2026-12-11T10:00:00Z");
    private static final StepId       PAY  = StepId.of("pay");
    private static final StepId       SHIP = StepId.of("ship");

    private static WorkflowStarted started() {
        return new WorkflowStarted(TYPE, "in", T0);
    }

    private static ActivityScheduled scheduled(StepId step, int second) {
        return new ActivityScheduled(step, "activity", "request", ActivityOptions.defaults(), T0.plusSeconds(second));
    }

    private static WorkflowInstanceStatus reported(HistoryEvent... history) {
        return HistoryView.of(List.of(history)).reportedStatus();
    }

    @Test
    void an_empty_history_has_no_status() {
        assertThat(HistoryView.of(List.of()).toStatus(ID, 0)).isEmpty();
    }

    @Test
    void nothing_open_and_no_timer_waits_for_a_signal() {
        assertThat(reported(started())).isEqualTo(WAITING_SIGNAL);
        assertThat(reported(started(), new SignalReceived("go", T0.plusSeconds(1)))).isEqualTo(WAITING_SIGNAL);
    }

    @Test
    void an_open_step_is_running_even_with_a_pending_timer() {
        assertThat(reported(started(), scheduled(PAY, 1))).isEqualTo(RUNNING);
        assertThat(reported(started(), scheduled(PAY, 1), new TimerStarted(TimerId.of("t"), T0.plusSeconds(60), T0.plusSeconds(1)))).isEqualTo(RUNNING);
    }

    @Test
    void a_pending_timer_with_nothing_open_waits_for_the_timer_until_it_fires_or_is_cancelled() {
        var timer = new TimerStarted(TimerId.of("t"), T0.plusSeconds(60), T0.plusSeconds(1));
        assertThat(reported(started(), timer)).isEqualTo(WAITING_TIMER);
        assertThat(reported(started(), timer, new TimerFired(TimerId.of("t"), T0.plusSeconds(60)))).isEqualTo(WAITING_SIGNAL);
        assertThat(reported(started(), timer, new TimerCancelled(TimerId.of("t"), T0.plusSeconds(2)))).isEqualTo(WAITING_SIGNAL);
    }

    @Test
    void a_closed_step_no_longer_counts_as_running() {
        assertThat(reported(started(), scheduled(PAY, 1), new ActivityCompleted(PAY, "ok", T0.plusSeconds(2)))).isEqualTo(WAITING_SIGNAL);
        assertThat(reported(started(), scheduled(PAY, 1), new ActivityFailed(PAY, new Failure("java.lang.IllegalStateException", "no", false), T0.plusSeconds(2))))
                .isEqualTo(WAITING_SIGNAL);
    }

    @Test
    void cancelling_and_every_stopped_status_are_reported_as_the_history_records_them() {
        assertThat(reported(started(), scheduled(PAY, 1), new CancelRequested("why", T0.plusSeconds(2)))).isEqualTo(CANCELLING);
        assertThat(reported(started(), new CancelRequested("why", T0.plusSeconds(2)))).isEqualTo(CANCELLING);
        assertThat(reported(started(), new WorkflowCompleted("done", T0.plusSeconds(2)))).isEqualTo(COMPLETED);
        assertThat(reported(started(), new WorkflowFailed("broke", T0.plusSeconds(2)))).isEqualTo(FAILED);
        assertThat(reported(started(), scheduled(PAY, 1), new WorkflowTerminated("stop", T0.plusSeconds(2)))).isEqualTo(TERMINATED);
        assertThat(reported(started(), new WorkflowDiverged("differs", T0.plusSeconds(2)))).isEqualTo(DIVERGED);
        assertThat(reported(started(), new WorkflowContinuedAsNew("next", 1, T0.plusSeconds(2)))).isEqualTo(COMPLETED);
    }

    @Test
    void reported_status_agrees_with_the_engine_status_whenever_that_is_not_running() {
        for (var history : List.<List<HistoryEvent>>of(List.of(started(), new CancelRequested("x", T0)),
                                                       List.of(started(), new WorkflowFailed("x", T0)),
                                                       List.of(started(), new WorkflowTerminated("x", T0)))) {
            var view = HistoryView.of(history);
            assertThat(view.reportedStatus()).isEqualTo(view.status());
        }
    }

    @Test
    void the_status_carries_the_first_open_step_its_attempt_the_next_timer_and_the_last_error() {
        var history = List.<HistoryEvent>of(started(),
                                            scheduled(PAY, 1),
                                            scheduled(SHIP, 2),
                                            new TimerStarted(TimerId.of("late"), T0.plusSeconds(500), T0.plusSeconds(2)),
                                            new TimerStarted(TimerId.of("early"), T0.plusSeconds(100), T0.plusSeconds(2)),
                                            new ActivityAttemptFailed(PAY, 1, new Failure("java.io.IOException", "down", false), T0.plusSeconds(10), T0.plusSeconds(3)),
                                            new ActivityAttemptFailed(PAY, 2, Failure.timeout("too slow"), T0.plusSeconds(20), T0.plusSeconds(4)));

        var status = HistoryView.of(history).toStatus(ID, 3).orElseThrow();

        assertThat(status.type()).isEqualTo(TYPE);
        assertThat((Object) status.id()).isEqualTo(ID);
        assertThat(status.generation()).isEqualTo(3);
        assertThat(status.status()).isEqualTo(RUNNING);
        assertThat((Object) status.currentStep()).isEqualTo(PAY);
        assertThat(status.attempt()).isEqualTo(3);
        assertThat(status.lastError()).startsWith("timed out: ").contains("too slow");
        assertThat(status.nextTimer()).isEqualTo(T0.plusSeconds(100));
        assertThat(status.startedAt()).isEqualTo(T0);
        assertThat(status.updatedAt()).isEqualTo(T0.plusSeconds(4));
        assertThat(status.businessKey()).isNull();
    }

    @Test
    void after_the_current_step_closes_the_next_open_step_is_current_and_a_failure_stays_the_last_error() {
        var history = List.<HistoryEvent>of(started(),
                                            scheduled(PAY, 1),
                                            scheduled(SHIP, 2),
                                            new ActivityAttemptFailed(PAY, 1, new Failure("java.io.IOException", "down", false), T0.plusSeconds(10), T0.plusSeconds(3)),
                                            new ActivityCompleted(PAY, "ok", T0.plusSeconds(11)));

        var status = HistoryView.of(history).toStatus(ID, 0).orElseThrow();

        assertThat((Object) status.currentStep()).isEqualTo(SHIP);
        assertThat(status.attempt()).isEqualTo(1);
        assertThat(status.lastError()).isEqualTo("java.io.IOException: down");
        assertThat(status.nextTimer()).isNull();
    }

    @Test
    void a_fail_reason_is_the_last_error_and_a_stopped_instance_has_no_current_step() {
        var status = HistoryView.of(List.of(started(), scheduled(PAY, 1), new WorkflowTerminated("operator", T0.plusSeconds(5))))
                                .toStatus(ID, 0).orElseThrow();
        assertThat(status.status()).isEqualTo(TERMINATED);
        assertThat((Object) status.currentStep()).isEqualTo(PAY);

        var failed = HistoryView.of(List.of(started(), new WorkflowFailed("broke", T0.plusSeconds(5)))).toStatus(ID, 0).orElseThrow();
        assertThat(failed.lastError()).isEqualTo("broke");
        assertThat((Object) failed.currentStep()).isNull();
        assertThat(failed.attempt()).isZero();
    }

    @Test
    void extend_folds_a_tail_as_of_does_on_the_whole_history_and_refuses_an_upgrade_unchanged() {
        var head = List.<HistoryEvent>of(started(), scheduled(PAY, 1));
        var tail = List.<HistoryEvent>of(new ActivityCompleted(PAY, "ok", T0.plusSeconds(2)), scheduled(SHIP, 3));
        var view = HistoryView.of(head);
        assertThat(view.extend(tail)).isTrue();
        var whole = new ArrayList<>(head);
        whole.addAll(tail);
        assertThat(view.memento()).isEqualTo(HistoryView.of(whole).memento());
        assertThat(view.toStatus(ID, 0)).isEqualTo(HistoryView.of(whole).toStatus(ID, 0));

        var before = view.memento();
        var upgrade = new WorkflowUpgraded(TYPE, WorkflowType.of("Flow", 3), dk.trustworks.essentials.components.workflows.upgrade.StepIdMap.identity(), T0.plusSeconds(4));
        assertThat(view.extend(List.of(new SignalReceived("go", T0.plusSeconds(4)), upgrade))).isFalse();
        assertThat(view.memento()).isEqualTo(before);
    }
}
