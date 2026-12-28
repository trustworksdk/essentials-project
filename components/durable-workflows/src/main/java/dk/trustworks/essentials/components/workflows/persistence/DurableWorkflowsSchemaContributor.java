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

import dk.trustworks.essentials.components.foundation.schema.*;

import java.util.List;

import static dk.trustworks.essentials.components.foundation.postgresql.PostgresqlSchemaStatements.addColumnUnlessPresent;
import static dk.trustworks.essentials.components.foundation.postgresql.PostgresqlSchemaStatements.createIndexUnlessPresent;

/**
 * The durable-workflows module's own schema. The history tables come from the event log
 * ({@code EventLogSchemaContributor}) when {@link EventLogDurableWorkflows} registers the {@code wf_<name>} aggregate
 * types; this contributor owns the rest:
 * <ul>
 *     <li>{@value #INSTANCE_HEADS_TABLE} (decision G3): one row per instance, primary key ({@code type_name},
 *     {@code workflow_id}), saying which generation of the instance is current. Inserted by {@code start} in the
 *     start's transaction, and locked ({@code FOR UPDATE}) by every transition of the instance. Never deleted, not even
 *     by {@code DurableWorkflows.purgeStopped} (decision G154): the history it points to stays too.</li>
 *     <li>{@value #ACTIVITY_LEASES_TABLE} (decision G34): one row per claimed step of an external or asynchronous
 *     activity, primary key ({@code type_name}, {@code workflow_id}, {@code generation}, {@code step_id}), holding the
 *     current attempt, its worker, its lease ({@code NULL} once fenced) and the step's latest checkpoint, which
 *     survives the step's attempts. Written by the claim, a heartbeat and a deadline check; closed ({@code closed})
 *     when the step closes, so its attempt's deadline is acknowledged without a transition; deleted when the instance
 *     stops.</li>
 *     <li>{@value #INSTANCES_TABLE}: the instances view, one row per instance, primary key ({@code type_name},
 *     {@code workflow_id}), written only by {@link WorkflowInstancesView}; {@code DurableWorkflows.purgeStopped} deletes
 *     rows of stopped instances. Indexed by (type, version, status) for the counts, and by {@code updated_at} alone, per
 *     status and per type for the lists, which show the newest update first, and for the purge, which takes one type's
 *     oldest first; {@code business_key} is deliberately not indexed (decision P2).</li>
 *     <li>{@value #SNAPSHOTS_TABLE}: the latest history snapshot of each instance generation, primary key
 *     ({@code type_name}, {@code workflow_id}, {@code generation}). Deleted when the generation continues as new, or by
 *     {@code DurableWorkflows.purgeStopped}.</li>
 * </ul>
 * Every statement is safe against an existing object.
 */
public final class DurableWorkflowsSchemaContributor implements EssentialsSchemaContributor {
    public static final String MODULE_ID            = "durable-workflows";
    public static final String INSTANCE_HEADS_TABLE = "wf_instance_heads";
    public static final String ACTIVITY_LEASES_TABLE = "wf_activity_leases";
    public static final String INSTANCES_TABLE       = "wf_instances";
    public static final String SNAPSHOTS_TABLE       = "wf_snapshots";

    @Override
    public String moduleId() {
        return MODULE_ID;
    }

    @Override
    public int order() {
        return SchemaOrder.ORDER_AGGREGATES;
    }

