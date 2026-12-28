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
import dk.trustworks.essentials.components.workflows.engine.*;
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
 * For each instance a page touches, the view builds the instance's {@link HistoryView} up to the newest event of it in
 * the page (never past it, so a row is never ahead of the history it was built from) and writes the
 * {@link WorkflowStatus} derived by {@link HistoryView#toStatus}, the derivation {@code status(...)} uses too. The view is
 * folded from the page's own events onto a cached one where it can and read from the history otherwise
 * ({@link InstanceViewFold}); all rows of a page go in one batched upsert. A row is only replaced by a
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
    private final Map<WorkflowName, InstanceViewFold>              folds       = new ConcurrentHashMap<>();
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
                             .errors(pageSettings(eventLog.settings()))
                             .transactions(transactions)
                             // The page connection, not context.handle(): only UnitOfWorkPageTransactions binds a JDBI handle, and the
                             // Spring starter's page source (SpringPageTransactions) binds none
                             .onPage((events, context) -> applyPage(name, events, context.connection()))
                             .build(eventLog, WorkflowJson.eventSerializer());
    }

    /**
     * The event log's error settings with pages of a whole catch-up read: when the view falls more than an inbox behind,
     * the subscription detaches and catches up in reads of {@link EventLogSettings#catchUpPageSize()} events, and pages of
     * the engine-wide {@link EventLogSettings#pageSize()} would apply each read in several transactions. A page's fixed
     * cost (its transaction, the resume point, one batched upsert) then caps how fast the view catches up, below the rate
     * the engine writes histories at under a burst of starts, so the lag grew for as long as the burst lasted (phase 11
     * gate: ~3 s after 200 000 starts). Attached and keeping up, pages stay as small as the batches the reader hands over.
     */
    static ErrorSettings pageSettings(EventLogSettings settings) {
        var defaults = ErrorSettings.defaults(settings);
        var pageSize = Math.min(Math.max(defaults.pageSize(), settings.catchUpPageSize()), ErrorSettings.MAX_PAGE_SIZE);
        return new ErrorSettings(defaults.retryAttempts(), defaults.backoffStart(), defaults.backoffMax(), pageSize,
                                 defaults.parkedRetryInitial(), defaults.parkedRetryMax());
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
     * of work. It also brings back the rows {@link DurableWorkflows#purgeStopped} deleted, because the purge keeps the
     * history they are built from.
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
                foldOf(entry.getKey()).clear();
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

    private static final String UPSERT = "INSERT INTO " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE +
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
                                         " AND " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE + ".history_size <= EXCLUDED.history_size)";

    /**
     * One page in O(1) round trips for the streams whose views are cached (phase 11, Q1.1): the {@link InstanceViewFold}
     * folds the page's events onto the cached views and reads a stream's history only when it cannot, then every row is
     * written by one batched upsert. The rows are written in the order the streams first appear in the page, as before.
     */
    private void applyPage(WorkflowName name, List<DeliveredEvent> events, Connection connection) throws SQLException {
        var pageEvents = new ArrayList<InstanceViewFold.PageEvent>(events.size());
        for (var event : events) {
            pageEvents.add(new InstanceViewFold.PageEvent(event.aggregateId().toString(), event.eventOrder().longValue(), historyEvent(event)));
        }
        var folded = foldOf(name).fold(pageEvents, (streamId, upToEventOrder) -> historyStore.load(name, streamId, upToEventOrder));
        try (var upsert = connection.prepareStatement(UPSERT)) {
            // the workflow ids in the current batch: two generations of one instance in a page (a continueAsNew) go in two
            // batches, so a driver that rewrites a batch into one multi-row INSERT (pgjdbc's reWriteBatchedInserts) never
            // makes ON CONFLICT DO UPDATE touch one row twice
            var batched = new HashSet<WorkflowId>();
            for (var entry : folded) {
                var stream = Stream.parse(entry.streamId());
                var status = entry.view().toStatus(stream.id(), stream.generation());
                if (status.isEmpty()) {
                    log.debug("Workflow {}/{} has no WorkflowStarted up to history size {}; no instances row written", name, entry.streamId(), entry.view().size());
                    continue;
                }
                if (!batched.add(status.get().id())) {
                    upsert.executeBatch();
                    batched.clear();
                    batched.add(status.get().id());
                }
                bind(upsert, name, status.get(), entry.view().size());
                upsert.addBatch();
            }
            if (!batched.isEmpty()) {
                upsert.executeBatch();
            }
        }
    }

    /** A delivered event's history record: the event log hands a payload stored under an event name over as its JSON */
    private static HistoryEvent historyEvent(DeliveredEvent event) {
        if (event.payload() instanceof HistoryEvent record) {
            return record;
        }
        var name = event.eventType().getEventName()
                        .orElseThrow(() -> new IllegalStateException("Event " + event.eventId() + " of " + event.aggregateType() + "/" + event.aggregateId() +
                                                                     " is not a workflow history record"));
        if (!(event.payload() instanceof String json)) {
            throw new IllegalStateException("Event " + event.eventId() + " of " + event.aggregateType() + "/" + event.aggregateId() + " has no JSON payload");
        }
        return HistoryEventSerializer.deserialize(name, json);
    }

    private InstanceViewFold foldOf(WorkflowName name) {
        return folds.computeIfAbsent(name, n -> new InstanceViewFold());
    }

    private static void bind(PreparedStatement upsert, WorkflowName name, WorkflowStatus status, int historySize) throws SQLException {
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
