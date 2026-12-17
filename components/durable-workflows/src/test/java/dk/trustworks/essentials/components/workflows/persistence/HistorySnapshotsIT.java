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
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.dsl.*;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase 8: a long DSL workflow on PostgreSQL writes history snapshots in its transitions, and an instance whose
 * snapshot row is corrupted finishes from the full history.
 */
class HistorySnapshotsIT extends AbstractWorkflowIT {
    static final WorkflowName NAME = WorkflowName.of("SnapshotFlow");

    public record Input(int before, int after) {
    }

    public record Add(int i) {
    }

    public record Go(String by) {
    }

    public static final class SnapshotFlow extends StepWorkflow<Input, Integer> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(NAME.toString(), 1);
        }

        @Override
        protected Integer run(Input input, StepContext ctx) {
            int sum = 0;
            for (int i = 0; i < input.before(); i++) {
                sum += ctx.step("a" + i, new Add(i), Integer.class);
            }
            ctx.awaitSignal("go", Go.class);
            for (int i = 0; i < input.after(); i++) {
                sum += ctx.step("b" + i, new Add(i), Integer.class);
            }
            return sum;
        }
    }

    @WorkflowActivity(value = "Snapshot.Add", transactional = true)
    public static final class AddActivity implements Activity<Add, Integer> {
        @Override
        public Integer execute(Add request, ActivityContext ctx) {
            return request.i();
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new SnapshotFlow()).registerActivity(new AddActivity());
    }

    record SnapshotRow(int format, int size) {
    }

    Optional<SnapshotRow> snapshotRow(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT format, history_size FROM " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                                         " WHERE type_name = :type AND workflow_id = :id AND generation = 0")
                                     .bind("type", NAME.toString()).bind("id", id.toString())
                                     .map((rs, ctx) -> new SnapshotRow(rs.getInt("format"), rs.getInt("history_size"))).findOne());
    }

    int expected(Input input) {
        return input.before() * (input.before() - 1) / 2 + input.after() * (input.after() - 1) / 2;
    }

    @Test
    void a_long_workflow_writes_snapshots_and_survives_a_corrupt_snapshot_row() {
        startWorkflows(registry(), b -> b.setSnapshotEvery(10));
        var input = new Input(30, 30);
        var intact = WorkflowId.of("snap-intact");
        var corrupt = WorkflowId.of("snap-corrupt");
        workflows.start(SnapshotFlow.class, intact, input);
        workflows.start(SnapshotFlow.class, corrupt, input);
        await().atMost(Duration.ofSeconds(60)).until(() -> workflows.status(NAME, intact).map(WorkflowStatus::status).orElse(null) == WorkflowInstanceStatus.WAITING_SIGNAL &&
                                                          workflows.status(NAME, corrupt).map(WorkflowStatus::status).orElse(null) == WorkflowInstanceStatus.WAITING_SIGNAL);
        var waiting = snapshotRow(intact).orElseThrow();
        assertThat(waiting.format()).isEqualTo(WorkflowSnapshots.FORMAT);
        assertThat(waiting.size()).as("snapshotted in the run up to the wait").isGreaterThanOrEqualTo(history(NAME, intact).size() - 10);

        jdbi.useHandle(h -> h.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                                   " SET state = '{\"state\": {\"com.acme.Gone\": {}}}'::jsonb WHERE workflow_id = :id")
                             .bind("id", corrupt.toString()).execute());
        workflows.signal(SnapshotFlow.class, intact, new Go("ops"));
        workflows.signal(SnapshotFlow.class, corrupt, new Go("ops"));

        for (var id : List.of(intact, corrupt)) {
            awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
            assertThat(HistoryViewResult.of(history(NAME, id))).as(id.toString()).isEqualTo(expected(input));
            var row = snapshotRow(id).orElseThrow();
            assertThat(row.size()).as("snapshotted after the wait too").isGreaterThan(waiting.size());
        }
    }

    /**
     * Phase 11 (Q2.1): the head row's lock reads the snapshot in the same statement; a long history still gets its
     * snapshot from it, a snapshot row of another generation is never handed out, and a short history has none.
     */
    @Test
    void the_head_lock_reads_the_snapshot_of_the_current_generation_only() {
        startWorkflows(registry(), b -> b.setSnapshotEvery(10));
        var longId = WorkflowId.of("snap-long");
        var shortId = WorkflowId.of("snap-short");
        workflows.start(SnapshotFlow.class, longId, new Input(30, 0));
        workflows.start(SnapshotFlow.class, shortId, new Input(1, 0));
        awaitStatus(NAME, longId, WorkflowInstanceStatus.WAITING_SIGNAL);
        awaitStatus(NAME, shortId, WorkflowInstanceStatus.WAITING_SIGNAL);
        var written = snapshotRow(longId).orElseThrow();

        var locked = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, longId)).orElseThrow();
        assertThat(locked.generation()).isZero();
        var row = locked.snapshot().orElseThrow();
        assertThat(row.size()).isEqualTo(written.size());
        assertThat(WorkflowSnapshots.decode(row.format(), row.size(), row.view(), row.state())).as("the long history's snapshot reads back").isPresent();

        var shortLocked = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, shortId)).orElseThrow();
        assertThat(shortLocked.snapshot()).as("a history shorter than snapshotEvery has no snapshot").isEmpty();
        Optional<WorkflowSnapshots.LockedHead> none = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, WorkflowId.of("snap-none")));
        assertThat(none).isEmpty();

        // A snapshot row of a generation the head row has moved past is not the current generation's
        jdbi.useHandle(h -> h.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                   " SET generation = 1 WHERE type_name = :type AND workflow_id = :id")
                             .bind("type", NAME.toString()).bind("id", longId.toString()).execute());
        var moved = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, longId)).orElseThrow();
        assertThat(moved.generation()).isEqualTo(1);
        assertThat(moved.snapshot()).isEmpty();
        jdbi.useHandle(h -> h.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                   " SET generation = 0 WHERE type_name = :type AND workflow_id = :id")
                             .bind("type", NAME.toString()).bind("id", longId.toString()).execute());

        // and the engine finishes the long instance from it
        workflows.signal(SnapshotFlow.class, longId, new Go("ops"));
        awaitStatus(NAME, longId, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryViewResult.of(history(NAME, longId))).isEqualTo(expected(new Input(30, 0)));
    }

    static final class HistoryViewResult {
        static Object of(List<dk.trustworks.essentials.components.workflows.engine.HistoryEvent> history) {
            return dk.trustworks.essentials.components.workflows.engine.HistoryView.of(history).result().orElse(null);
        }
    }
}
