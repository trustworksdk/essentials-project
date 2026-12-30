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
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import org.jdbi.v3.core.statement.*;
import org.junit.jupiter.api.*;

import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static dk.trustworks.essentials.components.workflows.WorkflowInstanceStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * The instances view ({@code wf_instances}) follows each instance's history, is never ahead of it, rebuilds from
 * scratch, and answers the list and per-version count queries.
 */
class WorkflowInstancesViewIT extends AbstractWorkflowIT {
    private static final WorkflowName NAME = TestFlow.NAME;

    private EventLogDurableWorkflows engine;

    @BeforeEach
    void startEngine() {
        TestFlow.StepAActivity.attempts.clear();
        engine = startWorkflows(TestFlow.registry());
    }

    private WorkflowStatus awaitRow(WorkflowId id, WorkflowInstanceStatus status) {
        try {
            await().atMost(Duration.ofSeconds(20))
                   .until(() -> engine.queries().find(NAME, id).map(WorkflowStatus::status).orElse(null) == status);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError("View row of " + id + " did not reach " + status + ": " + engine.queries().find(NAME, id) +
                                     "\nhistory: " + history(NAME, id), e);
        }
        return engine.queries().find(NAME, id).orElseThrow();
    }

    /** The view row and the history it says it was built from, read in one transaction */
    private record Snapshot(WorkflowStatus row, int historySize, List<dk.trustworks.essentials.components.workflows.engine.HistoryEvent> history) {
    }

    private Optional<Snapshot> snapshot(WorkflowId id) {
        // Each statement sees the newest commit: read the size before and after the row, and retry until they agree, so
        // the row is the one built from that size. The history is read last, so it is never shorter than the row's
        while (true) {
            var snapshot = unitOfWorkFactory.withUnitOfWork(uow -> {
                var before = historySize(uow.handle(), id);
                var row = engine.queries().find(NAME, id);
                var after = historySize(uow.handle(), id);
                if (row.isEmpty() || before.isEmpty() || !before.equals(after)) {
                    return row.isEmpty() ? Optional.<Optional<Snapshot>>of(Optional.empty()) : Optional.<Optional<Snapshot>>empty();
                }
                return Optional.of(Optional.of(new Snapshot(row.get(), before.get(), workflows.historyStore().load(NAME, id))));
            });
            if (snapshot.isPresent()) {
                return snapshot.get();
            }
        }
    }

    private static Optional<Integer> historySize(org.jdbi.v3.core.Handle handle, WorkflowId id) {
        return handle.createQuery("SELECT history_size FROM wf_instances WHERE type_name = :type AND workflow_id = :id")
                     .bind("type", NAME.toString()).bind("id", id.toString()).mapTo(Integer.class).findOne();
    }

    /** The row is exactly the status derived from the first {@code history_size} entries, never more than exist */
    private static void assertNotAhead(Snapshot snapshot) {
        assertThat(snapshot.historySize()).isLessThanOrEqualTo(snapshot.history().size());
        var prefix = snapshot.history().subList(0, snapshot.historySize());
        var derived = HistoryView.of(prefix).toStatus(snapshot.row().id(), 0).orElseThrow();
        assertThat(snapshot.row()).isEqualTo(roundedToMicros(derived));
    }

    /** PostgreSQL keeps microseconds, rounded */
    private static WorkflowStatus roundedToMicros(WorkflowStatus s) {
        return new WorkflowStatus(s.type(), s.id(), s.generation(), s.status(), s.currentStep(), s.attempt(), s.lastError(), micros(s.nextTimer()),
                                  micros(s.startedAt()), micros(s.updatedAt()), s.businessKey());
    }

    private static Instant micros(Instant instant) {
        if (instant == null) {
            return null;
        }
        return instant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusNanos((instant.getNano() + 500L) / 1000 * 1000);
    }

    private void assertRowMatchesHistory(WorkflowId id) {
        var snapshot = snapshot(id).orElseThrow();
        assertThat(snapshot.historySize()).isEqualTo(snapshot.history().size());
        assertNotAhead(snapshot);
        assertThat(snapshot.row()).isEqualTo(roundedToMicros(workflows.status(NAME, id).orElseThrow()));
    }

