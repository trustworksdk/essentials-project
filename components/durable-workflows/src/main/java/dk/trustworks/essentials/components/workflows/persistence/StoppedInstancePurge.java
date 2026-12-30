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
import org.jdbi.v3.core.Handle;

import java.time.*;
import java.util.List;

import static dk.trustworks.essentials.components.workflows.persistence.DurableWorkflowsSchemaContributor.*;

/**
 * The statement behind {@link DurableWorkflows#purgeStopped(WorkflowName, Duration, int)} (decision G154): deletes the
 * {@value DurableWorkflowsSchemaContributor#INSTANCES_TABLE} and {@value DurableWorkflowsSchemaContributor#SNAPSHOTS_TABLE}
 * rows of stopped instances, oldest first.
 * <p>
 * The {@value DurableWorkflowsSchemaContributor#INSTANCE_HEADS_TABLE} row is locked but kept: it is what tells
 * {@code start} that the id is taken. Without it a start would append to the history that is still there.
 */
final class StoppedInstancePurge {
    /**
     * The stored statuses no later history entry changes. Not {@link WorkflowInstanceStatus#DIVERGED}, although the
     * engine counts it as stopped: a resume or an upgrade sets such an instance running again.
     */
    private static final List<String> FINAL_STATUSES = List.of(WorkflowInstanceStatus.COMPLETED.name(),
                                                               WorkflowInstanceStatus.FAILED.name(),
                                                               WorkflowInstanceStatus.TERMINATED.name());

    /**
     * The generations must match because a generation that continued as new is {@code COMPLETED} in the view until the
     * view reaches the next one. SKIP LOCKED: an instance in a transition, or a row the view is writing, is left for a
     * later call instead of waited for, so the purge cannot deadlock with either.
     */
    private static final String DELETE_STOPPED = "WITH candidates AS (" +
                                                 "SELECT i.type_name, i.workflow_id FROM " + INSTANCES_TABLE + " i" +
                                                 " JOIN " + INSTANCE_HEADS_TABLE + " h" +
                                                 " ON h.type_name = i.type_name AND h.workflow_id = i.workflow_id AND h.generation = i.generation" +
                                                 " WHERE i.type_name = :type AND i.status IN (<statuses>) AND i.updated_at <= :stoppedBefore" +
                                                 " ORDER BY i.updated_at LIMIT :limit FOR UPDATE OF i, h SKIP LOCKED)," +
                                                 " snapshots AS (" +
                                                 "DELETE FROM " + SNAPSHOTS_TABLE + " s USING candidates c" +
                                                 " WHERE s.type_name = c.type_name AND s.workflow_id = c.workflow_id)" +
                                                 " DELETE FROM " + INSTANCES_TABLE + " i USING candidates c" +
                                                 " WHERE i.type_name = c.type_name AND i.workflow_id = c.workflow_id";

    private StoppedInstancePurge() {
    }

    /**
     * @return the number of instances purged, at most {@code maxInstances}
     */
    static int purge(Handle handle, WorkflowName type, Instant stoppedBefore, int maxInstances) {
        return handle.createUpdate(DELETE_STOPPED)
                     .bind("type", type.toString())
                     .bindList("statuses", FINAL_STATUSES)
                     .bind("stoppedBefore", OffsetDateTime.ofInstant(stoppedBefore, ZoneOffset.UTC))
                     .bind("limit", maxInstances)
                     .execute();
    }
}
