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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWorkException;
import dk.trustworks.essentials.components.workflows.*;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.*;


import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.components.workflows.persistence.DurableWorkflowsSchemaContributor.INSTANCES_TABLE;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Lists and counts of workflow instances, read from the instances view ({@value DurableWorkflowsSchemaContributor#INSTANCES_TABLE},
 * maintained by {@link WorkflowInstancesView}) in the caller's unit of work or a new one. The view follows the history
 * asynchronously, so a row can lag the caller's own writes; {@link DurableWorkflows#status(WorkflowName, WorkflowId)}
 * reads the history and never does.
 * <p>
 * {@link WorkflowInstanceStatus#VERSION_MISSING} is never stored: every query overlays it at read time. A row that
 * has not stopped and whose {@code (type, version)} is not registered in this engine's {@link WorkflowRegistry}
 * reports {@code VERSION_MISSING} in place of its stored status, in results, in filters and in counts.
 */
public final class DurableWorkflowsQueries {
    /**
     * The statuses of an instance that has not stopped: it can still transition, and its version's definition is still
     * needed (the per-version counts of {@link #countRunningPerVersion()})
     */
    public static final Set<WorkflowInstanceStatus> NOT_STOPPED = Collections.unmodifiableSet(EnumSet.of(WorkflowInstanceStatus.RUNNING,
                                                                                                        WorkflowInstanceStatus.WAITING_TIMER,
                                                                                                        WorkflowInstanceStatus.WAITING_SIGNAL,
                                                                                                        WorkflowInstanceStatus.CANCELLING,
                                                                                                        WorkflowInstanceStatus.VERSION_MISSING));

    /** The stored statuses the overlay can replace: {@link #NOT_STOPPED} without VERSION_MISSING, which is never stored */
    private static final String OVERLAID = String.join(", ", NOT_STOPPED.stream().filter(s -> s != WorkflowInstanceStatus.VERSION_MISSING)
                                                                    .map(s -> "'" + s.name() + "'").sorted().toList());

    private final EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory;
    private final WorkflowRegistry                                   registry;

    /**
     * @param registry the registry whose types and versions count as present; a row of any other that has not stopped
     *                 reports {@link WorkflowInstanceStatus#VERSION_MISSING}
     */
    public DurableWorkflowsQueries(EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory, WorkflowRegistry registry) {
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        this.registry = requireNonNull(registry, "No registry provided");
    }

    /**
     * The registered {@code (type, version)} pairs as {@code <name>:<version>}; unambiguous because the version, last,
     * is a number
     */
    private List<String> registered() {
        return registry.types().stream().map(type -> type.name() + ":" + type.version()).distinct().sorted().toList();
    }

    /** The status a row reports: its stored one, or VERSION_MISSING by the overlay; bind {@code registered} with {@link #bindRegistered} */
    private String statusExpression() {
        var notRegistered = registered().isEmpty() ? "TRUE" : "(type_name || ':' || version) NOT IN (<registered>)";
        return "(CASE WHEN status IN (" + OVERLAID + ") AND " + notRegistered + " THEN '" + WorkflowInstanceStatus.VERSION_MISSING.name() +
               "' ELSE status END)";
    }

    private <T extends SqlStatement<T>> T bindRegistered(T statement) {
        var registered = registered();
        return registered.isEmpty() ? statement : statement.bindList("registered", registered);
    }

    private String columns() {
        return "type_name, workflow_id, version, generation, " + statusExpression() + " AS status, current_step, attempt, last_error, next_timer," +
               " started_at, updated_at, business_key";
    }

    /**
     * @return the instance's row in the view; empty when the view has no row for it (yet), or no longer
     * because {@link DurableWorkflows#purgeStopped} deleted it
     */
    public Optional<WorkflowStatus> find(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        return read(handle -> bindRegistered(handle.createQuery("SELECT " + columns() + " FROM " + INSTANCES_TABLE + " WHERE type_name = :type AND workflow_id = :id"))
                                    .bind("type", type.toString())
                                    .bind("id", id.toString())
                                    .map(DurableWorkflowsQueries::row)
                                    .findOne());
    }

    /**
     * @return the instances matching {@code filter}, newest update first (ties by type and id), one page of it
     */
    public List<WorkflowStatus> list(WorkflowInstanceFilter filter) {
        requireNonNull(filter, "No filter provided");
        return read(handle -> {
            var query = handle.createQuery("SELECT " + columns() + " FROM " + INSTANCES_TABLE + where(filter) +
                                           " ORDER BY updated_at DESC, type_name, workflow_id LIMIT :limit OFFSET :offset");
            bind(query, filter);
            bindRegistered(query);
            return query.bind("limit", filter.limit())
                        .bind("offset", filter.offset())
                        .map(DurableWorkflowsQueries::row)
                        .list();
        });
    }

    /**
     * One statement, not pages of {@link #list}: that order follows {@code updated_at}, so an instance updated between
     * two page reads would be missed and another read twice.
     * <p>
     * Compares the stored status, as {@link #countRunningPerVersion()} does: {@link #NOT_STOPPED} holds every status the
     * VERSION_MISSING overlay replaces and VERSION_MISSING itself, so the overlay would select the same rows.
     *
     * @return the id of every instance the view lists as running {@code type} and not stopped ({@link #NOT_STOPPED}),
     * each once, ordered by id
     */
    List<WorkflowId> notStoppedIds(WorkflowType type) {
        requireNonNull(type, "No type provided");
        return read(handle -> handle.createQuery("SELECT workflow_id FROM " + INSTANCES_TABLE +
                                                 " WHERE type_name = :type AND version = :version AND status IN (<statuses>) ORDER BY workflow_id")
                                    .bind("type", type.name().toString())
                                    .bind("version", type.version())
                                    .bindList("statuses", NOT_STOPPED.stream().map(Enum::name).toList())
                                    .map((rs, context) -> WorkflowId.of(rs.getString("workflow_id")))
                                    .list());
    }

    /**
     * @return the number of instances matching {@code filter} (its page is ignored)
     */
    public long count(WorkflowInstanceFilter filter) {
        requireNonNull(filter, "No filter provided");
        return read(handle -> {
            var query = handle.createQuery("SELECT COUNT(*) FROM " + INSTANCES_TABLE + where(filter));
            bind(query, filter);
            if (!filter.statuses().isEmpty()) {
                bindRegistered(query);
            }
            return query.mapTo(Long.class).one();
        });
    }

    /**
     * @return per workflow type and version, the number of instances that have not stopped ({@link #NOT_STOPPED});
     * a version with none is absent. Rows that report {@link WorkflowInstanceStatus#VERSION_MISSING} are counted
     * under their version: those are the instances that need a version this engine lacks
     */
    public Map<WorkflowType, Long> countRunningPerVersion() {
        return read(handle -> handle.createQuery("SELECT type_name, version, COUNT(*) AS instances FROM " + INSTANCES_TABLE +
                                                 " WHERE status IN (<statuses>) GROUP BY type_name, version ORDER BY type_name, version")
                                    .bindList("statuses", NOT_STOPPED.stream().map(Enum::name).toList())
                                    .reduceRows(new LinkedHashMap<WorkflowType, Long>(), (map, row) -> {
                                        map.put(WorkflowType.of(row.getColumn("type_name", String.class), row.getColumn("version", Integer.class)),
                                                row.getColumn("instances", Long.class));
                                        return map;
                                    }));
    }

    /**
     * @return {@link #countRunningPerVersion()} for one workflow type: per version, the number of instances that have
     * not stopped
     */
    public Map<Integer, Long> countRunningPerVersion(WorkflowName type) {
        requireNonNull(type, "No type provided");
        var counts = new TreeMap<Integer, Long>();
        countRunningPerVersion().forEach((workflowType, count) -> {
            if (workflowType.name().equals(type)) {
                counts.put(workflowType.version(), count);
            }
        });
        return counts;
    }

    /**
     * @return per workflow type and version, the number of instances in each status (with the VERSION_MISSING
     * overlay); a status with none is absent
     */
    public Map<WorkflowType, Map<WorkflowInstanceStatus, Long>> countPerVersionAndStatus() {
        return read(handle -> bindRegistered(handle.createQuery("SELECT type_name, version, " + statusExpression() + " AS status, COUNT(*) AS instances FROM " +
                                                                INSTANCES_TABLE + " GROUP BY 1, 2, 3 ORDER BY 1, 2, 3"))
                                    .reduceRows(new LinkedHashMap<WorkflowType, Map<WorkflowInstanceStatus, Long>>(), (map, row) -> {
                                        map.computeIfAbsent(WorkflowType.of(row.getColumn("type_name", String.class), row.getColumn("version", Integer.class)),
                                                            k -> new EnumMap<>(WorkflowInstanceStatus.class))
                                           .put(WorkflowInstanceStatus.valueOf(row.getColumn("status", String.class)), row.getColumn("instances", Long.class));
                                        return map;
                                    }));
    }

    private String where(WorkflowInstanceFilter filter) {
        var conditions = new ArrayList<String>();
        if (filter.type() != null) {
            conditions.add("type_name = :type");
        }
        if (filter.version() != null) {
            conditions.add("version = :version");
        }
        if (!filter.statuses().isEmpty()) {
            conditions.add(statusExpression() + " IN (<statuses>)");
        }
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    private static void bind(Query query, WorkflowInstanceFilter filter) {
        if (filter.type() != null) {
            query.bind("type", filter.type().toString());
        }
        if (filter.version() != null) {
            query.bind("version", filter.version().intValue());
        }
        if (!filter.statuses().isEmpty()) {
            query.bindList("statuses", filter.statuses().stream().map(Enum::name).sorted().toList());
        }
    }

    private static WorkflowStatus row(ResultSet rs, StatementContext context) throws SQLException {
        var step = rs.getString("current_step");
        return new WorkflowStatus(WorkflowType.of(rs.getString("type_name"), rs.getInt("version")),
                                  WorkflowId.of(rs.getString("workflow_id")),
                                  rs.getInt("generation"),
                                  WorkflowInstanceStatus.valueOf(rs.getString("status")),
                                  step == null ? null : StepId.of(step),
                                  rs.getInt("attempt"),
                                  rs.getString("last_error"),
                                  instant(rs, "next_timer"),
                                  instant(rs, "started_at"),
                                  instant(rs, "updated_at"),
                                  rs.getString("business_key"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private <R> R read(Function<Handle, R> query) {
        var current = unitOfWorkFactory.getCurrentUnitOfWork();
        if (current.isPresent()) {
            return query.apply(current.get().handle());
        }
        try {
            return unitOfWorkFactory.withUnitOfWork(uow -> query.apply(uow.handle()));
        } catch (UnitOfWorkException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }
}
