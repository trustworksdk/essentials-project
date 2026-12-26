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
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class EventLogDurableWorkflowsTest {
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

    @Test
    void names_follow_the_workflow_type() {
        assertThat(EventLogDurableWorkflows.queueName(WorkflowName.of("OrderLifecycle")).toString()).isEqualTo("wf:OrderLifecycle");
        assertThat(EventLogHistoryStore.aggregateType(WorkflowName.of("OrderLifecycle")).toString()).isEqualTo("wf_OrderLifecycle");
    }

    @Test
    void the_schema_contributor_creates_the_heads_leases_and_instances_tables_safely() {
        var changes = new DurableWorkflowsSchemaContributor().contribute(dk.trustworks.essentials.components.foundation.schema.SchemaContext.empty());
        assertThat(changes).hasSize(7);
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
        assertThat(changes.subList(4, 6)).allSatisfy(change -> assertThat(change.statements()).allSatisfy(s -> assertThat(s).contains("CREATE INDEX IF NOT EXISTS")
                                                                                                                         .doesNotContain("business_key")));
    }
}
