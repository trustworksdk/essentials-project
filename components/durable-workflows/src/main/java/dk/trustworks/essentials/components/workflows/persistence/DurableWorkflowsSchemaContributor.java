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

/**
 * The durable-workflows module's own schema. The history tables come from the event log
 * ({@code EventLogSchemaContributor}) when {@link EventLogDurableWorkflows} registers the {@code wf_<name>} aggregate
 * types; this contributor owns the rest:
 * <ul>
 *     <li>{@value #INSTANCE_HEADS_TABLE} (decision G3): one row per instance, primary key ({@code type_name},
 *     {@code workflow_id}), saying which generation of the instance is current. Inserted by {@code start} in the
 *     start's transaction, and locked ({@code FOR UPDATE}) by every transition of the instance.</li>
 * </ul>
 * Every statement is safe against an existing object.
 */
public final class DurableWorkflowsSchemaContributor implements EssentialsSchemaContributor {
    public static final String MODULE_ID            = "durable-workflows";
    public static final String INSTANCE_HEADS_TABLE = "wf_instance_heads";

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
                                   .describedAs("Durable workflows: the current generation of each workflow instance"));
    }
}
