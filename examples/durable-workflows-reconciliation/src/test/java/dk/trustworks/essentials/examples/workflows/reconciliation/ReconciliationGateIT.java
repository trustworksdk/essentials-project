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

import dk.trustworks.essentials.components.eventlog.EventLogObserver;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationApp.OpeningBalance;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.Account;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.*;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The E1 gate: E1 runs end to end on one instance, at scale, while a background load keeps changing some of the
 * accounts the file touches.
 * <ul>
 *     <li>a generated file of 500 000 lines ({@code -Dreconciliation.gate.lines=...} for another size; about 45 s in all)
 *     against one account per ten lines (accounts open 1 000 per unit of work), so a chunk of 1 000 commands covers about 10 000 lines</li>
 *     <li>background load on every tenth account drifts chunks between their preview and their apply; they are previewed and checked again
 *     and applied, or reported as not applied</li>
 *     <li>the rollback-only dry run draws no {@code global_order}: the event log's reader never sees a candidate for
 *     {@code Accounts} during steps 4-5, and the event table has no hole up to step 7</li>
 *     <li>every account ends at opening + its applied file delta + its background delta, in the account view</li>
 *     <li>a fixed pool of 12 connections, with the chunk activities at {@code maxConcurrent} 4, is never exhausted</li>
 * </ul>
 */
@Testcontainers
class ReconciliationGateIT {
    static final int        LINES            = Integer.getInteger("reconciliation.gate.lines", 500_000);
    static final int        ACCOUNTS         = LINES / 10;
    static final int        HOT_EVERY        = 10;
    static final int        POOL_SIZE        = 12;
    static final BigDecimal OPENING_CASH     = new BigDecimal("10000.00");
    static final BigDecimal BACKGROUND_DELTA = new BigDecimal("1.00");

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    record Read(Instant at, Duration oldestCandidateAge) {}

    final ConcurrentLinkedQueue<Read> accountReads = new ConcurrentLinkedQueue<>();
    final AtomicInteger               peakActive   = new AtomicInteger();
    final AtomicInteger               poolSamples  = new AtomicInteger();

