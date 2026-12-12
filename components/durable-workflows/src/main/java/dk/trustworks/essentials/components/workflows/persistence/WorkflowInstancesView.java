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

import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import org.slf4j.*;

import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The instances view: maintains {@value DurableWorkflowsSchemaContributor#INSTANCES_TABLE} from the history of every
 * registered workflow type. One {@link ViewProjection} per {@code wf_<name>} aggregate type, all under subscriber
 * {@value #SUBSCRIBER}: {@code CONTIGUOUS}, exclusive (one instance of the application runs it, the others stand by)
 * and exactly once, because every page runs in a unit of work of the engine's factory
 * ({@link UnitOfWorkPageTransactions}) that writes the rows and moves the resume point together.
 * <p>
 * For each instance a page touches, the view loads the instance's history up to the newest event of it in the page
 * (never past it, so a row is never ahead of the history it was built from) and writes the {@link WorkflowStatus}
 * derived by {@link HistoryView#toStatus}, the derivation {@code status(...)} uses too. A row is only replaced by a
 * row of the same or a newer generation built from at least as many history entries.
 * <p>
 * Started and stopped by {@link EventLogDurableWorkflows}; disable it with
 * {@link EventLogDurableWorkflows.Builder#setInstancesView(boolean)}.
 */
public final class WorkflowInstancesView implements Lifecycle {
    private static final Logger log = LoggerFactory.getLogger(WorkflowInstancesView.class);

    /** The subscriber name of every workflow type's projection */
    public static final String SUBSCRIBER = "wf-instances-view";

    private final EventLog                                         eventLog;
    private final EventLogHistoryStore                             historyStore;
    private final PageTransactionSource                            transactions;
    private final Map<WorkflowName, ViewProjection>                projections = new ConcurrentHashMap<>();
    private volatile boolean                                       started;

    /**
     * @param transactions the page transactions of the view's projections; {@code null} for
     *                     {@code new UnitOfWorkPageTransactions(unitOfWorkFactory)}
     */
    WorkflowInstancesView(EventLog eventLog, EventLogHistoryStore historyStore, EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory,
                          PageTransactionSource transactions) {
        this.eventLog = requireNonNull(eventLog, "No eventLog provided");
        this.historyStore = requireNonNull(historyStore, "No historyStore provided");
        this.transactions = transactions != null ? transactions
                                                 : new UnitOfWorkPageTransactions(requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided"));
    }

    /**
     * Adds the projection of each workflow type in {@code names} that has none yet (its {@code wf_<name>} aggregate type
     * must be registered with the event store), then starts every projection.
     */
    synchronized void start(Collection<WorkflowName> names) {
        for (var name : names) {
            projections.computeIfAbsent(name, this::projection);
        }
        start();
    }

    private ViewProjection projection(WorkflowName name) {
        return ViewProjection.builder(SUBSCRIBER, EventLogHistoryStore.aggregateType(name).toString())
                             .consistency(ConsistencyMode.CONTIGUOUS)
                             .transactions(transactions)
                             // The page connection, not context.handle(): only UnitOfWorkPageTransactions binds a JDBI handle, and the
                             // Spring starter's page source (SpringPageTransactions) binds none
                             .onPage((events, context) -> applyPage(name, events, context.connection()))
                             .build(eventLog, WorkflowJson.eventSerializer());
    }

    @Override
    public synchronized void start() {
        for (var projection : projections.values()) {
            try {
                projection.start();
            } catch (SQLException e) {
                throw new IllegalStateException("Starting the workflow instances view for " + projection.key() + " failed", e);
            }
        }
        started = true;
        log.info("Started the workflow instances view for {}", projections.keySet());
    }

    @Override
    public synchronized void stop() {
        projections.values().forEach(ViewProjection::stop);
        started = false;
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    /**
     * Rebuilds the view from the start of every workflow type's history: per type, stops the projection, deletes the
     * type's rows and resets its resume point in one transaction, and starts it again if it ran. Call it outside a unit
     * of work.
     *
     * @return true when at least one type had progress to reset
     */
    public synchronized boolean rebuild() {
        var reset = false;
        for (var entry : projections.entrySet()) {
            var typeName = entry.getKey().toString();
            try {
                reset |= entry.getValue().rebuild(connection -> {
                    try (var delete = connection.prepareStatement("DELETE FROM " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE + " WHERE type_name = ?")) {
                        delete.setString(1, typeName);
                        delete.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Rebuilding the workflow instances view for " + typeName + " failed", e);
            }
        }
        return reset;
    }

    /** @return the projection of {@code name}'s history, once the view was started with it */
    public Optional<ViewProjection> projectionOf(WorkflowName name) {
        return Optional.ofNullable(projections.get(name));
    }

    // ------------------------------------------------------------------------------------------------ page

    private void applyPage(WorkflowName name, List<DeliveredEvent> events, Connection connection) throws SQLException {
        var upTo = new LinkedHashMap<String, Long>();
        for (var event : events) {
            upTo.merge(event.aggregateId().toString(), event.eventOrder().longValue(), Math::max);
        }
        for (var entry : upTo.entrySet()) {
            apply(name, entry.getKey(), entry.getValue(), connection);
        }
    }

    private void apply(WorkflowName name, String streamId, long upToEventOrder, Connection connection) throws SQLException {
        var stream = Stream.parse(streamId);
        var history = historyStore.load(name, streamId, upToEventOrder);
        var status = HistoryView.of(history).toStatus(stream.id(), stream.generation());
        if (status.isEmpty()) {
            log.debug("Workflow {}/{} has no WorkflowStarted up to event order {}; no instances row written", name, streamId, upToEventOrder);
            return;
        }
        upsert(connection, name, status.get(), history.size());
    }

    private static void upsert(Connection connection, WorkflowName name, WorkflowStatus status, int historySize) throws SQLException {
        try (var upsert = connection.prepareStatement("INSERT INTO " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE +
                                    " (type_name, workflow_id, version, generation, status, current_step, attempt, last_error, next_timer," +
                                    " started_at, updated_at, business_key, history_size)" +
                                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)" +
                                    " ON CONFLICT (type_name, workflow_id) DO UPDATE SET" +
                                    " version = EXCLUDED.version, generation = EXCLUDED.generation, status = EXCLUDED.status," +
                                    " current_step = EXCLUDED.current_step, attempt = EXCLUDED.attempt, last_error = EXCLUDED.last_error," +
                                    " next_timer = EXCLUDED.next_timer, started_at = EXCLUDED.started_at, updated_at = EXCLUDED.updated_at," +
                                    " business_key = COALESCE(EXCLUDED.business_key, " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE + ".business_key)," +
                                    " history_size = EXCLUDED.history_size" +
                                    " WHERE " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE + ".generation < EXCLUDED.generation" +
                                    " OR (" + DurableWorkflowsSchemaContributor.INSTANCES_TABLE + ".generation = EXCLUDED.generation" +
                                    " AND " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE + ".history_size <= EXCLUDED.history_size)")) {
            upsert.setString(1, name.toString());
            upsert.setString(2, status.id().toString());
            upsert.setInt(3, status.type().version());
            upsert.setInt(4, status.generation());
            upsert.setString(5, status.status().name());
            upsert.setString(6, status.currentStep() == null ? null : status.currentStep().toString());
            upsert.setInt(7, status.attempt());
            upsert.setString(8, status.lastError());
            upsert.setObject(9, utc(status.nextTimer()), Types.TIMESTAMP_WITH_TIMEZONE);
            upsert.setObject(10, utc(status.startedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
            upsert.setObject(11, utc(status.updatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
            upsert.setString(12, status.businessKey());
            upsert.setInt(13, historySize);
            upsert.executeUpdate();
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /**
     * A history stream's aggregate id: generation 0 is {@code <workflowId>}, generation n is {@code <workflowId>~<n>}
     * (decision G3)
     */
    record Stream(WorkflowId id, int generation) {
        static Stream parse(String streamId) {
            requireNonNull(streamId, "No streamId provided");
            var separator = streamId.lastIndexOf('~');
            if (separator > 0 && separator < streamId.length() - 1) {
                var suffix = streamId.substring(separator + 1);
                if (suffix.chars().allMatch(Character::isDigit) && suffix.length() < 10) {
                    return new Stream(WorkflowId.of(streamId.substring(0, separator)), Integer.parseInt(suffix));
                }
            }
            return new Stream(WorkflowId.of(streamId), 0);
        }
    }
}
