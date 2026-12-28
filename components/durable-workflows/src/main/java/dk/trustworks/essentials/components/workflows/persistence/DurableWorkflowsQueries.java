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
    private static final Set<WorkflowInstanceStatus> OVERLAID = Collections.unmodifiableSet(EnumSet.of(WorkflowInstanceStatus.RUNNING,
                                                                                                     WorkflowInstanceStatus.WAITING_TIMER,
                                                                                                     WorkflowInstanceStatus.WAITING_SIGNAL,
                                                                                                     WorkflowInstanceStatus.CANCELLING));

    private static final String NEWEST_FIRST = " ORDER BY updated_at DESC, type_name, workflow_id";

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

    /** The registered types and versions; read once per query, so its SQL and its bindings agree */
    private List<WorkflowType> registered() {
        return List.copyOf(registry.types());
    }

    /**
     * True for a row whose {@code (type, version)} is registered. Compares the plain columns, so PostgreSQL can estimate
     * how many rows match. Bind with {@link #bindRegistered}.
     */
    private static String isRegistered(List<WorkflowType> registered) {
        if (registered.isEmpty()) {
            return "FALSE";
        }
        var pairs = new StringJoiner(", ", "(type_name, version) IN (", ")");
        for (var i = 0; i < registered.size(); i++) {
            pairs.add("(:registeredType" + i + ", :registeredVersion" + i + ")");
        }
        return pairs.toString();
    }

    private static <T extends SqlStatement<T>> T bindRegistered(T statement, List<WorkflowType> registered) {
        for (var i = 0; i < registered.size(); i++) {
            statement.bind("registeredType" + i, registered.get(i).name().toString())
                     .bind("registeredVersion" + i, registered.get(i).version());
        }
        return statement;
    }

    /** {@code statuses} as SQL literals; safe to concatenate, as they are enum names */
    private static String literals(Collection<WorkflowInstanceStatus> statuses) {
        return String.join(", ", statuses.stream().map(status -> "'" + status.name() + "'").sorted().toList());
    }

    /** The status a row reports: its stored one, or VERSION_MISSING by the overlay; bind with {@link #bindRegistered} */
    private static String statusExpression(List<WorkflowType> registered) {
        return "(CASE WHEN status IN (" + literals(OVERLAID) + ") AND NOT (" + isRegistered(registered) + ") THEN '" +
               WorkflowInstanceStatus.VERSION_MISSING.name() + "' ELSE status END)";
    }

    private static String columns(List<WorkflowType> registered) {
        return "type_name, workflow_id, version, generation, " + statusExpression(registered) + " AS status, current_step, attempt, last_error, next_timer," +
               " started_at, updated_at, business_key";
    }

    /**
     * @return the instance's row in the view; empty when the view has no row for it (yet), or no longer
     * because {@link DurableWorkflows#purgeStopped} deleted it
     */
    public Optional<WorkflowStatus> find(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        var registered = registered();
        return read(handle -> bindRegistered(handle.createQuery("SELECT " + columns(registered) + " FROM " + INSTANCES_TABLE +
                                                                " WHERE type_name = :type AND workflow_id = :id"), registered)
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
        var registered = registered();
        return read(handle -> {
            var query = bindRegistered(handle.createQuery("SELECT " + columns(registered) + " FROM " + listed(filter, registered) + NEWEST_FIRST +
                                                          " LIMIT :limit OFFSET :offset"), registered);
            bindTypeAndVersion(query, filter);
            if (!filter.statuses().isEmpty()) {
                query.bind("pageEnd", filter.offset() > Long.MAX_VALUE - filter.limit() ? Long.MAX_VALUE : filter.offset() + filter.limit());
            }
            return query.bind("limit", filter.limit())
                        .bind("offset", filter.offset())
                        .map(DurableWorkflowsQueries::row)
                        .list();
        });
    }

    /**
     * What {@link #list} selects its page from. With a status filter, the newest rows of each stored status are read on
     * their own, up to the end of the page, so each read can follow the (status, updated_at) index in list order. One
     * {@code status IN (...)} over several statuses cannot: PostgreSQL may then walk the whole table by
     * {@code updated_at}, past every newer row of another status.
     */
    private static String listed(WorkflowInstanceFilter filter, List<WorkflowType> registered) {
        if (filter.statuses().isEmpty()) {
            return INSTANCES_TABLE + where(typeAndVersionConditions(filter));
        }
        var conditions = typeAndVersionConditions(filter);
        conditions.add("status = wanted.stored_status");
        overlayCondition(filter.statuses(), registered).ifPresent(conditions::add);
        return "unnest(ARRAY[" + literals(storedStatuses(filter.statuses())) + "]) AS wanted(stored_status)" +
               " CROSS JOIN LATERAL (SELECT * FROM " + INSTANCES_TABLE + where(conditions) + NEWEST_FIRST + " LIMIT :pageEnd) AS newest";
    }

    /**
     * Pages by id, not with {@link #list}: that order follows {@code updated_at}, so an instance updated between two page
     * reads would be missed and another read twice. An instance's id never changes.
     * <p>
     * Compares the stored status, as {@link #countRunningPerVersion()} does: {@link #NOT_STOPPED} holds every status the
     * VERSION_MISSING overlay replaces and VERSION_MISSING itself, so the overlay would select the same rows.
     *
     * @param startAfter only ids after this one are read; {@code null} to start with the first
     * @return the ids of the first {@code maxIds} instances the view lists as running {@code type} and not stopped
     * ({@link #NOT_STOPPED}), ordered by id
     */
    List<WorkflowId> notStoppedIds(WorkflowType type, WorkflowId startAfter, long maxIds) {
        requireNonNull(type, "No type provided");
        return read(handle -> {
            var query = handle.createQuery("SELECT workflow_id FROM " + INSTANCES_TABLE +
                                           " WHERE type_name = :type AND version = :version AND status IN (<statuses>)" +
                                           (startAfter == null ? "" : " AND workflow_id > :startAfter") + " ORDER BY workflow_id LIMIT :maxIds")
                              .bind("type", type.name().toString())
                              .bind("version", type.version())
                              .bindList("statuses", NOT_STOPPED.stream().map(Enum::name).toList())
                              .bind("maxIds", maxIds);
            if (startAfter != null) {
                query.bind("startAfter", startAfter.toString());
            }
            return query.map((rs, context) -> WorkflowId.of(rs.getString("workflow_id"))).list();
        });
    }

    /**
     * @return the number of instances matching {@code filter} (its page is ignored)
     */
    public long count(WorkflowInstanceFilter filter) {
        requireNonNull(filter, "No filter provided");
        var registered = registered();
        var conditions = typeAndVersionConditions(filter);
        var overlay = overlayCondition(filter.statuses(), registered);
        if (!filter.statuses().isEmpty()) {
            conditions.add("status IN (" + literals(storedStatuses(filter.statuses())) + ")");
            overlay.ifPresent(conditions::add);
        }
        return read(handle -> {
            var query = handle.createQuery("SELECT COUNT(*) FROM " + INSTANCES_TABLE + where(conditions));
            bindTypeAndVersion(query, filter);
            if (overlay.isPresent()) {
                bindRegistered(query, registered);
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
        var registered = registered();
        return read(handle -> bindRegistered(handle.createQuery("SELECT type_name, version, " + statusExpression(registered) + " AS status, COUNT(*) AS instances FROM " +
                                                                INSTANCES_TABLE + " GROUP BY 1, 2, 3 ORDER BY 1, 2, 3"), registered)
                                    .reduceRows(new LinkedHashMap<WorkflowType, Map<WorkflowInstanceStatus, Long>>(), (map, row) -> {
                                        map.computeIfAbsent(WorkflowType.of(row.getColumn("type_name", String.class), row.getColumn("version", Integer.class)),
                                                            k -> new EnumMap<>(WorkflowInstanceStatus.class))
                                           .put(WorkflowInstanceStatus.valueOf(row.getColumn("status", String.class)), row.getColumn("instances", Long.class));
                                        return map;
                                    }));
    }

    private static List<String> typeAndVersionConditions(WorkflowInstanceFilter filter) {
        var conditions = new ArrayList<String>();
        if (filter.type() != null) {
            conditions.add("type_name = :type");
        }
        if (filter.version() != null) {
            conditions.add("version = :version");
        }
        return conditions;
    }

    /** The stored statuses a row that reports one of {@code statuses} can have */
    private static Set<WorkflowInstanceStatus> storedStatuses(Set<WorkflowInstanceStatus> statuses) {
        var stored = EnumSet.copyOf(statuses);
        if (stored.remove(WorkflowInstanceStatus.VERSION_MISSING)) {
            stored.addAll(OVERLAID);
        }
        return stored;
    }

    /**
     * What a row with one of the {@link #storedStatuses} of {@code statuses} must also meet to report one of
     * {@code statuses}: a registered version for a status the overlay can replace, an unregistered one for VERSION_MISSING.
     *
     * @return empty when every such row reports one of {@code statuses}
     */
    private static Optional<String> overlayCondition(Set<WorkflowInstanceStatus> statuses, List<WorkflowType> registered) {
        var versionMissing = statuses.contains(WorkflowInstanceStatus.VERSION_MISSING);
        if (versionMissing ? statuses.containsAll(OVERLAID) : Collections.disjoint(statuses, OVERLAID)) {
            return Optional.empty();
        }
        // The requested statuses that match whatever the registration: beside VERSION_MISSING, an overlaid status counts too,
        // as an unregistered row of it reports VERSION_MISSING
        var accepted = EnumSet.copyOf(statuses);
        accepted.remove(WorkflowInstanceStatus.VERSION_MISSING);
        if (!versionMissing) {
            accepted.removeAll(OVERLAID);
        }
        var registration = (versionMissing ? "NOT (" : "(") + isRegistered(registered) + ")";
        return Optional.of(accepted.isEmpty() ? registration : "(status IN (" + literals(accepted) + ") OR " + registration + ")");
    }

    private static String where(List<String> conditions) {
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    private static void bindTypeAndVersion(Query query, WorkflowInstanceFilter filter) {
        if (filter.type() != null) {
            query.bind("type", filter.type().toString());
        }
        if (filter.version() != null) {
            query.bind("version", filter.version().intValue());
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