    @Test
    void the_view_follows_a_signal_wait_and_the_signal_through_to_completion() {
        var id = WorkflowId.of("signalled");
        engine.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, true, null));

        var waiting = awaitRow(id, WAITING_SIGNAL);
        assertThat(waiting.type()).isEqualTo(new TestFlow().type());
        assertThat(waiting.generation()).isZero();
        assertThat((Object) waiting.currentStep()).isNull();
        assertThat(waiting.startedAt()).isNotNull();
        assertRowMatchesHistory(id);

        engine.signal(NAME, id, new TestFlow.Go("test"));

        var completed = awaitRow(id, COMPLETED);
        assertThat(completed.updatedAt()).isAfterOrEqualTo(waiting.updatedAt());
        assertRowMatchesHistory(id);
    }

    @Test
    void the_view_follows_a_pending_timer() {
        var id = WorkflowId.of("timed");
        engine.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, false, Duration.ofHours(1)));

        var waiting = awaitRow(id, WAITING_TIMER);
        assertThat(waiting.nextTimer()).isAfter(Instant.now().plus(Duration.ofMinutes(59)));
        assertRowMatchesHistory(id);
    }

    @Test
    void the_view_follows_a_scheduled_step_and_its_retries_until_the_instance_is_terminated() {
        var id = WorkflowId.of("retrying");
        engine.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 1_000, 1_000, false, false, null));

        await().atMost(Duration.ofSeconds(20))
               .until(() -> engine.queries().find(NAME, id).filter(row -> row.status() == RUNNING && row.attempt() >= 3).isPresent());
        var running = engine.queries().find(NAME, id).orElseThrow();
        assertThat((Object) running.currentStep()).isEqualTo(StepId.of("a"));
        assertThat(running.lastError()).contains("planned failure");

        engine.terminate(NAME, id, "operator");

        var terminated = awaitRow(id, TERMINATED);
        assertThat(terminated.lastError()).contains("planned failure");
        assertRowMatchesHistory(id);
    }

    @Test
    void the_view_follows_a_failed_step_and_a_cancel() {
        var failing = WorkflowId.of("failing");
        engine.start(TestFlow.class, failing, new TestFlow.Input(failing.toString(), 5, 3, true, false, null));
        var failed = awaitRow(failing, FAILED);
        assertThat(failed.lastError()).contains("step a failed");
        assertRowMatchesHistory(failing);

        var cancelled = WorkflowId.of("cancelled");
        engine.start(TestFlow.class, cancelled, new TestFlow.Input(cancelled.toString(), 0, 3, false, true, null));
        awaitRow(cancelled, WAITING_SIGNAL);
        engine.cancel(NAME, cancelled, "no longer wanted");
        assertThat(awaitRow(cancelled, FAILED).lastError()).isEqualTo("cancelled: no longer wanted");
        assertRowMatchesHistory(cancelled);
    }

    @Test
    void the_view_is_never_ahead_of_the_history_it_was_built_from() throws Exception {
        var ids = new ArrayList<WorkflowId>();
        for (var i = 0; i < 6; i++) {
            ids.add(WorkflowId.of("contiguous-" + i));
        }
        var done = new AtomicBoolean();
        var violations = new ConcurrentLinkedQueue<Throwable>();
        var observed = new CountDownLatch(20);
        var observer = Executors.newSingleThreadExecutor();
        observer.submit(() -> {
            while (!done.get()) {
                for (var id : ids) {
                    try {
                        snapshot(id).ifPresent(snapshot -> {
                            assertNotAhead(snapshot);
                            observed.countDown();
                        });
                    } catch (Throwable e) {
                        violations.add(e);
                    }
                }
            }
        });
        try {
            for (var id : ids) {
                engine.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 2, 5, false, false, null));
            }
            for (var id : ids) {
                awaitRow(id, COMPLETED);
            }
            assertThat(observed.await(20, TimeUnit.SECONDS)).isTrue();
        } finally {
            done.set(true);
            observer.shutdown();
            assertThat(observer.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(violations).isEmpty();
        ids.forEach(this::assertRowMatchesHistory);
    }

    @Test
    void the_view_catches_up_in_pages_of_a_whole_catch_up_read() {
        var settings = eventLog.settings();
        assertThat(settings.catchUpPageSize()).isGreaterThan(settings.pageSize());
        var errors = engine.instancesView().orElseThrow().projectionOf(NAME).orElseThrow().definition().errors().orElseThrow();
        assertThat(errors.pageSize()).isEqualTo(settings.catchUpPageSize());
        assertThat(errors.retryAttempts()).isEqualTo(settings.retryAttempts());
        assertThat(errors.parkedRetryMax()).isEqualTo(settings.parkedRetryMax());
        // never smaller than the engine-wide page size
        var largePages = settings.withPageSize(settings.catchUpPageSize() * 2);
        assertThat(WorkflowInstancesView.pageSettings(largePages).pageSize()).isEqualTo(settings.catchUpPageSize() * 2);
    }

    @Test
    void the_view_rebuilds_from_scratch() {
        var waiting = WorkflowId.of("rebuild-waiting");
        var completed = WorkflowId.of("rebuild-completed");
        engine.start(TestFlow.class, waiting, new TestFlow.Input(waiting.toString(), 0, 3, false, true, null));
        engine.start(TestFlow.class, completed, TestFlow.Input.steps(completed.toString()));
        awaitRow(waiting, WAITING_SIGNAL);
        awaitRow(completed, COMPLETED);
        var before = engine.queries().list(WorkflowInstanceFilter.all());
        jdbi.useHandle(h -> h.execute("UPDATE wf_instances SET status = 'DIVERGED', last_error = 'corrupted'"));

        assertThat(engine.instancesView().orElseThrow().rebuild()).isTrue();

        await().atMost(Duration.ofSeconds(20)).until(() -> engine.queries().list(WorkflowInstanceFilter.all()).equals(before));
        assertRowMatchesHistory(waiting);
        assertRowMatchesHistory(completed);
    }

    @Test
    void lists_filter_by_type_status_and_version_and_count_running_instances_per_version() {
        var waiting1 = WorkflowId.of("count-waiting-1");
        var waiting2 = WorkflowId.of("count-waiting-2");
        var completed = WorkflowId.of("count-completed");
        engine.start(TestFlow.class, waiting1, new TestFlow.Input(waiting1.toString(), 0, 3, false, true, null));
        engine.start(TestFlow.class, waiting2, new TestFlow.Input(waiting2.toString(), 0, 3, false, true, null));
        engine.start(TestFlow.class, completed, TestFlow.Input.steps(completed.toString()));
        awaitRow(waiting1, WAITING_SIGNAL);
        awaitRow(waiting2, WAITING_SIGNAL);
        awaitRow(completed, COMPLETED);
        // A row of another version, as an instance of a version 2 would leave it; the view never touches another id
        jdbi.useHandle(h -> h.execute("INSERT INTO wf_instances (type_name, workflow_id, version, generation, status, attempt, started_at, updated_at, history_size)" +
                                      " VALUES ('TestFlow', 'count-v2', 2, 0, 'WAITING_TIMER', 0, now(), now(), 1)"));
        var queries = engine.queries();

        assertThat(queries.countRunningPerVersion()).containsExactly(Map.entry(WorkflowType.of("TestFlow", 1), 2L),
                                                                     Map.entry(WorkflowType.of("TestFlow", 2), 1L));
        assertThat(queries.countRunningPerVersion(NAME)).containsExactly(Map.entry(1, 2L), Map.entry(2, 1L));
        assertThat(queries.countRunningPerVersion(WorkflowName.of("Other"))).isEmpty();
        assertThat(queries.countPerVersionAndStatus().get(WorkflowType.of("TestFlow", 1)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(WAITING_SIGNAL, 2L, COMPLETED, 1L));
        // version 2 is not registered here: its row reports VERSION_MISSING, overlaid at read time, never stored
        assertThat(queries.countPerVersionAndStatus().get(WorkflowType.of("TestFlow", 2))).containsExactlyEntriesOf(Map.of(VERSION_MISSING, 1L));
        assertThat(queries.find(NAME, WorkflowId.of("count-v2")).orElseThrow().status()).isEqualTo(VERSION_MISSING);
        assertThat((Object) jdbi.withHandle(h -> h.createQuery("SELECT status FROM wf_instances WHERE workflow_id = 'count-v2'").mapTo(String.class).one()))
                .isEqualTo((Object) "WAITING_TIMER");

        assertThat(queries.count(WorkflowInstanceFilter.all())).isEqualTo(4);
        assertThat(queries.count(WorkflowInstanceFilter.all().withType(NAME).withVersion(1))).isEqualTo(3);
        assertThat(queries.count(WorkflowInstanceFilter.all().withType(WorkflowType.of("TestFlow", 2)))).isEqualTo(1);
        assertThat(queries.count(WorkflowInstanceFilter.all().withType(WorkflowName.of("Other")))).isZero();
        assertThat(queries.list(WorkflowInstanceFilter.all().withStatuses(WAITING_SIGNAL)).stream().map(WorkflowStatus::id))
                .containsExactlyInAnyOrder(waiting1, waiting2);
        assertThat(queries.list(WorkflowInstanceFilter.all().withStatuses(COMPLETED, WAITING_TIMER)).stream().map(WorkflowStatus::id))
                .containsExactlyInAnyOrder(completed);
        assertThat(queries.list(WorkflowInstanceFilter.all().withStatuses(VERSION_MISSING)).stream().map(WorkflowStatus::id))
                .containsExactly(WorkflowId.of("count-v2"));
        assertThat(queries.count(WorkflowInstanceFilter.all().withStatuses(VERSION_MISSING, WAITING_SIGNAL))).isEqualTo(3);
        assertThat(queries.list(WorkflowInstanceFilter.all().page(1, 2))).hasSize(2);
        assertThat(queries.list(WorkflowInstanceFilter.all().page(3, 2))).hasSize(1);
    }

    /** One row per type, version and stored status; TestFlow version 1 is the only one registered */
    private void insertRowOfEveryStoredStatus() {
        jdbi.useHandle(h -> {
            var insert = h.prepareBatch("INSERT INTO wf_instances (type_name, workflow_id, version, generation, status, attempt, started_at, updated_at, history_size)" +
                                        " VALUES (:type, :id, :version, 0, :status, 0, now(), now() - make_interval(mins => :age), 1)");
            var age = 0;
            for (var type : List.of(WorkflowType.of("TestFlow", 1), WorkflowType.of("TestFlow", 2), WorkflowType.of("Other", 1))) {
                for (var status : EnumSet.complementOf(EnumSet.of(VERSION_MISSING))) {
                    insert.bind("type", type.name().toString()).bind("version", type.version()).bind("status", status.name())
                          .bind("id", type.name() + "-" + type.version() + "-" + status)
                          // two rows in turn share an update time, so the order needs its ties by type and id
                          .bind("age", age * 7 % 24 / 2).add();
                    age++;
                }
            }
            insert.execute();
        });
    }

    @Test
    void every_status_filter_returns_the_rows_that_report_one_of_its_statuses_in_list_order() {
        insertRowOfEveryStoredStatus();
        var queries = engine.queries();
        // no status filter: the reported status of every row, and the list order
        var all = queries.list(WorkflowInstanceFilter.all());
        assertThat(all).hasSize(3 * (WorkflowInstanceStatus.values().length - 1));
        assertThat(all).isSortedAccordingTo(Comparator.comparing(WorkflowStatus::updatedAt).reversed()
                                                      .thenComparing(row -> row.type().name().toString()).thenComparing(row -> row.id().toString()));
        assertThat(all).allSatisfy(row -> assertThat(row.status() == VERSION_MISSING)
                .isEqualTo(!row.type().equals(WorkflowType.of("TestFlow", 1)) && DurableWorkflowsQueries.NOT_STOPPED.contains(WorkflowInstanceStatus.valueOf(row.id().toString().split("-")[2]))));

        var statuses = WorkflowInstanceStatus.values();
        unitOfWorkFactory.usingUnitOfWork(() -> {
            for (var mask = 1; mask < 1 << statuses.length; mask++) {
                var wanted = EnumSet.noneOf(WorkflowInstanceStatus.class);
                for (var status : statuses) {
                    if ((mask & 1 << status.ordinal()) != 0) {
                        wanted.add(status);
                    }
                }
                var filter = WorkflowInstanceFilter.all().withStatuses(wanted);
                var expected = all.stream().filter(row -> wanted.contains(row.status())).toList();
                assertThat(queries.list(filter)).as("%s", wanted).isEqualTo(expected);
                assertThat(queries.count(filter)).as("%s", wanted).isEqualTo(expected.size());
                assertThat(queries.list(filter.page(1, 2))).as("second page of %s", wanted).isEqualTo(expected.stream().skip(1).limit(2).toList());
                assertThat(queries.list(filter.withType(WorkflowType.of("TestFlow", 2)))).as("TestFlow version 2, %s", wanted)
                                                                                         .isEqualTo(expected.stream().filter(row -> row.type().equals(WorkflowType.of("TestFlow", 2))).toList());
            }
        });
        assertThat(queries.list(WorkflowInstanceFilter.all().withStatuses(FAILED).page(Long.MAX_VALUE, 100))).isEmpty();
    }

    /** The plan of the statement {@code call} runs on the instances table, with the values it was run with */
    private String planOf(Runnable call) {
        return unitOfWorkFactory.withUnitOfWork(uow -> {
            var executed = new ArrayList<String>();
            uow.handle().getConfig(SqlStatements.class).setSqlLogger(new SqlLogger() {
                @Override
                public void logBeforeExecution(StatementContext context) {
                    // the pool's proxy prints as "<proxy> wrapping <the SQL with its values>"
                    executed.add(context.getStatement().toString().replaceFirst("^HikariProxy\\S+ wrapping ", ""));
                }
            });
            call.run();
            uow.handle().getConfig(SqlStatements.class).setSqlLogger(SqlLogger.NOP_SQL_LOGGER);
            try (var statement = uow.handle().getConnection().createStatement(); var plan = statement.executeQuery("EXPLAIN " + executed.getFirst())) {
                var lines = new StringJoiner("\n");
                while (plan.next()) {
                    lines.add(plan.getString(1));
                }
                return lines.toString();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void the_list_its_status_filters_and_the_purge_read_an_index_in_order_instead_of_the_whole_table() {
        jdbi.useHandle(h -> {
            h.execute("INSERT INTO wf_instances (type_name, workflow_id, version, generation, status, attempt, started_at, updated_at, history_size)" +
                      " SELECT CASE WHEN i % 100 = 0 THEN 'TestFlow' ELSE 'Other' END, 'i-' || i, 1, 0," +
                      " CASE WHEN i % 50 = 0 THEN 'FAILED' WHEN i % 50 = 1 THEN 'WAITING_TIMER' ELSE 'COMPLETED' END, 0, now(), now() - make_interval(mins => i), 1" +
                      " FROM generate_series(1, 20000) i");
            h.execute("INSERT INTO wf_instance_heads (type_name, workflow_id, generation) SELECT type_name, workflow_id, 0 FROM wf_instances");
            h.execute("ANALYZE wf_instances, wf_instance_heads");
        });
        var queries = engine.queries();
        var page = WorkflowInstanceFilter.all().page(0, 10);

        assertThat(planOf(() -> queries.list(page))).contains("Backward using wf_instances_updated on wf_instances").doesNotContain("Seq Scan");
        assertThat(planOf(() -> queries.list(page.withType(NAME)))).contains("Backward using wf_instances_type_updated on wf_instances").doesNotContain("Seq Scan");
        for (var statuses : List.of(Set.of(FAILED), Set.of(VERSION_MISSING), DurableWorkflowsQueries.NOT_STOPPED)) {
            assertThat(planOf(() -> queries.list(page.withStatuses(statuses)))).as("%s", statuses)
                                                                               .contains("Backward using wf_instances_status on wf_instances").doesNotContain("Seq Scan");
        }
        // only the registered TestFlow, 1% of the rows, can report WAITING_TIMER, so its own rows are the shorter read
        assertThat(planOf(() -> queries.list(page.withStatuses(WAITING_TIMER)))).contains("Backward using wf_instances_type_updated on wf_instances").doesNotContain("Seq Scan");
        assertThat(planOf(() -> queries.count(page.withStatuses(FAILED)))).contains("Index Cond: (status = 'FAILED'").doesNotContain("Seq Scan");
        // nearly every row is of type Other, so the two indexes in updated_at order serve its purge equally well
        assertThat(planOf(() -> engine.purgeStopped(WorkflowName.of("Other"), Duration.ofDays(1), 10)))
                .containsPattern("Index Scan using wf_instances_(type_)?updated on wf_instances").doesNotContain("Seq Scan on wf_instance");
    }

    @Test
    void a_stopped_row_of_an_unregistered_version_keeps_its_status() {
        jdbi.useHandle(h -> h.execute("INSERT INTO wf_instances (type_name, workflow_id, version, generation, status, attempt, started_at, updated_at, history_size)" +
                                      " VALUES ('TestFlow', 'done-v3', 3, 0, 'COMPLETED', 0, now(), now(), 3)"));

        assertThat(engine.queries().find(NAME, WorkflowId.of("done-v3")).orElseThrow().status()).isEqualTo(COMPLETED);
        assertThat(engine.queries().countRunningPerVersion()).doesNotContainKey(WorkflowType.of("TestFlow", 3));
    }

    @Test
    void the_view_records_the_business_key_and_a_repeated_start_must_agree_with_it() {
        var id = WorkflowId.of("keyed");
        var input = new TestFlow.Input(id.toString(), 0, 3, false, true, null);
        engine.start(TestFlow.class, id, input, StartOptions.withBusinessKey("order-42"));

        assertThat(awaitRow(id, WAITING_SIGNAL).businessKey()).isEqualTo("order-42");
        assertThat(engine.status(NAME, id).orElseThrow().businessKey()).isEqualTo("order-42");
        assertRowMatchesHistory(id);
        // idempotent with the same key or none; refused with another
        engine.start(TestFlow.class, id, input, StartOptions.withBusinessKey("order-42"));
        engine.start(TestFlow.class, id, input);
        assertThatThrownBy(() -> engine.start(TestFlow.class, id, input, StartOptions.withBusinessKey("order-43")))
                .hasMessageContaining("business key");
    }

    @Test
    void the_instances_gauge_reflects_the_view_and_the_transitions_are_counted() {
        engine.stop();
        var meterRegistry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        workflows = engine = startWorkflows(TestFlow.registry(), builder -> builder.setMeterRegistry(meterRegistry)
                                                                                  .setInstancesGaugeRefreshInterval(Duration.ofMillis(100)));
        var waiting = WorkflowId.of("gauge-waiting");
        var completed = WorkflowId.of("gauge-completed");
        engine.start(TestFlow.class, waiting, new TestFlow.Input(waiting.toString(), 0, 3, false, true, null));
        engine.start(TestFlow.class, completed, TestFlow.Input.steps(completed.toString()));
        awaitRow(waiting, WAITING_SIGNAL);
        awaitRow(completed, COMPLETED);

        java.util.function.Function<WorkflowInstanceStatus, Double> gauge = status -> {
            var found = meterRegistry.find(MicrometerWorkflowMeters.INSTANCES_METRIC)
                                     .tags(MicrometerWorkflowMeters.TYPE_TAG, "TestFlow", MicrometerWorkflowMeters.VERSION_TAG, "1",
                                           MicrometerWorkflowMeters.STATUS_TAG, status.name())
                                     .gauge();
            return found == null ? null : found.value();
        };
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(gauge.apply(WAITING_SIGNAL)).isEqualTo(1.0);
            assertThat(gauge.apply(COMPLETED)).isEqualTo(1.0);
        });

        engine.signal(NAME, waiting, new TestFlow.Go("test"));
        awaitRow(waiting, COMPLETED);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(gauge.apply(COMPLETED)).isEqualTo(2.0);
            // G74: a registered version reports 0 for a status with no instances, not a missing series
            assertThat(gauge.apply(WAITING_SIGNAL)).isEqualTo(0.0);
        });
        var applied = meterRegistry.find(MicrometerWorkflowMeters.TRANSITIONS_METRIC)
                                   .tags(MicrometerWorkflowMeters.TYPE_TAG, "TestFlow", MicrometerWorkflowMeters.OUTCOME_TAG, MicrometerWorkflowMeters.TRANSITION_APPLIED)
                                   .counter();
        assertThat(applied).isNotNull();
        assertThat(applied.count()).isGreaterThanOrEqualTo(3);
        var attempts = meterRegistry.find(MicrometerWorkflowMeters.ACTIVITY_ATTEMPTS_METRIC)
                                    .tags(MicrometerWorkflowMeters.OUTCOME_TAG, MicrometerWorkflowMeters.ATTEMPT_COMPLETED).counters();
        assertThat(attempts.stream().mapToDouble(io.micrometer.core.instrument.Counter::count).sum()).isGreaterThan(0);
    }

    /** Starts an instance that completes and waits for its row; {@code stoppedDaysAgo} then backdates the row */
    private WorkflowId completedInstance(String name, int stoppedDaysAgo) {
        var id = WorkflowId.of(name);
        engine.start(TestFlow.class, id, TestFlow.Input.steps(name));
        awaitRow(id, COMPLETED);
        jdbi.useHandle(h -> h.execute("UPDATE wf_instances SET updated_at = updated_at - make_interval(days => ?) WHERE workflow_id = ?", stoppedDaysAgo, name));
        return id;
    }

    private void insertSnapshotRow(WorkflowId id) {
        jdbi.useHandle(h -> h.execute("INSERT INTO wf_snapshots (type_name, workflow_id, generation, format, history_size, view, state)" +
                                      " VALUES ('TestFlow', ?, 0, 1, 1, '{}', '{}')", id.toString()));
    }

    private List<String> idsIn(String table) {
        return jdbi.withHandle(h -> h.createQuery("SELECT workflow_id FROM " + table + " ORDER BY workflow_id").mapTo(String.class).list());
    }

    @Test
    void a_purge_deletes_the_rows_of_the_oldest_stopped_instances_up_to_the_callers_age_and_limit() {
        var oldest = completedInstance("purge-10-days", 10);
        var older = completedInstance("purge-5-days", 5);
        var old = completedInstance("purge-3-days", 3);
        var recent = completedInstance("purge-recent", 0);
        var diverged = completedInstance("purge-diverged", 10);
        var waiting = WorkflowId.of("purge-waiting");
        engine.start(TestFlow.class, waiting, new TestFlow.Input(waiting.toString(), 0, 3, false, true, null));
        awaitRow(waiting, WAITING_SIGNAL);
        jdbi.useHandle(h -> {
            h.execute("UPDATE wf_instances SET status = 'DIVERGED' WHERE workflow_id = 'purge-diverged'");
            h.execute("UPDATE wf_instances SET updated_at = updated_at - interval '10 days' WHERE workflow_id = 'purge-waiting'");
        });
        List.of(oldest, recent, waiting).forEach(this::insertSnapshotRow);

        assertThat(engine.purgeStopped(WorkflowName.of("Other"), Duration.ZERO, 10)).isZero();
        assertThat(engine.purgeStopped(NAME, Duration.ofDays(2), 2)).isEqualTo(2);
        assertThat(idsIn("wf_instances")).containsExactlyInAnyOrder(old.toString(), recent.toString(), diverged.toString(), waiting.toString());
        assertThat(engine.purgeStopped(NAME, Duration.ofDays(2), 2)).isEqualTo(1);
        assertThat(engine.purgeStopped(NAME, Duration.ofDays(2), 2)).isZero();

        assertThat(idsIn("wf_instances")).containsExactlyInAnyOrder(recent.toString(), diverged.toString(), waiting.toString());
        assertThat(idsIn("wf_snapshots")).containsExactlyInAnyOrder(recent.toString(), waiting.toString());
        assertThat(idsIn("wf_instance_heads")).contains(oldest.toString(), older.toString(), old.toString());
    }

    @Test
    void a_purged_instance_keeps_its_history_and_its_id_and_a_rebuild_restores_its_row() {
        var id = completedInstance("purge-reused", 0);
        var history = history(NAME, id);

        assertThat(engine.purgeStopped(NAME, Duration.ZERO, 1)).isEqualTo(1);

        assertThat(engine.queries().find(NAME, id)).isEmpty();
        assertThat(engine.status(NAME, id).orElseThrow().status()).isEqualTo(COMPLETED);
        assertThat(engine.start(TestFlow.class, id, TestFlow.Input.steps(id.toString()))).isEqualTo(new TestFlow().type());
        assertThatThrownBy(() -> engine.start(TestFlow.class, id, TestFlow.Input.steps("another"))).hasMessageContaining("different input");
        assertThatThrownBy(() -> engine.signal(NAME, id, new TestFlow.Go("late"))).hasMessageContaining("is COMPLETED");
        assertThat(history(NAME, id)).isEqualTo(history);

        engine.instancesView().orElseThrow().rebuild();
        awaitRow(id, COMPLETED);
    }

    @Test
    void a_purge_skips_an_instance_in_a_transition_and_one_that_continued_as_new_and_rolls_back_with_its_caller() {
        var id = completedInstance("purge-guarded", 0);

        // a transition of the instance holds its head row; the purge runs on a connection of its own and does not wait
        jdbi.useTransaction(transition -> {
            transition.execute("SELECT 1 FROM wf_instance_heads WHERE workflow_id = 'purge-guarded' FOR UPDATE");
            assertThat(engine.purgeStopped(NAME, Duration.ZERO, 10)).isZero();
        });
        // the head row is a generation ahead of the view, as right after a continue
        jdbi.useHandle(h -> h.execute("UPDATE wf_instance_heads SET generation = 1 WHERE workflow_id = 'purge-guarded'"));
        assertThat(engine.purgeStopped(NAME, Duration.ZERO, 10)).isZero();
        jdbi.useHandle(h -> h.execute("UPDATE wf_instance_heads SET generation = 0 WHERE workflow_id = 'purge-guarded'"));
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            assertThat(engine.purgeStopped(NAME, Duration.ZERO, 10)).isEqualTo(1);
            uow.markAsRollbackOnly();
        });

        assertThat(engine.queries().find(NAME, id)).isPresent();
        assertThat(engine.purgeStopped(NAME, Duration.ZERO, 10)).isEqualTo(1);
    }

    @Test
    void a_purge_refuses_a_negative_age_and_a_limit_below_one() {
        assertThatThrownBy(() -> engine.purgeStopped(NAME, Duration.ofSeconds(-1), 1)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("stoppedFor");
        assertThatThrownBy(() -> engine.purgeStopped(NAME, Duration.ZERO, 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxInstances");
    }

    @Test
    void a_disabled_view_is_not_started_and_writes_nothing() {
        engine.stop();
        workflows = engine = startWorkflows(TestFlow.registry(), builder -> builder.setInstancesView(false));
        var id = WorkflowId.of("unseen");
        engine.start(TestFlow.class, id, TestFlow.Input.steps(id.toString()));
        awaitStatus(NAME, id, COMPLETED);

        assertThat(engine.instancesView()).isEmpty();
        assertThat(engine.queries().find(NAME, id)).isEmpty();
    }
}
