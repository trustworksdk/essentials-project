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
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports.OpeningBalance;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFileGenerator;
import org.junit.jupiter.api.*;
import org.springframework.context.support.GenericApplicationContext;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The phase 7 gate's shared two-node setup: E1 on two instances sharing one database (each with its own pool, event
 * log, queues and engine), {@link #ACCOUNTS} opened accounts, and the checks every fault ends with
 * ({@link #assertImportedExactlyOnce(ReconciliationApp, WorkflowId...)}). Each test starts from an empty schema.
 * {@code -Dreconciliation.faults.lines=...} changes the file size (100 000 by default).
 */
@Testcontainers
abstract class AbstractTwoNodeReconciliationIT {
    static final int        LINES         = Integer.getInteger("reconciliation.faults.lines", 100_000);
    static final int        ACCOUNTS      = LINES / 10;
    static final int        POOL_SIZE     = 16;
    static final BigDecimal OPENING_CASH  = new BigDecimal("10000.00");
    static final Duration   PARSE_LEASE   = Duration.ofSeconds(3);
    static final Duration   QUEUE_TIMEOUT = Duration.ofSeconds(5);

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    final List<ReconciliationApp> nodes = new ArrayList<>();
    /** The current {@link CloseGate} of each node name (a restarted node gets a new one) */
    final Map<String, CloseGate>  closeGates = new ConcurrentHashMap<>();
    List<String>                  refs;

    @BeforeEach
    void setUpNodesAndAccounts() throws Exception {
        try (var connection = adminConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        nodes.add(node("recon-node-a"));
        nodes.add(node("recon-node-b"));
        refs = new ArrayList<>();
        openAccounts(nodes.getFirst(), ACCOUNTS);
    }

    /** Opens accounts {@code refs.size()} up to {@code total} (exclusive) with {@link #OPENING_CASH} each */
    void openAccounts(ReconciliationApp node, int total) {
        var batch = new ArrayList<OpeningBalance>(1_000);
        for (int i = refs.size(); i < total; i++) {
            refs.add("REF-" + i);
            batch.add(new OpeningBalance(accountId(i), "REF-" + i, OPENING_CASH));
            if (batch.size() == 1_000) {
                node.openAccounts(batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) node.openAccounts(batch);
    }

    /** Closes node {@code index} and starts it again (same name) with the given settings: a rolling restart */
    ReconciliationApp restart(int index, int poolSize, Consumer<GenericApplicationContext> registry, Consumer<EventLogDurableWorkflows.Builder> engine) throws SQLException {
        var old = nodes.get(index);
        closeOutsideApplyCommits(old);
        var restarted = node(old.nodeName(), poolSize, registry, engine);
        nodes.set(index, restarted);
        return restarted;
    }

    /**
     * Closes a live node mid-run without landing inside an apply's commit. A clean close does not drain the queue
     * handlers in flight: it interrupts them and stops the event log and the pool under them, so their transactions roll
     * back. That keeps exactly-once, but the apply's appends run at commit and each draws a {@code global_order} from the
     * identity sequence, which a rollback does not return: an apply rolled back inside its commit leaves one hole per
     * appended event (measured: 549 in one run). The event log tolerates holes by design; this test asserts there are
     * none, so, as the fault gate does before a crash ({@code FaultPlan.committing}), the node first holds every apply
     * that has not begun its commit and waits until none is inside one. A held apply has appended nothing; its
     * transaction is ended by the close and its message is redelivered.
     */
    void closeOutsideApplyCommits(ReconciliationApp node) {
        var gate = closeGates.get(node.nodeName());
        if (gate != null) {
            gate.closing();
            await().atMost(Duration.ofSeconds(30))
                   .pollInterval(Duration.ofMillis(10))
                   .until(gate::committing, n -> n == 0);
        }
        node.close();
    }

    /** A node registering version 1 only, with the test defaults */
    ReconciliationApp node(String name) throws SQLException {
        return node(name, POOL_SIZE, r -> {}, e -> {});
    }

    /**
     * @param registry applied after the app's own registrations (a newer version and its upgrade)
     * @param engine   applied after the test defaults (no shutdown grace period)
     */
    ReconciliationApp node(String name, int poolSize, Consumer<GenericApplicationContext> registry, Consumer<EventLogDurableWorkflows.Builder> engine) throws SQLException {
        var builder = ReconciliationApp.builder(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                                       .nodeName(name)
                                       .maxPoolSize(poolSize)
                                       .parseLeaseDuration(PARSE_LEASE)
                                       // a crashed node's claimed messages come back after this; a live node keeps its claims fresh
                                       .queues(QUEUE_TIMEOUT, Duration.ofMinutes(2))
                                       .registry(registry)
                                       .engine(e -> {
                                           e.setShutdownGracePeriod(Duration.ZERO);
                                           engine.accept(e);
                                       });
        var gate = new CloseGate();
        closeGates.put(name, gate);
        builder.faults(gate);
        return customize(name, builder).start();
    }

    /** A subclass's own test seams (faults, data source wrappers) */
    protected ReconciliationApp.Builder customize(String name, ReconciliationApp.Builder builder) {
        return builder;
    }

    /** Whether a node may fail to close at the end of a test (a simulated crash already stopped it) */
    protected boolean mayFailToClose(ReconciliationApp node) {
        return false;
    }

    @AfterEach
    void closeNodes() {
        nodes.forEach(n -> {
            try {
                n.close();
            } catch (RuntimeException e) {
                if (!mayFailToClose(n)) throw e;
            }
        });
        nodes.clear();
        closeGates.values().forEach(CloseGate::release);
        closeGates.clear();
    }

    /**
     * The default faults of a node (a subclass's {@link #customize} may replace them): counts the applies inside their
     * commit and, once the node is closing, holds every later apply before its commit until the test ends. See
     * {@link #closeOutsideApplyCommits(ReconciliationApp)}.
     */
    static final class CloseGate implements ReconciliationFaults {
        private final CountDownLatch released = new CountDownLatch(1);
        private int                  committing;
        private boolean              closing;

        @Override
        public void applied(WorkflowId workflowId, long chunk, UnitOfWork unitOfWork) {
            synchronized (this) {
                if (!closing) {
                    committing++;
                    unitOfWork.registerLifecycleCallbackForResource(this, new CommitTracker());
                    return;
                }
            }
            // the close interrupts this thread; keep holding, so nothing is appended, until the test ends
            boolean interrupted = false;
            while (true) {
                try {
                    if (released.await(5, TimeUnit.MINUTES)) break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            throw new IllegalStateException("The node was closed while this apply was held before its commit");
        }

        synchronized void closing() {
            closing = true;
        }

        synchronized int committing() {
            return committing;
        }

        void release() {
            released.countDown();
        }

        private synchronized void ended() {
            committing--;
        }

        private final class CommitTracker implements UnitOfWorkLifecycleCallback<CloseGate> {
            @Override
            public BeforeCommitProcessingStatus beforeCommit(UnitOfWork unitOfWork, List<CloseGate> gates) {
                return BeforeCommitProcessingStatus.COMPLETED;
            }

            @Override
            public void afterCommit(UnitOfWork unitOfWork, List<CloseGate> gates) {
                ended();
            }

            @Override
            public void beforeRollback(UnitOfWork unitOfWork, List<CloseGate> gates, Throwable cause) {
            }

            @Override
            public void afterRollback(UnitOfWork unitOfWork, List<CloseGate> gates, Throwable cause) {
                ended();
            }
        }
    }

    byte[] file(long seed, double breakRatio) {
        return file(seed, LINES, breakRatio);
    }

    byte[] file(long seed, int lines, double breakRatio) {
        return new ReconciliationFileGenerator(seed).generate(lines, refs, breakRatio);
    }

    static void awaitCompleted(ReconciliationApp node, WorkflowId id) {
        awaitCompleted(node, id, Duration.ofMinutes(3));
    }

    static void awaitCompleted(ReconciliationApp node, WorkflowId id, Duration atMost) {
        await().atMost(atMost)
               .pollInterval(Duration.ofMillis(250))
               .until(() -> node.status(id).map(WorkflowStatus::status).orElse(null),
                      s -> s == WorkflowInstanceStatus.COMPLETED || s == WorkflowInstanceStatus.FAILED);
        assertThat(node.status(id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
    }

    static List<HistoryEvent> history(ReconciliationApp node, WorkflowId id) {
        return node.unitOfWorkFactory().withUnitOfWork(uow -> node.workflows().historyStore().load(new ReconciliationImport().type().name(), id));
    }

    /**
     * The checks every fault shares, for every given import: a chunk applies whole or not at all and the report lists
     * the applied chunks; no chunk is applied twice (account events = opening events + the applied commands of all
     * imports, as the count is table-wide); no {@code global_order} hole; every balance in the caught-up view is
     * opening + the applied file deltas of all imports; nothing failed and nothing was dead-lettered.
     *
     * @return a one-line summary for the test's report
     */
    String assertImportedExactlyOnce(ReconciliationApp node, WorkflowId... ids) {
        var summaries = new ArrayList<String>();
        long appliedCommands = 0;
        for (var id : ids) {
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
            assertThat(partlyApplied).as("a chunk of " + wf + " applies whole or not at all").isZero();
            assertThat(report.outcome()).isIn(Outcome.APPLIED, Outcome.PARTIALLY_APPLIED);
            assertThat(report.chunksApplied()).as("chunks the report of " + wf + " lists as applied").isEqualTo(appliedChunks.size());
            if (report.outcome() == Outcome.APPLIED) {
                assertThat((long) appliedChunks.size()).isEqualTo(chunks);
            } else {
                var notApplied = new ArrayList<String>();
                for (long c = 0; c < chunks; c++) if (!appliedChunks.contains(c)) notApplied.add(Long.toString(c));
                assertThat(report.chunksNotApplied()).contains(notApplied);
            }
            assertThat(count(node, "SELECT count(*) FROM recon_reports WHERE workflow_id = '" + wf + "'")).as("reports of " + wf).isEqualTo(1);
            assertThat(history(node, id)).noneMatch(e -> e instanceof HistoryEvent.WorkflowFailed);
            appliedCommands += count(node, "SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + wf + "' AND applied_event_order IS NOT NULL");
            summaries.add(String.format("outcome %s, %d/%d chunks applied", report.outcome(), appliedChunks.size(), chunks));
        }

        // no chunk applied twice: one account event per opening and per applied command, and nothing else
        var eventTable = node.jdbi().withHandle(h -> h.createQuery("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'")
                                                      .mapTo(String.class).one());
        var orders = node.jdbi().withHandle(h -> h.createQuery("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable)
                                                  .map((rs, c) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).one());
        assertThat(orders[0]).as("account events").isEqualTo(refs.size() + appliedCommands);
        long holes = orders[2] - orders[1] + 1 - orders[0];
        assertThat(holes).as("global_order holes in the Accounts event table").isZero();
        assertThat(count(node, "SELECT count(*) FROM durable_queues WHERE is_dead_letter_message")).as("dead-lettered messages").isZero();

        // exact balances in the caught-up view
        await().atMost(Duration.ofMinutes(2))
               .pollInterval(Duration.ofMillis(250))
               .until(() -> count(node, "SELECT count(*) FROM (SELECT aggregate_id, max(event_order) AS last FROM " + eventTable + " GROUP BY aggregate_id) e " +
                                        "LEFT JOIN recon_account_view v ON v.account_id = e.aggregate_id " +
                                        "WHERE v.account_id IS NULL OR v.last_event_order <> e.last"), behind -> behind == 0);
        var expected = new HashMap<String, BigDecimal>();
        var workflowIds = Arrays.stream(ids).map(WorkflowId::toString).toList();
        node.jdbi().useHandle(h -> h.createQuery("SELECT account_id, cash_delta FROM recon_staging_commands WHERE workflow_id IN (<wfs>) AND applied_event_order IS NOT NULL")
                                    .bindList("wfs", workflowIds)
                                    .map((rs, c) -> Map.entry(rs.getString(1), rs.getBigDecimal(2)))
                                    .forEach(e -> expected.merge(e.getKey(), e.getValue(), BigDecimal::add)));
        var wrong = new ArrayList<String>();
        node.jdbi().useHandle(h -> h.createQuery("SELECT account_id, cash FROM recon_account_view")
                                    .map((rs, c) -> Map.entry(rs.getString(1), rs.getBigDecimal(2)))
                                    .forEach(e -> {
                                        var want = OPENING_CASH.add(expected.getOrDefault(e.getKey(), BigDecimal.ZERO));
                                        if (e.getValue().compareTo(want) != 0) wrong.add(e.getKey() + ": " + e.getValue() + " != " + want);
                                    }));
        assertThat(count(node, "SELECT count(*) FROM recon_account_view")).isEqualTo(refs.size());
        assertThat(wrong).as("accounts whose balance does not add up").isEmpty();
        return String.join("; ", summaries) + String.format(", %d account events, %d holes", orders[0], holes);
    }

    static Connection adminConnection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    static long count(ReconciliationApp node, String sql) {
        return node.jdbi().withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }

    static String accountId(int i) {
        return "account-" + i;
    }
}
