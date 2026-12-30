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

import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.queue.shardowned.adapter.ShardOwnedQueuedMessage;
import dk.trustworks.essentials.components.workflows.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class EventLogDurableWorkflowsTest {
    @Test
    void a_start_refused_for_another_input_names_the_input_types_and_no_values() {
        var type = WorkflowName.of("Order");
        var id = WorkflowId.of("o-1");

        assertThat(EventLogDurableWorkflows.differentInput(type, id, 0, "secret-1", "secret-2"))
                .isEqualTo("Workflow Order/o-1 is already started with a different input: " +
                           "the recorded input and the given one are both of type java.lang.String, but their values differ");
        assertThat(EventLogDurableWorkflows.differentInput(type, id, 0, "secret-1", 42))
                .isEqualTo("Workflow Order/o-1 is already started with a different input: " +
                           "the recorded input is of type java.lang.String, the given one of type java.lang.Integer");
        assertThat(EventLogDurableWorkflows.differentInput(type, id, 2, "secret-1", "secret-2"))
                .isEqualTo("Workflow Order/o-1 is already started with a different input (neither its current generation 2's input nor its original one): " +
                           "the current generation's input and the given one are both of type java.lang.String, but their values differ");
    }

    @Test
    void backoff_grows_by_the_multiplier_up_to_the_max_delay() {
        var retry = new RetrySchedule(Duration.ofSeconds(1), 2.0, Duration.ofSeconds(5), 10, Set.of());
        assertThat(EventLogDurableWorkflows.backoff(retry, 1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(EventLogDurableWorkflows.backoff(retry, 2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(EventLogDurableWorkflows.backoff(retry, 3)).isEqualTo(Duration.ofSeconds(4));
        assertThat(EventLogDurableWorkflows.backoff(retry, 4)).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void a_per_type_parallel_consumers_override_is_validated_and_kept_beside_the_default() {
        var builder = EventLogDurableWorkflows.builder().setParallelConsumers(6);
        assertThatThrownBy(() -> builder.setParallelConsumers(WorkflowName.of("Busy"), 0)).isInstanceOf(IllegalArgumentException.class)
                                                                                        .hasMessageContaining("Busy");
        assertThatThrownBy(() -> builder.setParallelConsumers(null, 2)).hasMessageContaining("No type provided");
        assertThat(builder.setParallelConsumers(WorkflowName.of("Busy"), 16)).isSameAs(builder);
    }

    private static final WorkflowId STUCK = WorkflowId.of("stuck");

    private static final Instant    ADDED = Instant.parse("2026-12-11T10:00:00Z");

    private static QueuedMessage deadLetter(Object payload, long historyOrder, String error) {
        return deadLetter(payload, historyOrder, ADDED, error);
    }

    /** @param addedAt null as the shard-owned queues return it for a dead letter; hence their message type, which allows it */
    private static QueuedMessage deadLetter(Object payload, long historyOrder, Instant addedAt, String error) {
        return ShardOwnedQueuedMessage.read(QueueEntryId.random(), QueueName.of("wf:Test"),
                                            Message.of(payload, MessageMetaData.of(EventLogDurableWorkflows.HISTORY_ORDER_METADATA_KEY, String.valueOf(historyOrder))),
                                            1, addedAt, null, true, error);
    }

    @Test
    void of_dead_letters_at_the_same_history_position_the_one_with_the_latest_added_timestamp_gives_the_last_error() {
        var before = deadLetter(new Resume(STUCK, 1), 4, ADDED, "before the retry");
        var after  = deadLetter(new Resume(STUCK, 1), 4, ADDED.plusSeconds(60), "after the retry");

        // the message queued later wins, whatever its place in the page
        assertThat(EventLogDurableWorkflows.deadLettersOf(STUCK, 1, List.of(before, after)).lastError()).isEqualTo("after the retry");
        assertThat(EventLogDurableWorkflows.deadLettersOf(STUCK, 1, List.of(after, before)).lastError()).isEqualTo("after the retry");
    }

    @Test
    void of_dead_letters_at_the_same_history_position_without_added_timestamps_the_last_returned_gives_the_last_error() {
        // the shard-owned queues return dead letters in the order they were dead-lettered
        var page = List.of(deadLetter(new Resume(STUCK, 1), 4, null, "before the retry"),
                           deadLetter(new Resume(STUCK, 1), 4, null, "after the retry"),
                           deadLetter(new Resume(STUCK, 1), 3, null, "an earlier position"));

        assertThat(EventLogDurableWorkflows.deadLettersOf(STUCK, 1, page).lastError()).isEqualTo("after the retry");
    }

    @Test
    void the_dead_letters_of_an_instance_are_those_of_its_current_generation_with_the_error_at_the_latest_history_position() {
        var step = StepId.of("a");
        var page = List.of(deadLetter(new RunActivity(STUCK, 1, step, 1), 5, "latest"),
                           deadLetter(new FireTimer(STUCK, 1, TimerId.of("t"), Instant.EPOCH), 3, "earlier"),
                           deadLetter(new ActivityDeadline(STUCK, 1, step, 1), 2, "earlier"),
                           deadLetter(new Resume(STUCK, 1), 1, "earlier"),
                           deadLetter(new RunActivity(STUCK, 0, step, 1), 9, "an older generation"),
                           deadLetter(new Resume(WorkflowId.of("other"), 1), 9, "another instance"),
                           deadLetter("not a workflow message", 9, "foreign"));

        assertThat(EventLogDurableWorkflows.deadLettersOf(STUCK, 1, page)).isEqualTo(new WorkflowDeadLetters(4, "latest", false));
        assertThat(EventLogDurableWorkflows.deadLettersOf(WorkflowId.of("healthy"), 1, page)).isEqualTo(new WorkflowDeadLetters(0, null, false));
    }

    @Test
    void more_dead_letters_than_one_read_examines_are_reported_as_truncated() {
        var full = Collections.nCopies(EventLogDurableWorkflows.MAX_DEAD_LETTERS_EXAMINED, deadLetter(new Resume(WorkflowId.of("other"), 0), 1, "x"));
        var beyond = new ArrayList<>(full);
        beyond.add(deadLetter(new Resume(STUCK, 0), 1, "not examined"));

        assertThat(EventLogDurableWorkflows.deadLettersOf(STUCK, 0, full)).isEqualTo(new WorkflowDeadLetters(0, null, false));
        assertThat(EventLogDurableWorkflows.deadLettersOf(STUCK, 0, beyond)).isEqualTo(new WorkflowDeadLetters(0, null, true));
    }

    @Test
    void names_follow_the_workflow_type() {
        assertThat(EventLogDurableWorkflows.queueName(WorkflowName.of("OrderLifecycle")).toString()).isEqualTo("wf:OrderLifecycle");
        assertThat(EventLogHistoryStore.aggregateType(WorkflowName.of("OrderLifecycle")).toString()).isEqualTo("wf_OrderLifecycle");
    }

    @Test
    void the_schema_contributor_creates_the_heads_leases_and_instances_tables_safely() {
        var changes = new DurableWorkflowsSchemaContributor().contribute(dk.trustworks.essentials.components.foundation.schema.SchemaContext.empty());
        assertThat(changes).hasSize(9);
        assertThat(changes.get(0).objectName()).isEqualTo("wf_instance_heads");
        assertThat(changes.get(0).statements()).allSatisfy(s -> assertThat(s).contains("IF NOT EXISTS").contains("PRIMARY KEY (type_name, workflow_id)"));
        assertThat(changes.get(1).objectName()).isEqualTo("wf_activity_leases");
        assertThat(changes.get(1).statements()).allSatisfy(s -> assertThat(s).contains("IF NOT EXISTS")
                                                                             .contains("PRIMARY KEY (type_name, workflow_id, generation, step_id)")
                                                                             .contains("lease_until TIMESTAMPTZ NULL")
                                                                             .contains("checkpoint  JSONB"));
        assertThat(changes.get(2).objectName()).isEqualTo("wf_instances");
        assertThat(changes.get(2).statements()).allSatisfy(s -> assertThat(s).contains("IF NOT EXISTS").contains("PRIMARY KEY (type_name, workflow_id)")
                                                                             .contains("business_key TEXT"));
        assertThat(changes.get(3).objectName()).isEqualTo("wf_snapshots");
        assertThat(changes.get(3).statements()).allSatisfy(s -> assertThat(s).contains("IF NOT EXISTS")
                                                                             .contains("PRIMARY KEY (type_name, workflow_id, generation)")
                                                                             .contains("state        JSONB NOT NULL"));
        assertThat(changes.get(6).objectName()).isEqualTo("wf_activity_leases");
        assertThat(changes.get(6).statements()).allSatisfy(s -> assertThat(s).contains("ADD COLUMN IF NOT EXISTS closed BOOLEAN NOT NULL DEFAULT FALSE"));
        assertThat(List.of(changes.get(4), changes.get(5), changes.get(7), changes.get(8))).allSatisfy(change -> assertThat(change.statements()).allSatisfy(s -> assertThat(s).contains("CREATE INDEX IF NOT EXISTS")
                                                                                                                         .doesNotContain("business_key")));
    }
}
