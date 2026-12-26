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
import dk.trustworks.essentials.components.workflows.upgrade.StepIdMap;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import static dk.trustworks.essentials.components.workflows.persistence.DurableWorkflowsSchemaContributor.ACTIVITY_LEASES_TABLE;

/**
 * The statements on {@value DurableWorkflowsSchemaContributor#ACTIVITY_LEASES_TABLE} (decision G34): one row per
 * claimed step of an external or asynchronous activity, holding the current attempt, its worker, its lease and the
 * step's latest checkpoint. Every statement runs on the caller's handle, so it commits with the transition or heartbeat
 * that issued it.
 */
final class ActivityLeases {
    /** The primary key of a lease row */
    record Key(WorkflowName type, WorkflowId workflowId, int generation, StepId step) {
    }

    /**
     * @param leaseUntil null when the attempt is fenced (timed out or failed) or the row is closed
     * @param closed     the step closed with this attempt: kept only so that the attempt's deadline is acknowledged
     *                   cheaply; no reader but {@link #find} sees a closed row
     */
    record Lease(int attempt, Instant leaseUntil, boolean closed) {
    }

    private static final String WHERE_KEY = " WHERE type_name = :type AND workflow_id = :id AND generation = :generation AND step_id = :step";

    private ActivityLeases() {
    }

    /**
     * Claims the step for {@code attempt}: inserts the row, or takes over an existing one and keeps its checkpoint. A
     * closed row (a former scheduling of the same step id) is taken over as if it were absent: open again, with no
     * checkpoint.
     *
     * @return the step's checkpoint as JSON; empty when no attempt stored one
     */
    static Optional<String> claim(Handle handle, Key key, int attempt, String worker, Instant leaseUntil) {
        return handle.createQuery("INSERT INTO " + ACTIVITY_LEASES_TABLE + " (type_name, workflow_id, generation, step_id, attempt, worker, lease_until)" +
                                          " VALUES (:type, :id, :generation, :step, :attempt, :worker, :leaseUntil)" +
                                          " ON CONFLICT (type_name, workflow_id, generation, step_id) DO UPDATE" +
                                          " SET attempt = EXCLUDED.attempt, worker = EXCLUDED.worker, lease_until = EXCLUDED.lease_until," +
                                          " checkpoint = CASE WHEN " + ACTIVITY_LEASES_TABLE + ".closed THEN NULL ELSE " + ACTIVITY_LEASES_TABLE + ".checkpoint END," +
                                          " closed = FALSE" +
                                          " RETURNING checkpoint::text")
                     .bind("type", key.type().toString())
                     .bind("id", key.workflowId().toString())
                     .bind("generation", key.generation())
                     .bind("step", key.step().toString())
                     .bind("attempt", attempt)
                     .bind("worker", worker)
                     .bind("leaseUntil", Timestamp.from(leaseUntil))
                     .map((rs, ctx) -> Optional.ofNullable(rs.getString(1)))
                     .one();
    }

    /**
     * Moves the lease of {@code attempt} on to {@code leaseUntil} (never back) and stores {@code checkpointJson} unless
     * it is null.
     *
     * @return false when the row belongs to another attempt, is fenced or is gone
     */
    static boolean renew(Handle handle, Key key, int attempt, Instant leaseUntil, String checkpointJson) {
        return bindKey(handle.createUpdate("UPDATE " + ACTIVITY_LEASES_TABLE +
                                                   " SET lease_until = GREATEST(lease_until, :leaseUntil), checkpoint = COALESCE(CAST(:checkpoint AS JSONB), checkpoint)" +
                                                   WHERE_KEY + " AND attempt = :attempt AND lease_until IS NOT NULL AND NOT closed"), key)
                       .bind("attempt", attempt)
                       .bind("leaseUntil", Timestamp.from(leaseUntil))
                       .bind("checkpoint", checkpointJson)
                       .execute() == 1;
    }

    /**
     * Reads the step's row without locking it, closed or not: the cheap check of a due {@code ActivityDeadline}, before
     * its transition locks the head row and loads the history.
     */
    static Optional<Lease> find(Handle handle, Key key) {
        return bindKey(handle.createQuery("SELECT attempt, lease_until, closed FROM " + ACTIVITY_LEASES_TABLE + WHERE_KEY), key)
                       .map((rs, ctx) -> {
                           var leaseUntil = rs.getTimestamp("lease_until");
                           return new Lease(rs.getInt("attempt"), leaseUntil == null ? null : leaseUntil.toInstant(), rs.getBoolean("closed"));
                       })
                       .findOne();
    }