    ReconciliationApp        app;
    ScheduledExecutorService sampler;

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        var observer = new EventLogObserver() {
            @Override
            public void onRead(String aggregateType, boolean combined, long nanos, int rows, int outstandingHoles, int outstandingCandidates,
                               Duration oldestCandidateAge) {
                if (Account.AGGREGATE_TYPE.toString().equals(aggregateType)) accountReads.add(new Read(Instant.now(), oldestCandidateAge));
            }
        };
        app = ReconciliationApp.builder(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                               .maxPoolSize(POOL_SIZE)
                               .observer(observer)
                               .engine(b -> b.setShutdownGracePeriod(Duration.ofSeconds(1)))
                               .start();
        sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> {
            var bean = app.pool().getHikariPoolMXBean();
            if (bean == null) return;
            peakActive.accumulateAndGet(bean.getActiveConnections(), Math::max);
            poolSamples.incrementAndGet();
        }, 0, 2, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    void tearDown() {
        if (sampler != null) sampler.shutdownNow();
        if (app != null) app.close();
    }

    @Test
    void e1_runs_end_to_end_on_one_instance_under_background_load() throws Exception {
        long started = System.nanoTime();
        var refs = new ArrayList<String>(ACCOUNTS);
        var batch = new ArrayList<OpeningBalance>(1_000);
        for (int i = 0; i < ACCOUNTS; i++) {
            refs.add("REF-" + i);
            batch.add(new OpeningBalance(accountId(i), "REF-" + i, OPENING_CASH));
            if (batch.size() == 1_000) {
                app.openAccounts(batch);
                batch.clear();
            }
        }
        app.openAccounts(batch);
        long opened = System.nanoTime();

        var content = new ReconciliationFileGenerator(2026).generate(LINES, refs, 0.0);
        var hot = new ArrayList<String>();
        for (int i = 3; i < ACCOUNTS; i += HOT_EVERY) hot.add(accountId(i));

        // Background load: a serial writer moving a random hot account (every tenth) by +1.00 or -1.00 through the normal
        // repository, about ten times a second. Most chunks drift once between their preview and their apply; a chunk
        // rarely drifts again in the short window of its drift round
        var random           = new Random(7);
        var backgroundDeltas = new ConcurrentHashMap<String, BigDecimal>();
        var commits          = new AtomicLong();
        var conflicts        = new AtomicLong();
        var stop             = new AtomicBoolean();
        var loadStarted      = new CountDownLatch(1);
        var load = Thread.ofPlatform().name("background-load").start(() -> {
            while (!stop.get()) {
                var accountId = hot.get(random.nextInt(hot.size()));
                var delta     = random.nextBoolean() ? BACKGROUND_DELTA : BACKGROUND_DELTA.negate();
                try {
                    app.unitOfWorkFactory().usingUnitOfWork(uow -> app.accounts().load(accountId).adjust(delta, Map.of(), "background"));
                    backgroundDeltas.merge(accountId, delta, BigDecimal::add);
                    commits.incrementAndGet();
                } catch (RuntimeException e) {
                    // A conflict with a chunk's apply: nothing was committed, so nothing is counted
                    conflicts.incrementAndGet();
                }
                loadStarted.countDown();
                // Pacing only
                LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
            }
        });
        assertThat(loadStarted.await(30, TimeUnit.SECONDS)).isTrue();

        var id = app.importFile(content);
        await().atMost(Duration.ofMinutes(30))
               .pollInterval(Duration.ofMillis(500))
               .until(() -> app.status(id).map(WorkflowStatus::status).orElse(null),
                      s -> s == WorkflowInstanceStatus.COMPLETED || s == WorkflowInstanceStatus.FAILED);
        long imported = System.nanoTime();
        stop.set(true);
        load.join(Duration.ofSeconds(30));
        assertThat(app.status(id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);

        var history = app.unitOfWorkFactory().withUnitOfWork(uow -> app.workflows().historyStore().load(new ReconciliationImport().type().name(), id));

        // --- drift: at least one apply reported drift and its chunk was previewed and applied again
        long drifts = history.stream()
                             .filter(e -> e instanceof HistoryEvent.ActivityScheduled s && s.step().toString().startsWith("apply#drift-"))
                             .count();
        assertThat(drifts).as("drifted applies").isGreaterThanOrEqualTo(1);

        // --- outcome and report
        var reportId = app.jdbi().withHandle(h -> h.createQuery("SELECT report_id FROM recon_reports WHERE workflow_id = :wf")
                                                   .bind("wf", id.toString()).mapTo(String.class).one());
        var report = app.report(reportId).orElseThrow();
        long commandCount = count("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + id + "'");
        long chunks       = (commandCount + ReconciliationImport.CHUNK_SIZE - 1) / ReconciliationImport.CHUNK_SIZE;
        var appliedChunks = app.jdbi().withHandle(h -> h.createQuery("SELECT command_no / :size FROM recon_staging_commands WHERE workflow_id = :wf " +
                                                                     "GROUP BY 1 HAVING bool_and(applied_event_order IS NOT NULL) ORDER BY 1")
                                                        .bind("size", ReconciliationImport.CHUNK_SIZE)
                                                        .bind("wf", id.toString())
                                                        .mapTo(Long.class).list());
        long partlyApplied = count("SELECT count(*) FROM (SELECT command_no / " + ReconciliationImport.CHUNK_SIZE + " FROM recon_staging_commands " +
                                   "WHERE workflow_id = '" + id + "' GROUP BY 1 HAVING bool_or(applied_event_order IS NOT NULL) " +
                                   "AND NOT bool_and(applied_event_order IS NOT NULL)) c");
        assertThat(partlyApplied).as("a chunk applies whole or not at all").isZero();
        assertThat(report.outcome()).isIn(Outcome.APPLIED, Outcome.PARTIALLY_APPLIED);
        assertThat(report.chunksApplied()).isEqualTo(appliedChunks.size());
        if (report.outcome() == Outcome.APPLIED) {
            assertThat((long) appliedChunks.size()).isEqualTo(chunks);
            // Step 8 ran: the workflow waited for the view before reporting
            assertThat(history).anyMatch(e -> e instanceof HistoryEvent.ActivityCompleted c && c.step().toString().equals("await-view"));
        } else {
            var notApplied = new ArrayList<String>();
            for (long c = 0; c < chunks; c++) if (!appliedChunks.contains(c)) notApplied.add(Long.toString(c));
            assertThat(report.chunksNotApplied()).contains(notApplied);
        }

        // --- the dry run drew no global_order: no candidate for Accounts during steps 4-5, and no hole at the end
        var dryRunFrom = history.stream()
                                .filter(e -> e instanceof HistoryEvent.ActivityCompleted c && c.step().toString().equals("match"))
                                .map(HistoryEvent::at).findFirst().orElseThrow();
        // A transactional activity records no ActivityStarted; the first apply is scheduled before it runs
        var dryRunTo = history.stream()
                              .filter(e -> e instanceof HistoryEvent.ActivityScheduled s && s.step().toString().startsWith("apply"))
                              .map(HistoryEvent::at).min(Comparator.naturalOrder()).orElseThrow();
        var dryRunReads = accountReads.stream().filter(r -> !r.at().isBefore(dryRunFrom) && r.at().isBefore(dryRunTo)).toList();
        assertThat(dryRunReads).as("the Accounts reader polled during steps 4-5").isNotEmpty();
        assertThat(dryRunReads).allSatisfy(r -> assertThat(r.oldestCandidateAge()).isEqualTo(Duration.ZERO));

        var eventTable = app.jdbi().withHandle(h -> h.createQuery("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'")
                                                     .mapTo(String.class).one());
        var orders = app.jdbi().withHandle(h -> h.createQuery("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable)
                                                 .map((rs, c) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).one());
        long appliedCommands = count("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + id + "' AND applied_event_order IS NOT NULL");
        assertThat(orders[0]).as("account events").isEqualTo(ACCOUNTS + appliedCommands + commits.get());
        // Every account event before step 7 is gap free: opening, background load and the whole dry run. Holes after that are
        // rolled-back real appends (an apply attempt losing to the background load or to a concurrent transition), which
        // the event log's reader resolves as candidates like any other
        long lastBeforeApply = app.jdbi().withHandle(h -> h.createQuery("SELECT max(global_order) FROM " + eventTable + " WHERE timestamp < :to")
                                                           .bind("to", OffsetDateTime.ofInstant(dryRunTo, ZoneOffset.UTC))
                                                           .mapTo(Long.class).one());
        long beforeApply = count("SELECT count(*) FROM " + eventTable + " WHERE global_order <= " + lastBeforeApply);
        assertThat(lastBeforeApply - orders[1] + 1).as("global_order has no hole before step 7").isEqualTo(beforeApply);
        long holesAfter = orders[2] - orders[1] + 1 - orders[0];

        // --- final balances: the view has caught up with every account's last event, and each balance adds up
        await().atMost(Duration.ofMinutes(2))
               .pollInterval(Duration.ofMillis(500))
               .until(() -> count("SELECT count(*) FROM (SELECT aggregate_id, max(event_order) AS last FROM " + eventTable + " GROUP BY aggregate_id) e " +
                                  "LEFT JOIN recon_account_view v ON v.account_id = e.aggregate_id " +
                                  "WHERE v.account_id IS NULL OR v.last_event_order <> e.last"), behind -> behind == 0);
        var viewCash = new HashMap<String, BigDecimal>();
        app.jdbi().useHandle(h -> h.createQuery("SELECT account_id, cash FROM recon_account_view")
                                   .map((rs, c) -> Map.entry(rs.getString(1), rs.getBigDecimal(2)))
                                   .forEach(e -> viewCash.put(e.getKey(), e.getValue())));
        var fileDelta = new HashMap<String, BigDecimal>();
        app.jdbi().useHandle(h -> h.createQuery("SELECT account_id, cash_delta FROM recon_staging_commands WHERE workflow_id = :wf AND applied_event_order IS NOT NULL")
                                   .bind("wf", id.toString())
                                   .map((rs, c) -> Map.entry(rs.getString(1), rs.getBigDecimal(2)))
                                   .forEach(e -> fileDelta.merge(e.getKey(), e.getValue(), BigDecimal::add)));
        assertThat(viewCash).hasSize(ACCOUNTS);
        var wrong = new ArrayList<String>();
        for (int i = 0; i < ACCOUNTS; i++) {
            var accountId = accountId(i);
            var expected = OPENING_CASH.add(fileDelta.getOrDefault(accountId, BigDecimal.ZERO))
                                       .add(backgroundDeltas.getOrDefault(accountId, BigDecimal.ZERO));
            if (viewCash.get(accountId).compareTo(expected) != 0) wrong.add(accountId + ": " + viewCash.get(accountId) + " != " + expected);
        }
        assertThat(wrong).as("accounts whose balance does not add up").isEmpty();
        // The view agrees with the aggregates themselves, for the hot accounts and a sample of the rest
        var spotCheck = new ArrayList<>(backgroundDeltas.keySet());
        for (int i = 0; i < ACCOUNTS; i += ACCOUNTS / 50) spotCheck.add(accountId(i));
        app.unitOfWorkFactory().usingUnitOfWork(uow -> spotCheck.forEach(
                accountId -> assertThat(app.accounts().load(accountId).cash()).as(accountId).isEqualByComparingTo(viewCash.get(accountId))));

        // --- the pool was never exhausted
        assertThat(poolSamples.get()).isPositive();
        assertThat(peakActive.get()).as("peak active connections").isLessThan(POOL_SIZE);

        long finished = System.nanoTime();
        System.out.printf("E1 gate: %d lines, %d accounts, %d commands, %d chunks, outcome %s (%d applied), %d drifted applies, %d background commits (%d lost a conflict), " +
                          "%d global_order holes from rolled-back applies, peak pool %d/%d, %d Accounts reads in steps 4-5 (max oldest_candidate_age %s), " +
                          "open accounts %d s, import %d s, total %d s%n",
                          LINES, ACCOUNTS, commandCount, chunks, report.outcome(), report.chunksApplied(), drifts, commits.get(), conflicts.get(),
                          holesAfter, peakActive.get(), POOL_SIZE, dryRunReads.size(),
                          dryRunReads.stream().map(Read::oldestCandidateAge).max(Comparator.naturalOrder()).orElse(Duration.ZERO),
                          Duration.ofNanos(opened - started).toSeconds(), Duration.ofNanos(imported - opened).toSeconds(),
                          Duration.ofNanos(finished - started).toSeconds());
    }

    private static String accountId(int i) {
        return "account-" + i;
    }

    private long count(String sql) {
        return app.jdbi().withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }
}
