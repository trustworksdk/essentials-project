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
import dk.trustworks.essentials.components.workflows.dsl.StepJournal;
import dk.trustworks.essentials.components.workflows.engine.*;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.jdbi.v3.core.Handle;
import org.slf4j.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * History snapshots (phase 8): how a {@link HistorySnapshot} is written to and read from JSON, and the
 * {@value DurableWorkflowsSchemaContributor#SNAPSHOTS_TABLE} row that holds the latest one of each instance generation.
 * <p>
 * A snapshot is a cache, never the source of truth. It is written in the transaction of the transition that reached
 * it, so it never describes a history that does not exist. Every way it can be wrong ends in the full history being
 * folded instead: a row of another {@link #FORMAT}, a row that does not parse, a state that does not read back, a
 * history that does not reach the size the row covers, or a tail that holds an upgrade ({@link SnapshottedHistory#usable()}).
 * <p>
 * Only a definition whose {@link WorkflowDefinition#snapshotState()} is true is snapshotted, and only when its state and
 * the engine's bookkeeping write and read back to the same JSON.
 */
public final class WorkflowSnapshots {
    private static final Logger log = LoggerFactory.getLogger(WorkflowSnapshots.class);

    /** The snapshot format; a row of another format is ignored and replaced by the next snapshot */
    public static final int FORMAT                  = 5;
    /** Default number of history entries between two snapshots */
    public static final int DEFAULT_SNAPSHOT_EVERY  = 100;

    private WorkflowSnapshots() {
    }

    /**
     * A snapshot as JSON
     *
     * @param size  the history size it covers
     * @param view  the engine's bookkeeping, its version and the covered upgrades ({@code ViewDocument})
     * @param state the definition's state ({@code StateDocument})
     */
    public record Encoded(int size, String view, String state) {
    }

    record ViewDocument(int format, WorkflowType type, HistoryView.Memento view, List<HistorySnapshot.UpgradeAt> upgrades) {
    }

    record StateDocument(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object state) {
    }

    /**
     * @param definition the definition the state belongs to
     * @param view       the engine's bookkeeping after the history the snapshot covers
     * @param state      the definition's state after that history
     * @param upgrades   the upgrades in that history, with their positions
     * @return the snapshot as JSON; empty when the definition does not snapshot its state, or when the state or the
     * bookkeeping does not write and read back to the same JSON
     */
    public static Optional<Encoded> encode(WorkflowDefinition<?, ?> definition, HistoryView view, Object state, List<HistorySnapshot.UpgradeAt> upgrades) {
        requireNonNull(definition, "No definition provided");
        requireNonNull(view, "No view provided");
        requireNonNull(upgrades, "No upgrades provided");
        if (!definition.snapshotState() || state == null || view.type().isEmpty() || view.size() < 1) {
            return Optional.empty();
        }
        try {
            var mapper = WorkflowJson.mapper();
            var viewJson = mapper.writeValueAsString(new ViewDocument(FORMAT, view.type().get(), view.memento(), upgrades));
            var stateJson = mapper.writeValueAsString(new StateDocument(state instanceof StepJournal journal ? journal.memento() : state));
            // the round trip: a snapshot that would read back as something else is never written
            var viewBack = mapper.writeValueAsString(mapper.readValue(viewJson, ViewDocument.class));
            var stateBack = mapper.writeValueAsString(mapper.readValue(stateJson, StateDocument.class));
            if (!viewJson.equals(viewBack) || !stateJson.equals(stateBack)) {
                log.debug("Not snapshotting workflow {}: its {} does not read back to the same JSON", view.type().get(),
                          viewJson.equals(viewBack) ? "state" : "bookkeeping");
                return Optional.empty();
            }
            return Optional.of(new Encoded(view.size(), viewJson, stateJson));
        } catch (RuntimeException e) {
            log.debug("Not snapshotting workflow {}: {}", view.type().get(), e.toString());
            return Optional.empty();
        }
    }

    /**
     * @return the snapshot, each call of its {@link HistorySnapshot#state()} supplier returning its own copy of the state
     * (the first call the one parsed here, every later call one it parses itself); empty when {@code format} is not
     * {@link #FORMAT} or the JSON does not read back (logged as a warning)
     */
    public static Optional<HistorySnapshot> decode(int format, int size, String viewJson, String stateJson) {
        if (format != FORMAT) {
            return Optional.empty();
        }
        try {
            var document = WorkflowJson.mapper().readValue(requireNonNull(viewJson, "No view provided"), ViewDocument.class);
            if (document.format() != FORMAT) {
                return Optional.empty();
            }
            requireNonNull(stateJson, "No state provided");
            // read here so a state that does not read back is refused; the first call takes this copy, later calls parse their own
            var validated = new AtomicReference<>(readState(stateJson));
            return Optional.of(new HistorySnapshot(size, document.type(), document.view(), document.upgrades(), () -> {
                var state = validated.getAndSet(null);
                return state != null ? state : readState(stateJson);
            }));
        } catch (RuntimeException e) {
            log.warn("Ignoring a history snapshot at size {} that cannot be read; the full history is folded instead: {}", size, e.toString());
            return Optional.empty();
        }
    }

    /**
     * @return {@code encoded} read back
     */
    public static Optional<HistorySnapshot> decode(Encoded encoded) {
        requireNonNull(encoded, "No encoded provided");
        return decode(FORMAT, encoded.size(), encoded.view(), encoded.state());
    }

    private static Object readState(String stateJson) {
        var state = WorkflowJson.mapper().readValue(stateJson, StateDocument.class).state();
        if (state == null) {
            throw new IllegalStateException("The snapshot has no state");
        }
        return state instanceof StepJournal.Memento memento ? StepJournal.of(memento) : state;
    }

    /**
     * @param before   the history before a transition (a {@link SnapshottedHistory} answers from its snapshot)
     * @param appended what the transition appended
     * @return every upgrade in {@code before} and {@code appended}, with its position
     */
    static List<HistorySnapshot.UpgradeAt> upgrades(List<HistoryEvent> before, List<HistoryEvent> appended) {
        var upgrades = new ArrayList<HistorySnapshot.UpgradeAt>(1);
        if (before instanceof SnapshottedHistory snapshotted && snapshotted.usable()) {
            upgrades.addAll(snapshotted.snapshot().upgrades());
            upgrades.addAll(HistorySnapshot.upgradesIn(snapshotted.tail(), snapshotted.snapshot().size()));
        } else {
            upgrades.addAll(HistorySnapshot.upgradesIn(before, 0));
        }
        upgrades.addAll(HistorySnapshot.upgradesIn(appended, before.size()));
        return upgrades;
    }

    /** A {@value DurableWorkflowsSchemaContributor#SNAPSHOTS_TABLE} row */
    record Row(int format, int size, String view, String state) {
    }

    /**
     * An instance's locked {@value DurableWorkflowsSchemaContributor#INSTANCE_HEADS_TABLE} row
     *
     * @param generation the current generation
     * @param snapshot   the snapshot row of that generation, if any
     */
    record LockedHead(int generation, Optional<Row> snapshot) {
    }

    /**
     * Locks the instance's {@value DurableWorkflowsSchemaContributor#INSTANCE_HEADS_TABLE} row ({@code FOR UPDATE OF}
     * the head row only, as a lock of that row alone would) and reads the snapshot row of its generation in the same
     * statement: one round trip instead of two on every transition (phase 11).
     * <p>
     * Under READ COMMITTED a statement that waited for the head row re-reads only the locked row; the snapshot row it
     * returns can then be older than one the lock holder just wrote, or belong to the generation the holder closed.
     * Both are safe for a cache: an older snapshot still covers a prefix of this append-only history (its tail is just
     * longer), and a row of another generation is dropped here, so the full history is folded instead.
     *
     * @return empty when the instance has no head row
     */
    static Optional<LockedHead> lockHeadWithSnapshot(Handle handle, WorkflowName type, WorkflowId id) {
        return handle.createQuery("SELECT h.generation, s.generation AS snapshot_generation, s.format, s.history_size, s.view::text AS view, s.state::text AS state" +
                                          " FROM " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE + " h" +
                                          " LEFT JOIN " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE + " s" +
                                          " ON s.type_name = h.type_name AND s.workflow_id = h.workflow_id AND s.generation = h.generation" +
                                          " WHERE h.type_name = :type AND h.workflow_id = :id FOR UPDATE OF h")
                     .bind("type", type.toString())
                     .bind("id", id.toString())
                     .map((rs, ctx) -> {
                         var generation = rs.getInt("generation");
                         var snapshotGeneration = rs.getObject("snapshot_generation", Integer.class);
                         var snapshot = snapshotGeneration != null && snapshotGeneration == generation
                                        ? Optional.of(new Row(rs.getInt("format"), rs.getInt("history_size"), rs.getString("view"), rs.getString("state")))
                                        : Optional.<Row>empty();
                         return new LockedHead(generation, snapshot);
                     })
                     .findOne();
    }

    static Optional<Row> load(Handle handle, WorkflowName type, WorkflowId id, int generation) {
        return handle.createQuery("SELECT format, history_size, view::text AS view, state::text AS state FROM " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                          " WHERE type_name = :type AND workflow_id = :id AND generation = :generation")
                     .bind("type", type.toString())
                     .bind("id", id.toString())
                     .bind("generation", generation)
                     .map((rs, ctx) -> new Row(rs.getInt("format"), rs.getInt("history_size"), rs.getString("view"), rs.getString("state")))
                     .findOne();
    }

    static void save(Handle handle, WorkflowName type, WorkflowId id, int generation, Encoded encoded) {
        handle.createUpdate("INSERT INTO " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                    " (type_name, workflow_id, generation, format, history_size, view, state)" +
                                    " VALUES (:type, :id, :generation, :format, :size, CAST(:view AS JSONB), CAST(:state AS JSONB))" +
                                    " ON CONFLICT (type_name, workflow_id, generation) DO UPDATE SET format = EXCLUDED.format," +
                                    " history_size = EXCLUDED.history_size, view = EXCLUDED.view, state = EXCLUDED.state")
              .bind("type", type.toString())
              .bind("id", id.toString())
              .bind("generation", generation)
              .bind("format", FORMAT)
              .bind("size", encoded.size())
              .bind("view", encoded.view())
              .bind("state", encoded.state())
              .execute();
    }

    /**
     * Deletes the snapshot rows of the generations before {@code generation} (phase 8): a generation that continued
     * as new is never read again.
     */
    static void deleteBefore(Handle handle, WorkflowName type, WorkflowId id, int generation) {
        handle.createUpdate("DELETE FROM " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                    " WHERE type_name = :type AND workflow_id = :id AND generation < :generation")
              .bind("type", type.toString())
              .bind("id", id.toString())
              .bind("generation", generation)
              .execute();
    }
}
