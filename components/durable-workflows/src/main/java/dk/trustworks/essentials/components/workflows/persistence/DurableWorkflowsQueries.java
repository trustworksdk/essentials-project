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

    private static final String COLUMNS = "type_name, workflow_id, version, generation, status, current_step, attempt, last_error, next_timer," +
                                          " started_at, updated_at, business_key";

    private final EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory;

    public DurableWorkflowsQueries(EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory) {
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
    }

    /**
     * @return the instance's row in the view; empty when the view has no row for it (yet)
     */
    public Optional<WorkflowStatus> find(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        return read(handle -> handle.createQuery("SELECT " + COLUMNS + " FROM " + INSTANCES_TABLE + " WHERE type_name = :type AND workflow_id = :id")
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
            var query = handle.createQuery("SELECT " + COLUMNS + " FROM " + INSTANCES_TABLE + where(filter) +
                                           " ORDER BY updated_at DESC, type_name, workflow_id LIMIT :limit OFFSET :offset");
            bind(query, filter);
            return query.bind("limit", filter.limit())
                        .bind("offset", filter.offset())
                        .map(DurableWorkflowsQueries::row)
                        .list();
        });
    }

    /**
     * @return the number of instances matching {@code filter} (its page is ignored)
     */
    public long count(WorkflowInstanceFilter filter) {
        requireNonNull(filter, "No filter provided");
        return read(handle -> {
            var query = handle.createQuery("SELECT COUNT(*) FROM " + INSTANCES_TABLE + where(filter));
            bind(query, filter);
            return query.mapTo(Long.class).one();
        });
    }

    /**
     * @return per workflow type and version, the number of instances that have not stopped ({@link #NOT_STOPPED});
     * a version with none is absent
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
     * @return per workflow type and version, the number of instances in each status; a status with none is absent
     */
    public Map<WorkflowType, Map<WorkflowInstanceStatus, Long>> countPerVersionAndStatus() {
        return read(handle -> handle.createQuery("SELECT type_name, version, status, COUNT(*) AS instances FROM " + INSTANCES_TABLE +
                                                 " GROUP BY type_name, version, status ORDER BY type_name, version, status")
                                    .reduceRows(new LinkedHashMap<WorkflowType, Map<WorkflowInstanceStatus, Long>>(), (map, row) -> {
                                        map.computeIfAbsent(WorkflowType.of(row.getColumn("type_name", String.class), row.getColumn("version", Integer.class)),
                                                            k -> new EnumMap<>(WorkflowInstanceStatus.class))
                                           .put(WorkflowInstanceStatus.valueOf(row.getColumn("status", String.class)), row.getColumn("instances", Long.class));
                                        return map;
                                    }));
    }

    private static String where(WorkflowInstanceFilter filter) {
        var conditions = new ArrayList<String>();
        if (filter.type() != null) {
            conditions.add("type_name = :type");
        }
        if (filter.version() != null) {
            conditions.add("version = :version");
        }
        if (!filter.statuses().isEmpty()) {
            conditions.add("status IN (<statuses>)");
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
