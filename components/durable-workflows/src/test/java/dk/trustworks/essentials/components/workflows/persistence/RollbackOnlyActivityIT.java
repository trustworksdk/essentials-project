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
import dk.trustworks.essentials.components.workflows.activity.RollbackOnlyAppendRefusedException;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import org.junit.jupiter.api.*;

import java.util.UUID;

import static dk.trustworks.essentials.components.workflows.persistence.PhaseFiveFlow.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 5 on PostgreSQL: rollback-only activities (G50) on the event store's own {@code EventStoreManagedUnitOfWorkFactory}.
 * Their writes roll back while their result is recorded, and an append inside one is refused before it draws a
 * {@code global_order}, so the aggregate type's event table has no hole.
 */
class RollbackOnlyActivityIT extends AbstractWorkflowIT {

    @BeforeEach
    void startEngine() {
        startWorkflows(PhaseFiveFlow.registry());
        EVENT_STORE = eventStore;
        eventStore.addAggregateEventStreamConfiguration(PROBES, String.class);
    }

    private WorkflowId start(String scenario) {
        var id = WorkflowId.of(scenario + "-" + UUID.randomUUID());
        workflows.start(PhaseFiveFlow.class, id, new Input(id.toString(), scenario));
        return id;
    }

    private long appendProbe(String streamId) {
        return unitOfWorkFactory.withUnitOfWork(uow -> eventStore.appendToStream(PROBES, streamId, new Probe("outside"))
                                                                 .eventList().getFirst().globalEventOrder().longValue());
    }

    @Test
    void a_rollback_only_activitys_write_is_rolled_back_and_its_result_is_recorded() {
        var id = start("dryRun");

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        var history = history(NAME, id);
        assertThat(history).filteredOn(ActivityCompleted.class::isInstance).singleElement()
                           .satisfies(e -> assertThat(((ActivityCompleted) e).result()).isEqualTo("dry-run ok"));
        assertThat(HistoryView.of(history).result()).contains("dry-run ok");
        // the activity wrote through getRequiredUnitOfWork() of the event store's factory on its own virtual thread
        assertThat(OBSERVED.get(id.toString())).startsWith("wf-rollback-only-");
        assertThat(effects(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void an_append_inside_a_rollback_only_activity_is_refused_without_a_retry_and_leaves_no_global_order_hole() {
        var before = appendProbe("p-before");
        var id = start("dryAppend");

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        assertThat(SWALLOWED.get(id.toString())).isInstanceOf(RollbackOnlyAppendRefusedException.class);
        var history = history(NAME, id);
        assertThat(history).filteredOn(ActivityAttemptFailed.class::isInstance).isEmpty();
        assertThat(history).filteredOn(ActivityFailed.class::isInstance).singleElement().satisfies(e -> {
            var failed = (ActivityFailed) e;
            assertThat(failed.step().toString()).isEqualTo("dry");
            assertThat(failed.failure().exceptionType()).isEqualTo(RollbackOnlyAppendRefusedException.class.getName());
        });
        boolean insideStream = unitOfWorkFactory.withUnitOfWork(uow -> eventStore.fetchStream(PROBES, "p-inside").isPresent());
        assertThat(insideStream).isFalse();
        assertThat(appendProbe("p-after")).as("no global_order drawn inside the rollback-only unit of work").isEqualTo(before + 1);
    }
}
