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

package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationApp.OpeningBalance;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFileGenerator;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The phase 7 fault gate, first half (C1): E1 on two instances sharing one database, each with its own pool, event
 * log, queues and engine, with one fault per test placed inside a step through {@link ReconciliationFaults}.
 * <ul>
 *     <li>a node crashes in step 2 (parse) after a heartbeat checkpoint: the other node takes the attempt over when its
 *     lease runs out and resumes at the checkpoint, not at line 0</li>
 *     <li>a node crashes in step 4 (preview) inside a rollback-only chunk: the chunk is previewed again</li>
 *     <li>a node crashes in step 7 (apply) inside the transactional apply, before it commits: the chunk is applied once</li>
 *     <li>the database "restarts" in step 7: every session is ended and new connections are refused for a while</li>
 * </ul>
 * A crash is {@link ReconciliationApp#simulateCrash()}: the node's connection requests fail from then on, its server
 * sessions are ended with {@code pg_terminate_backend}, then its pool is closed and its components are stopped only to
 * end their threads. A thread parked at the fault point stays parked until the test ends.
 * <p>
 * Every fault checks the same things: the workflow completes; no chunk is applied twice (account events = opening
 * events + applied commands); a chunk applies whole or not at all and the report lists the applied chunks; every
 * balance in the caught-up view is opening + applied file delta; and the {@code Accounts} event table has no
 * {@code global_order} hole. {@code -Dreconciliation.faults.lines=...} changes the file size (100 000 by default).
 */
@Testcontainers
class ReconciliationFaultGateIT {
    static final int        LINES         = Integer.getInteger("reconciliation.faults.lines", 100_000);
    static final int        ACCOUNTS      = LINES / 10;
    static final int        POOL_SIZE     = 16;
    static final BigDecimal OPENING_CASH  = new BigDecimal("10000.00");
    static final Duration   PARSE_LEASE   = Duration.ofSeconds(3);
    static final Duration   QUEUE_TIMEOUT = Duration.ofSeconds(5);
    static final Duration   OUTAGE        = Duration.ofSeconds(2);

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    final FaultPlan          plan  = new FaultPlan();
    final List<ReconciliationApp> nodes = new ArrayList<>();
    List<String>             refs;

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = adminConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        nodes.add(node("recon-node-a"));
        nodes.add(node("recon-node-b"));
        refs = new ArrayList<>(ACCOUNTS);
        var batch = new ArrayList<OpeningBalance>(1_000);
        for (int i = 0; i < ACCOUNTS; i++) {
            refs.add("REF-" + i);
            batch.add(new OpeningBalance(accountId(i), "REF-" + i, OPENING_CASH));
            if (batch.size() == 1_000) {
                nodes.getFirst().openAccounts(batch);
                batch.clear();
            }
        }
        nodes.getFirst().openAccounts(batch);
    }

    private ReconciliationApp node(String name) throws SQLException {
        return ReconciliationApp.builder(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                                .nodeName(name)
                                .maxPoolSize(POOL_SIZE)
                                .faults(plan.at(name))
                                .parseLeaseDuration(PARSE_LEASE)
                                // a crashed node's claimed messages come back after this; a live node keeps its claims fresh
                                .queues(q -> q.setMessageHandlingTimeout(QUEUE_TIMEOUT).setMaxClaimRefreshDuration(Duration.ofMinutes(2)))
                                .engine(e -> e.setShutdownGracePeriod(Duration.ZERO))
                                .start();
    }

    @AfterEach
    void tearDown() {
        plan.released.countDown();
        nodes.forEach(ReconciliationApp::close);
        nodes.clear();
    }

    @Test
    void a_node_crashing_in_the_parse_step_is_taken_over_from_its_checkpoint() throws Exception {
        plan.arm(Point.PARSE_CHECKPOINT, 2L * ParseFileActivity.BATCH_SIZE);
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file());

        var victim = crashAtTheFaultPoint();
        var survivor = survivor(victim);
        // the checkpoint the crashed attempt left in its lease row
        long checkpoint = survivor.jdbi().withHandle(h -> h.createQuery("SELECT (checkpoint->>'lineOffset')::bigint FROM wf_activity_leases " +
                                                                        "WHERE workflow_id = :wf AND step_id = 'parse'")
                                                           .bind("wf", id.toString()).mapTo(Long.class).one());
        long crashed = System.nanoTime();

        awaitCompleted(survivor, id);
        long completed = System.nanoTime();
        assertThat(checkpoint).as("checkpoint of the crashed attempt").isPositive().isLessThanOrEqualTo(plan.reachedAt.get());
        assertThat(plan.parseStarts).as("parse attempts (node, from line)")
                                    .containsExactly(new ParseStart(victim.nodeName(), 0), new ParseStart(survivor.nodeName(), checkpoint));
        assertImportedExactlyOnce(survivor, id);
        report("parse", victim, started, crashed, completed, "checkpoint " + checkpoint + ", taken over at line " + List.copyOf(plan.parseStarts).getLast().fromLine());
    }

    @Test
    void a_node_crashing_inside_a_rollback_only_preview_has_the_chunk_previewed_again() throws Exception {
        plan.arm(Point.PREVIEW, 0);
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file());

        var victim = crashAtTheFaultPoint();
        var survivor = survivor(victim);
        long crashed = System.nanoTime();

        awaitCompleted(survivor, id);
        long completed = System.nanoTime();
        long chunk = plan.reachedAt.get();
        assertThat(plan.hits(survivor.nodeName(), Point.PREVIEW)).as("chunks the survivor previewed").contains(chunk);
        // each chunk's preview completed once: the crashed dry run recorded nothing
        var previews = history(survivor, id).stream()
                                            .filter(e -> e instanceof HistoryEvent.ActivityCompleted c && c.step().toString().startsWith("preview") &&
                                                         !c.step().toString().contains("drift"))
                                            .map(e -> ((HistoryEvent.ActivityCompleted) e).step().toString()).toList();
        assertThat(previews).isNotEmpty().doesNotHaveDuplicates();
        assertImportedExactlyOnce(survivor, id);
        report("preview", victim, started, crashed, completed, "chunk " + chunk);
    }

    @Test
    void a_node_crashing_inside_a_transactional_apply_before_it_commits_applies_the_chunk_once() throws Exception {
        plan.arm(Point.APPLY, 0);
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file());

        var victim = crashAtTheFaultPoint();
        var survivor = survivor(victim);
        long crashed = System.nanoTime();

        awaitCompleted(survivor, id);
        long completed = System.nanoTime();
        long chunk = plan.reachedAt.get();
        assertThat(plan.hits(survivor.nodeName(), Point.APPLY)).as("chunks the survivor applied").contains(chunk);
        assertImportedExactlyOnce(survivor, id);
        report("apply", victim, started, crashed, completed, "chunk " + chunk);
    }

    @Test
    void a_database_restart_inside_a_transactional_apply_loses_nothing_and_applies_nothing_twice() throws Exception {
        plan.arm(Point.APPLY, 0);
        plan.crash = false;
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file());

        assertThat(plan.reached.await(2, TimeUnit.MINUTES)).as("the fault point was reached").isTrue();
        // A restart as the clients see it: every session ends (open transactions roll back) and no new session is
        // accepted until the server is back
        var database = postgres.getDatabaseName();
        // from the maintenance database: a database cannot refuse connections to itself
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl().replace("/" + database, "/postgres"), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE \"" + database + "\" WITH ALLOW_CONNECTIONS false");
            try (var rs = statement.executeQuery("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity " +
                                                 "WHERE datname = '" + database + "'")) {
                rs.next();
                plan.note = rs.getLong(1) + " sessions ended";
            }
            // the outage's length is the fault itself, not a wait for a result
            Thread.sleep(OUTAGE.toMillis());
            statement.execute("ALTER DATABASE \"" + database + "\" WITH ALLOW_CONNECTIONS true");
        }
        long restarted = System.nanoTime();
        // the parked apply goes on, on a connection that is gone
        plan.released.countDown();

        var node = nodes.getFirst();
        awaitCompleted(node, id);
        long completed = System.nanoTime();
        assertImportedExactlyOnce(node, id);
        System.out.printf("Fault gate [database restart in apply]: chunk %d parked on %s, %s, outage %d ms; restart at %d ms, completed at %d ms; %s%n",
                          plan.reachedAt.get(), plan.victim.get(), plan.note, OUTAGE.toMillis(),
                          Duration.ofNanos(restarted - started).toMillis(), Duration.ofNanos(completed - started).toMillis(), plan.summary);
    }

    // ------------------------------------------------------------------------------------------------------------

    private byte[] file() {
        return new ReconciliationFileGenerator(2026).generate(LINES, refs, 0.0);
    }

    private ReconciliationApp crashAtTheFaultPoint() throws InterruptedException {
        assertThat(plan.reached.await(2, TimeUnit.MINUTES)).as("the fault point was reached").isTrue();
        var victim = nodes.stream().filter(n -> n.nodeName().equals(plan.victim.get())).findFirst().orElseThrow();
        victim.simulateCrash();
        return victim;
    }

    private ReconciliationApp survivor(ReconciliationApp victim) {
        return nodes.stream().filter(n -> n != victim).findFirst().orElseThrow();
    }

    private static void awaitCompleted(ReconciliationApp node, WorkflowId id) {
        await().atMost(Duration.ofMinutes(3))
               .pollInterval(Duration.ofMillis(250))
               .until(() -> node.status(id).map(WorkflowStatus::status).orElse(null),
                      s -> s == WorkflowInstanceStatus.COMPLETED || s == WorkflowInstanceStatus.FAILED);
        assertThat(node.status(id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
    }

    private static List<HistoryEvent> history(ReconciliationApp node, WorkflowId id) {
        return node.unitOfWorkFactory().withUnitOfWork(uow -> node.workflows().historyStore().load(new ReconciliationImport().type().name(), id));
    }

    /**
     * The checks every fault shares: exactly-once application, a correct report, no global_order hole, exact balances
     */
    private void assertImportedExactlyOnce(ReconciliationApp node, WorkflowId id) {
        var wf = id.toString();
        var reportId = node.jdbi().withHandle(h -> h.createQuery("SELECT report_id FROM recon_reports WHERE workflow_id = :wf")
                                                    .bind("wf", wf).mapTo(String.class).one());
        var report = node.report(reportId).orElseThrow();
        long commandCount = count(node, "SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + wf + "'");
        long chunks       = (commandCount + ReconciliationImport.CHUNK_SIZE - 1) / ReconciliationImport.CHUNK_SIZE;
        var appliedChunks = node.jdbi().withHandle(h -> h.createQuery("SELECT command_no / :size FROM recon_staging_commands WHERE workflow_id = :wf " +
                                                                      "GROUP BY 1 HAVING bool_and(applied_event_order IS NOT NULL) ORDER BY 1")
                                                         .bind("size", ReconciliationImport.CHUNK_SIZE)
                                                         .bind("wf", wf)
                                                         .mapTo(Long.class).list());
        long partlyApplied = count(node, "SELECT count(*) FROM (SELECT command_no / " + ReconciliationImport.CHUNK_SIZE + " FROM recon_staging_commands " +
                                         "WHERE workflow_id = '" + wf + "' GROUP BY 1 HAVING bool_or(applied_event_order IS NOT NULL) " +
                                         "AND NOT bool_and(applied_event_order IS NOT NULL)) c");
        assertThat(partlyApplied).as("a chunk applies whole or not at all").isZero();
        assertThat(report.outcome()).isIn(Outcome.APPLIED, Outcome.PARTIALLY_APPLIED);
        assertThat(report.chunksApplied()).as("chunks the report lists as applied").isEqualTo(appliedChunks.size());
        if (report.outcome() == Outcome.APPLIED) {
            assertThat((long) appliedChunks.size()).isEqualTo(chunks);
        } else {
            var notApplied = new ArrayList<String>();
            for (long c = 0; c < chunks; c++) if (!appliedChunks.contains(c)) notApplied.add(Long.toString(c));
            assertThat(report.chunksNotApplied()).contains(notApplied);
        }

        // no chunk applied twice: one account event per opening and per applied command, and nothing else
        var eventTable = node.jdbi().withHandle(h -> h.createQuery("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'")
                                                      .mapTo(String.class).one());
        long appliedCommands = count(node, "SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + wf + "' AND applied_event_order IS NOT NULL");
        var orders = node.jdbi().withHandle(h -> h.createQuery("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable)
                                                  .map((rs, c) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).one());
        assertThat(orders[0]).as("account events").isEqualTo(ACCOUNTS + appliedCommands);
        long holes = orders[2] - orders[1] + 1 - orders[0];
        assertThat(holes).as("global_order holes in the Accounts event table").isZero();

        // exact balances in the caught-up view
        await().atMost(Duration.ofMinutes(2))
               .pollInterval(Duration.ofMillis(250))
               .until(() -> count(node, "SELECT count(*) FROM (SELECT aggregate_id, max(event_order) AS last FROM " + eventTable + " GROUP BY aggregate_id) e " +
                                        "LEFT JOIN recon_account_view v ON v.account_id = e.aggregate_id " +
                                        "WHERE v.account_id IS NULL OR v.last_event_order <> e.last"), behind -> behind == 0);
        var expected = new HashMap<String, BigDecimal>();
        node.jdbi().useHandle(h -> h.createQuery("SELECT account_id, cash_delta FROM recon_staging_commands WHERE workflow_id = :wf AND applied_event_order IS NOT NULL")
                                    .bind("wf", wf)
                                    .map((rs, c) -> Map.entry(rs.getString(1), rs.getBigDecimal(2)))
                                    .forEach(e -> expected.merge(e.getKey(), e.getValue(), BigDecimal::add)));
        var wrong = new ArrayList<String>();
        node.jdbi().useHandle(h -> h.createQuery("SELECT account_id, cash FROM recon_account_view")
                                    .map((rs, c) -> Map.entry(rs.getString(1), rs.getBigDecimal(2)))
                                    .forEach(e -> {
                                        var want = OPENING_CASH.add(expected.getOrDefault(e.getKey(), BigDecimal.ZERO));
                                        if (e.getValue().compareTo(want) != 0) wrong.add(e.getKey() + ": " + e.getValue() + " != " + want);
                                    }));
        assertThat(count(node, "SELECT count(*) FROM recon_account_view")).isEqualTo(ACCOUNTS);
        assertThat(wrong).as("accounts whose balance does not add up").isEmpty();
        assertThat(history(node, id)).noneMatch(e -> e instanceof HistoryEvent.WorkflowFailed);
        plan.summary = String.format("outcome %s, %d/%d chunks applied, %d account events, %d holes", report.outcome(), appliedChunks.size(), chunks, orders[0], holes);
    }

    private void report(String fault, ReconciliationApp victim, long started, long crashed, long completed, String detail) {
        System.out.printf("Fault gate [crash in %s]: %s crashed at %d ms (%s), survivor completed at %d ms (%d ms after the crash); %s%n",
                          fault, victim.nodeName(), Duration.ofNanos(crashed - started).toMillis(), detail,
                          Duration.ofNanos(completed - started).toMillis(), Duration.ofNanos(completed - crashed).toMillis(), plan.summary);
    }

    private static Connection adminConnection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static long count(ReconciliationApp node, String sql) {
        return node.jdbi().withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }

    private static String accountId(int i) {
        return "account-" + i;
    }

    enum Point {PARSE_CHECKPOINT, PREVIEW, APPLY}

    record ParseStart(String node, long fromLine) {}

    record Hit(String node, Point point, long at) {}

    /**
     * One armed fault point. The first thread of either node to reach it (at or past {@code from}) makes its node the
     * victim and parks; from then on every thread of the victim that reaches any fault point parks too, as a dead
     * process runs nothing. Parked threads are released when the test ends (or, for the database restart, after the
     * outage, where they go on).
     */
    static final class FaultPlan {
        final AtomicReference<String>          victim      = new AtomicReference<>();
        final AtomicLong                       reachedAt   = new AtomicLong(-1);
        final CountDownLatch                   reached     = new CountDownLatch(1);
        final CountDownLatch                   released    = new CountDownLatch(1);
        final ConcurrentLinkedQueue<ParseStart> parseStarts = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Hit>        hits        = new ConcurrentLinkedQueue<>();
        volatile Point                         armed;
        volatile long                          from;
        volatile boolean                       crash       = true;
        volatile String                        note        = "";
        volatile String                        summary     = "";

        void arm(Point point, long from) {
            this.from = from;
            this.armed = point;
        }

        List<Long> hits(String node, Point point) {
            return hits.stream().filter(h -> h.node().equals(node) && h.point() == point).map(Hit::at).toList();
        }

        ReconciliationFaults at(String node) {
            return new ReconciliationFaults() {
                @Override
                public void parseStarted(WorkflowId workflowId, long fromLine) {
                    if (crash && node.equals(victim.get())) park();
                    parseStarts.add(new ParseStart(node, fromLine));
                }

                @Override
                public void parseCheckpointed(WorkflowId workflowId, long nextLine) {
                    hit(node, Point.PARSE_CHECKPOINT, nextLine);
                }

                @Override
                public void previewed(WorkflowId workflowId, long chunk) {
                    hit(node, Point.PREVIEW, chunk);
                }

                @Override
                public void applied(WorkflowId workflowId, long chunk) {
                    hit(node, Point.APPLY, chunk);
                }
            };
        }

        private void hit(String node, Point point, long at) {
            if (crash && node.equals(victim.get())) {
                park();
            }
            if (point == armed && at >= from && victim.compareAndSet(null, node)) {
                reachedAt.set(at);
                reached.countDown();
                park();
                return;
            }
            hits.add(new Hit(node, point, at));
        }

        private void park() {
            try {
                released.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (crash) {
                throw new IllegalStateException("This node has crashed");
            }
        }
    }
}