    /**
     * Locks the step's row for a deadline check. A closed row is not returned: to this check it is as absent as the
     * deleted row it replaces.
     */
    static Optional<Lease> lock(Handle handle, Key key) {
        return bindKey(handle.createQuery("SELECT attempt, lease_until FROM " + ACTIVITY_LEASES_TABLE + WHERE_KEY + " AND NOT closed FOR UPDATE"), key)
                       .map((rs, ctx) -> {
                           var leaseUntil = rs.getTimestamp("lease_until");
                           return new Lease(rs.getInt("attempt"), leaseUntil == null ? null : leaseUntil.toInstant(), false);
                       })
                       .findOne();
    }

    /**
     * Fences {@code attempt}, so its next heartbeat fails, and stores {@code checkpointJson} unless it is null.
     */
    static void fence(Handle handle, Key key, int attempt, String checkpointJson) {
        bindKey(handle.createUpdate("UPDATE " + ACTIVITY_LEASES_TABLE + " SET lease_until = NULL, checkpoint = COALESCE(CAST(:checkpoint AS JSONB), checkpoint)" +
                                            WHERE_KEY + " AND attempt = :attempt AND NOT closed"), key)
                .bind("attempt", attempt)
                .bind("checkpoint", checkpointJson)
                .execute();
    }

    /**
     * Closes the row of a step that has closed, in the transition that closes it, instead of deleting it: the attempt's
     * {@code ActivityDeadline} still comes due and then finds the row closed, which {@link #find} reads without the head
     * lock or the history. The row goes when the instance stops ({@link #deleteInstance}) or a later scheduling of the
     * same step id claims it ({@link #claim}).
     */
    static void close(Handle handle, Key key) {
        bindKey(handle.createUpdate("UPDATE " + ACTIVITY_LEASES_TABLE + " SET closed = TRUE, lease_until = NULL, checkpoint = NULL" + WHERE_KEY), key).execute();
    }

    /**
     * Deletes the row of a step an upgrade dropped.
     */
    static void delete(Handle handle, Key key) {
        bindKey(handle.createUpdate("DELETE FROM " + ACTIVITY_LEASES_TABLE + WHERE_KEY), key).execute();
    }

    /**
     * Deletes every row of an instance that has stopped.
     */
    /**
     * Carries an instance's lease rows over an upgrade: a renamed step's row moves to the new id, a dropped step's row
     * is deleted. Only called when no attempt of the instance runs, so the rows hold only a failed attempt's fence and
     * checkpoint.
     */
    static void carryOver(Handle handle, WorkflowName type, WorkflowId workflowId, int generation, StepIdMap stepIds) {
        for (var dropped : stepIds.dropped()) {
            delete(handle, new Key(type, workflowId, generation, dropped));
        }
        // two passes: a swap (a->b, b->a) is a valid map (G73 refuses only a merge), and renaming one row straight onto
        // another row's id would hit the primary key; the first pass parks each row under an id no step has
        var parkedPrefix = "carry-over-" + java.util.UUID.randomUUID() + ":";
        for (var renamed : stepIds.renamed().entrySet()) {
            bindKey(handle.createUpdate("UPDATE " + ACTIVITY_LEASES_TABLE + " SET step_id = :to" + WHERE_KEY), new Key(type, workflowId, generation, renamed.getKey()))
                    .bind("to", parkedPrefix + renamed.getValue())
                    .execute();
        }
        for (var target : stepIds.renamed().values()) {
            handle.createUpdate("UPDATE " + ACTIVITY_LEASES_TABLE + " SET step_id = :to" +
                                        " WHERE type_name = :type AND workflow_id = :id AND generation = :generation AND step_id = :parked")
                  .bind("type", type.toString())
                  .bind("id", workflowId.toString())
                  .bind("generation", generation)
                  .bind("parked", parkedPrefix + target)
                  .bind("to", target.toString())
                  .execute();
        }
    }

    static void deleteInstance(Handle handle, WorkflowName type, WorkflowId workflowId) {
        handle.createUpdate("DELETE FROM " + ACTIVITY_LEASES_TABLE + " WHERE type_name = :type AND workflow_id = :id")
              .bind("type", type.toString())
              .bind("id", workflowId.toString())
              .execute();
    }

    private static <S extends org.jdbi.v3.core.statement.SqlStatement<S>> S bindKey(S statement, Key key) {
        return statement.bind("type", key.type().toString())
                        .bind("id", key.workflowId().toString())
                        .bind("generation", key.generation())
                        .bind("step", key.step().toString());
    }
}