    @Override
    public List<SchemaChange> contribute(SchemaContext context) {
        return List.of(SchemaChange.repeatable("instance-heads-table",
                                               INSTANCE_HEADS_TABLE,
                                               "CREATE TABLE IF NOT EXISTS " + INSTANCE_HEADS_TABLE + " (\n" +
                                                       "    type_name   TEXT NOT NULL,\n" +
                                                       "    workflow_id TEXT NOT NULL,\n" +
                                                       "    generation  INT  NOT NULL,\n" +
                                                       "    PRIMARY KEY (type_name, workflow_id)\n" +
                                                       ")")
                                   .describedAs("Durable workflows: the current generation of each workflow instance"),
                       SchemaChange.repeatable("activity-leases-table",
                                               ACTIVITY_LEASES_TABLE,
                                               "CREATE TABLE IF NOT EXISTS " + ACTIVITY_LEASES_TABLE + " (\n" +
                                                       "    type_name   TEXT        NOT NULL,\n" +
                                                       "    workflow_id TEXT        NOT NULL,\n" +
                                                       "    generation  INT         NOT NULL,\n" +
                                                       "    step_id     TEXT        NOT NULL,\n" +
                                                       "    attempt     INT         NOT NULL,\n" +
                                                       "    worker      TEXT        NOT NULL,\n" +
                                                       "    lease_until TIMESTAMPTZ NULL,\n" +
                                                       "    checkpoint  JSONB       NULL,\n" +
                                                       "    PRIMARY KEY (type_name, workflow_id, generation, step_id)\n" +
                                                       ")")
                                   .describedAs("Durable workflows: the lease and checkpoint of each claimed external activity step"),
                       SchemaChange.repeatable("instances-table",
                                               INSTANCES_TABLE,
                                               "CREATE TABLE IF NOT EXISTS " + INSTANCES_TABLE + " (\n" +
                                                       "    type_name    TEXT        NOT NULL,\n" +
                                                       "    workflow_id  TEXT        NOT NULL,\n" +
                                                       "    version      INT         NOT NULL,\n" +
                                                       "    generation   INT         NOT NULL,\n" +
                                                       "    status       TEXT        NOT NULL,\n" +
                                                       "    current_step TEXT        NULL,\n" +
                                                       "    attempt      INT         NOT NULL,\n" +
                                                       "    last_error   TEXT        NULL,\n" +
                                                       "    next_timer   TIMESTAMPTZ NULL,\n" +
                                                       "    started_at   TIMESTAMPTZ NOT NULL,\n" +
                                                       "    updated_at   TIMESTAMPTZ NOT NULL,\n" +
                                                       "    business_key TEXT        NULL,\n" +
                                                       "    history_size INT         NOT NULL,\n" +
                                                       "    PRIMARY KEY (type_name, workflow_id)\n" +
                                                       ")")
                                   .describedAs("Durable workflows: the instances view, one row per workflow instance"),
                       SchemaChange.repeatable("snapshots-table",
                                               SNAPSHOTS_TABLE,
                                               "CREATE TABLE IF NOT EXISTS " + SNAPSHOTS_TABLE + " (\n" +
                                                       "    type_name    TEXT  NOT NULL,\n" +
                                                       "    workflow_id  TEXT  NOT NULL,\n" +
                                                       "    generation   INT   NOT NULL,\n" +
                                                       "    format       INT   NOT NULL,\n" +
                                                       "    history_size INT   NOT NULL,\n" +
                                                       "    view         JSONB NOT NULL,\n" +
                                                       "    state        JSONB NOT NULL,\n" +
                                                       "    PRIMARY KEY (type_name, workflow_id, generation)\n" +
                                                       ")")
                                   .describedAs("Durable workflows: the latest history snapshot of each workflow instance generation, a cache of its folded state"),
                       SchemaChange.repeatable("instances-type-version-status-index",
                                               INSTANCES_TABLE + "_type_version_status",
                                               // Checks the catalog first: CREATE INDEX takes SHARE on the table even when the index
                                               // exists, which blocks the writes of the instances already running
                                               createIndexUnlessPresent(INSTANCES_TABLE,
                                                                        INSTANCES_TABLE + "_type_version_status",
                                                                        "CREATE INDEX IF NOT EXISTS " + INSTANCES_TABLE + "_type_version_status ON " + INSTANCES_TABLE +
                                                                                " (type_name, version, status)"))
                                   .describedAs("Durable workflows: lists and per-version counts of one workflow type"),
                       SchemaChange.repeatable("instances-status-index",
                                               INSTANCES_TABLE + "_status",
                                               createIndexUnlessPresent(INSTANCES_TABLE,
                                                                        INSTANCES_TABLE + "_status",
                                                                        "CREATE INDEX IF NOT EXISTS " + INSTANCES_TABLE + "_status ON " + INSTANCES_TABLE + " (status, updated_at)"))
                                   .describedAs("Durable workflows: lists of every workflow type by status"),
                       // Its own change, so the table's change keeps its checksum. Only when missing: ADD COLUMN IF NOT EXISTS
                       // alone locks the table exclusively on every start (PostgresqlSchemaStatements)
                       SchemaChange.repeatable("activity-leases-closed-column",
                                               ACTIVITY_LEASES_TABLE,
                                               addColumnUnlessPresent(ACTIVITY_LEASES_TABLE,
                                                                      "closed",
                                                                      "ALTER TABLE " + ACTIVITY_LEASES_TABLE + " ADD COLUMN IF NOT EXISTS closed BOOLEAN NOT NULL DEFAULT FALSE"))
                                   .describedAs("Durable workflows: a closed step's lease row, kept until the instance stops so its deadline is acknowledged cheaply"),
                       SchemaChange.repeatable("instances-updated-index",
                                               INSTANCES_TABLE + "_updated",
                                               createIndexUnlessPresent(INSTANCES_TABLE,
                                                                        INSTANCES_TABLE + "_updated",
                                                                        "CREATE INDEX IF NOT EXISTS " + INSTANCES_TABLE + "_updated ON " + INSTANCES_TABLE + " (updated_at)"))
                                   .describedAs("Durable workflows: the list of every instance, newest update first"),
                       SchemaChange.repeatable("instances-type-updated-index",
                                               INSTANCES_TABLE + "_type_updated",
                                               createIndexUnlessPresent(INSTANCES_TABLE,
                                                                        INSTANCES_TABLE + "_type_updated",
                                                                        "CREATE INDEX IF NOT EXISTS " + INSTANCES_TABLE + "_type_updated ON " + INSTANCES_TABLE +
                                                                                " (type_name, updated_at)"))
                                   .describedAs("Durable workflows: the list of one workflow type, newest update first, and the purge of its oldest stopped instances"));
    }
}
