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
import dk.trustworks.essentials.examples.workflows.reconciliation.file.*;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * E1 smoke test on one instance: a 2 500-line file against 1 500 accounts, end to end
 */
@Testcontainers
class ReconciliationImportIT {
    static final int        ACCOUNTS     = 1_500;
    static final BigDecimal OPENING_CASH = new BigDecimal("10000.00");

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    ReconciliationApp app;

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        app = ReconciliationApp.builder(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                               .engine(b -> b.setShutdownGracePeriod(Duration.ofSeconds(1)))
                               .start();
    }

    @AfterEach
    void tearDown() {
        if (app != null) app.close();
    }

    @Test
    void a_clean_file_is_applied_and_the_account_view_catches_up() {
        var refs = new ArrayList<String>();
        for (int i = 0; i < ACCOUNTS; i++) {
            app.openAccount("account-" + i, "REF-" + i, OPENING_CASH);
            refs.add("REF-" + i);
        }
        var content = new ReconciliationFileGenerator(2026).generate(2_500, refs, 0.0);
        var trailer = ReconciliationFile.readTrailer(content);

        var id = app.importFile(content);
        assertThat((Object) app.importFile(content)).as("the same file starts one import").isEqualTo(id);

        awaitStatus(id, WorkflowInstanceStatus.COMPLETED);
        var report = app.jdbi().withHandle(h -> h.createQuery("SELECT report_id FROM recon_reports WHERE workflow_id = :wf")
                                                 .bind("wf", id.toString()).mapTo(String.class).list());
        assertThat(report).hasSize(1);
        assertThat(app.report(report.getFirst()).orElseThrow().outcome()).isEqualTo(Outcome.APPLIED);

        long commands = app.jdbi().withHandle(h -> h.createQuery("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = :wf AND applied_event_order IS NOT NULL")
                                                    .bind("wf", id.toString()).mapTo(Long.class).one());
        assertThat(commands).as("2 chunks").isBetween((long) ReconciliationImport.CHUNK_SIZE + 1, 2L * ReconciliationImport.CHUNK_SIZE);
        assertThat(app.report(report.getFirst()).orElseThrow().chunksApplied()).isEqualTo(2);

        var expectedCash = OPENING_CASH.multiply(BigDecimal.valueOf(ACCOUNTS)).add(trailer.cashTotal());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(viewCash()).isEqualByComparingTo(expectedCash));

        // No rollback-only preview drew a global order: the account events are gap free
        var eventTable = app.jdbi().withHandle(h -> h.createQuery("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'")
                                                     .mapTo(String.class).one());
        var orders = app.jdbi().withHandle(h -> h.createQuery("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable)
                                                 .map((rs, c) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).one());
        assertThat(orders[0]).isEqualTo(ACCOUNTS + commands);
        assertThat(orders[2] - orders[1] + 1).isEqualTo(orders[0]);
    }

    @Test
    void a_malformed_file_fails_the_import_without_retrying() {
        app.openAccount("account-0", "REF-0", OPENING_CASH);
        var content = "L|REF-0|1.00|DK0010274414|5\nL|REF-0|one|DK0010274414|5\nT|2|2.00\n".getBytes(StandardCharsets.UTF_8);

        var id = app.importFile(content);

        // The default schedule would retry for minutes; a non-retryable failure fails the workflow at once
        awaitStatus(id, WorkflowInstanceStatus.FAILED);
        long reports = app.jdbi().withHandle(h -> h.createQuery("SELECT count(*) FROM recon_reports").mapTo(Long.class).one());
        assertThat(reports).isZero();
    }

    private BigDecimal viewCash() {
        return app.jdbi().withHandle(h -> h.createQuery("SELECT coalesce(sum(cash), 0) FROM recon_account_view").mapTo(BigDecimal.class).one());
    }

    private void awaitStatus(WorkflowId id, WorkflowInstanceStatus status) {
        await().atMost(Duration.ofSeconds(90))
               .pollInterval(Duration.ofMillis(200))
               .until(() -> app.status(id).map(WorkflowStatus::status).orElse(null), s -> s == status);
    }
}
