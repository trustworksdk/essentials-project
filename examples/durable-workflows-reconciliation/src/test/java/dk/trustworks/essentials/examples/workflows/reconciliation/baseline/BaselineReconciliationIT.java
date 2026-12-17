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

package dk.trustworks.essentials.examples.workflows.reconciliation.baseline;

import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.*;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The hand-built baseline on one instance: the same smoke scenario as {@code ReconciliationImportIT} (2 500 lines
 * against 1 500 accounts), the approval path with its escalation, the approval expiry, and a malformed file
 */
@Testcontainers
class BaselineReconciliationIT {
    static final int        ACCOUNTS     = 1_500;
    static final BigDecimal OPENING_CASH = new BigDecimal("10000.00");

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    BaselineReconciliationApp app;
    List<String>              refs;

    void start(ReconciliationProcessHandlers.Timers timers) throws Exception {
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        app = BaselineReconciliationApp.builder(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()).timers(timers).start();
        var accounts = new LinkedHashMap<String, String>();
        refs = new ArrayList<>();
        for (int i = 0; i < ACCOUNTS; i++) {
            accounts.put("REF-" + i, "account-" + i);
            refs.add("REF-" + i);
        }
        app.openAccounts(accounts, OPENING_CASH);
    }

    @AfterEach
    void tearDown() {
        if (app != null) app.close();
    }

    @Test
    void a_clean_file_is_applied_and_the_account_view_catches_up() throws Exception {
        start(ReconciliationProcessHandlers.Timers.defaults());
        var content = new ReconciliationFileGenerator(2026).generate(2_500, refs, 0.0);
        var trailer = ReconciliationFile.readTrailer(content);

        var id = app.importFile(content);
        assertThat(app.importFile(content)).as("the same file starts one import").isEqualTo(id);

        var report = awaitFinished(id);
        assertThat(report.outcome()).isEqualTo(Outcome.APPLIED);
        long commands = count("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + id + "' AND applied_event_order IS NOT NULL");
        assertThat(commands).as("2 chunks").isBetween(1_001L, 2_000L);
        assertThat(report.chunksApplied()).isEqualTo(2);

        var expectedCash = OPENING_CASH.multiply(BigDecimal.valueOf(ACCOUNTS)).add(trailer.cashTotal());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(viewCash()).isEqualByComparingTo(expectedCash));
        assertNoHoles(ACCOUNTS + commands);
    }

    @Test
    void a_file_failing_the_checks_waits_for_approval_escalates_and_is_applied_once_approved() throws Exception {
        start(new ReconciliationProcessHandlers.Timers(Duration.ofSeconds(1), Duration.ofMinutes(5)));
        var content = new ReconciliationFileGenerator(7).generate(2_500, refs, 0.05);   // ~125 breaks, more than 50

        var id = app.importFile(content);
        await().atMost(Duration.ofSeconds(60)).until(() -> status(id) == ReconciliationProcess.Status.AWAITING_APPROVAL);
        await().atMost(Duration.ofSeconds(30)).until(() -> count("SELECT count(*) FROM recon_escalations WHERE workflow_id = '" + id + "'") == 1);
        assertThat(count("SELECT count(*) FROM recon_staging_commands WHERE applied_event_order IS NOT NULL")).as("nothing applied before approval").isZero();

        assertThat(app.approve(id, "ops")).isTrue();
        assertThat(app.approve(id, "ops")).as("a second approval is refused").isFalse();

        var report = awaitFinished(id);
        assertThat(report.outcome()).isEqualTo(Outcome.APPLIED);
        long commands = count("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + id + "' AND applied_event_order IS NOT NULL");
        assertNoHoles(ACCOUNTS + commands);
        assertThat(count("SELECT count(*) FROM recon_escalations")).as("escalated once").isEqualTo(1);
    }

    @Test
    void an_import_nobody_approves_expires_as_rejected() throws Exception {
        start(new ReconciliationProcessHandlers.Timers(Duration.ofMillis(500), Duration.ofMillis(500)));
        var id = app.importFile(new ReconciliationFileGenerator(8).generate(500, refs, 0.5));

        assertThat(awaitFinished(id).outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(app.approve(id, "late")).isFalse();
        assertNoHoles(ACCOUNTS);
    }

    @Test
    void a_malformed_file_fails_the_import_without_retrying() throws Exception {
        start(ReconciliationProcessHandlers.Timers.defaults());
        var id = app.importFile("L|REF-0|1.00|DK0010274414|5\nL|REF-0|one|DK0010274414|5\nT|2|2.00\n".getBytes(StandardCharsets.UTF_8));

        await().atMost(Duration.ofSeconds(30)).until(() -> status(id) == ReconciliationProcess.Status.FAILED);
        assertThat(count("SELECT count(*) FROM recon_reports")).isZero();
    }

    // ------------------------------------------------------------------------------------------------------------

    record Report(Outcome outcome, long chunksApplied, String chunksNotApplied) {}

    private Report awaitFinished(String id) {
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(200))
               .until(() -> status(id), s -> s == ReconciliationProcess.Status.FINISHED || s == ReconciliationProcess.Status.FAILED);
        assertThat(status(id)).isEqualTo(ReconciliationProcess.Status.FINISHED);
        var reports = app.jdbi().withHandle(h -> h.createQuery("SELECT outcome, chunks_applied, chunks_not_applied FROM recon_reports WHERE workflow_id = :wf")
                                                  .bind("wf", id)
                                                  .map((rs, c) -> new Report(Outcome.valueOf(rs.getString(1)), rs.getLong(2), rs.getString(3)))
                                                  .list());
        assertThat(reports).hasSize(1);
        assertThat(app.process(id).orElseThrow().outcome()).contains(reports.getFirst().outcome());
        return reports.getFirst();
    }

    private ReconciliationProcess.Status status(String id) {
        return app.process(id).map(ReconciliationProcess::status).orElse(null);
    }

    /** No rollback-only preview drew a global order: the account events are gap free */
    private void assertNoHoles(long expectedEvents) {
        var eventTable = app.jdbi().withHandle(h -> h.createQuery("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'")
                                                     .mapTo(String.class).one());
        var orders = app.jdbi().withHandle(h -> h.createQuery("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable)
                                                 .map((rs, c) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).one());
        assertThat(orders[0]).isEqualTo(expectedEvents);
        assertThat(orders[2] - orders[1] + 1).as("no global_order hole").isEqualTo(orders[0]);
        assertThat(count("SELECT count(*) FROM durable_queues WHERE is_dead_letter_message")).as("dead-lettered messages").isZero();
    }

    private BigDecimal viewCash() {
        return app.jdbi().withHandle(h -> h.createQuery("SELECT coalesce(sum(cash), 0) FROM recon_account_view").mapTo(BigDecimal.class).one());
    }

    private long count(String sql) {
        return app.jdbi().withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }
}
