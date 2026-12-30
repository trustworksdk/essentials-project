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

package dk.trustworks.essentials.components.workflows.api;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.upgrade.StepIdMap;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * The instance detail's steps across an upgrade: the history is stored as written, so a step an upgrade renamed has its
 * scheduling under the old id and its later attempts and result under the new one.
 */
class DefaultDurableWorkflowsApiStepsTest {
    static final Instant      T0 = Instant.parse("2026-12-17T09:00:00Z");
    static final WorkflowType V1 = WorkflowType.of("Order", 1);
    static final WorkflowType V2 = WorkflowType.of("Order", 2);

    static ActivityScheduled scheduled(String step) {
        return new ActivityScheduled(StepId.of(step), "Order.Reserve", "request", ActivityOptions.defaults(), T0);
    }

    @Test
    void a_step_renamed_by_an_upgrade_keeps_its_attempts_and_result_under_its_new_id() {
        List<HistoryEvent> history = List.of(new WorkflowStarted(V1, "input", T0),
                                             scheduled("reserve-stock"),
                                             new ActivityStarted(StepId.of("reserve-stock"), 1, "w-1", T0.plusSeconds(30), T0),
                                             new ActivityAttemptFailed(StepId.of("reserve-stock"), 1, new Failure("java.lang.IllegalStateException", "boom", true),
                                                                       T0.plusSeconds(5), T0.plusSeconds(1)),
                                             new WorkflowUpgraded(V1, V2, StepIdMap.builder().rename("reserve-stock", "reserve").build(), T0.plusSeconds(2)),
                                             new UpgradeAnnounced(V1, V2, T0.plusSeconds(2)),
                                             new ActivityStarted(StepId.of("reserve"), 2, "w-2", T0.plusSeconds(40), T0.plusSeconds(5)),
                                             new HistoryEvent.ActivityCompleted(StepId.of("reserve"), "reserved", T0.plusSeconds(6)));

        var steps = DefaultDurableWorkflowsApi.steps(history);

        assertThat(steps).singleElement().satisfies(step -> {
            assertThat(step.step()).isEqualTo("reserve");
            assertThat(step.scheduledAs()).isEqualTo("reserve-stock");
            assertThat(step.state()).isEqualTo("COMPLETED");
            assertThat(step.attempts()).extracting(ApiStepAttempt::outcome).containsExactly("FAILED", "COMPLETED");
        });
    }

    @Test
    void a_step_an_upgrade_dropped_is_shown_as_dropped_and_a_new_step_may_reuse_its_id() {
        List<HistoryEvent> history = List.of(new WorkflowStarted(V1, "input", T0),
                                             scheduled("fraud-check"),
                                             new WorkflowUpgraded(V1, V2, StepIdMap.builder().drop("fraud-check").build(), T0.plusSeconds(2)),
                                             new UpgradeAnnounced(V1, V2, T0.plusSeconds(2)),
                                             scheduled("fraud-check"));

        var steps = DefaultDurableWorkflowsApi.steps(history);

        assertThat(steps).extracting(ApiWorkflowStep::step, ApiWorkflowStep::state)
                         .containsExactly(tuple("fraud-check", "OPEN"), tuple("fraud-check", "DROPPED"));
        assertThat(steps).extracting(ApiWorkflowStep::scheduledAs).containsOnlyNulls();
    }
}
