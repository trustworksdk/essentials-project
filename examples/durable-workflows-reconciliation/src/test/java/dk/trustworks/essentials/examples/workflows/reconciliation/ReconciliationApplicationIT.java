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
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports.OpeningBalance;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Boots E1 as the Spring Boot application it ships as: the starters, {@link ReconciliationApplication}'s beans and
 * {@code application.yml}, against a PostgreSQL container. Imports a 2 500-line file through
 * {@link ReconciliationImports} and checks the account view and the account event table.
 */
@Testcontainers
@SpringBootTest(classes = ReconciliationApplication.class)
// Close the context after the class, while the container still runs: a cached context closes at JVM exit, after
// the container stopped, and its shutdown then waits on a database that is gone
@DirtiesContext
class ReconciliationApplicationIT {
    static final int        ACCOUNTS     = 1_500;
    static final BigDecimal OPENING_CASH = new BigDecimal("10000.00");

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    static final String TOKEN_KEY = generateTokenKey();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("RECONCILIATION_DB_URL", postgres::getJdbcUrl);
        registry.add("RECONCILIATION_DB_USER", postgres::getUsername);
        registry.add("RECONCILIATION_DB_PASSWORD", postgres::getPassword);
        registry.add("RECONCILIATION_ACTIVITY_TOKEN_KEY", () -> TOKEN_KEY);
    }

    @Autowired
    ReconciliationImports imports;
    @Autowired
    JdbcTemplate          jdbc;

    @Test
    void a_file_imported_through_the_application_is_applied_and_the_account_view_has_exact_balances() {
        var openings = new ArrayList<OpeningBalance>();
        var refs     = new ArrayList<String>();
        for (int i = 0; i < ACCOUNTS; i++) {
            openings.add(new OpeningBalance("account-" + i, "REF-" + i, OPENING_CASH));
            refs.add("REF-" + i);
        }
        imports.openAccounts(openings);

        var content = new ReconciliationFileGenerator(2026).generate(2_500, refs, 0.0);
        var expected = expectedBalances(content);

        var id = imports.importFile(content);
        assertThat((Object) imports.importFile(content)).as("the same file imported twice").isEqualTo(id);

        await().atMost(Duration.ofSeconds(90))
               .pollInterval(Duration.ofMillis(200))
               .until(() -> imports.status(id).map(WorkflowStatus::status).orElse(null), s -> s == WorkflowInstanceStatus.COMPLETED);
        var reportIds = imports.reportIds(id);
        assertThat(reportIds).as("one import, one report").hasSize(1);
        assertThat(imports.report(reportIds.getFirst()).orElseThrow().outcome()).isEqualTo(Outcome.APPLIED);

        // Importing the same file again after it completed starts nothing new either
        assertThat((Object) imports.importFile(content)).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recon_files", Long.class)).isEqualTo(1L);
        assertThat(imports.reportIds(id)).hasSize(1);

        // The account view catches up to the exact balance of every account
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(viewBalances()).isEqualTo(expected));

        long commands = jdbc.queryForObject("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = ? AND applied_event_order IS NOT NULL",
                                            Long.class, id.toString());
        var eventTable = jdbc.queryForObject("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'", String.class);
        var orders = jdbc.queryForObject("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable,
                                         (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)});
        assertThat(orders[0]).as("one event per opened account and per applied command").isEqualTo(ACCOUNTS + commands);
        assertThat(orders[2] - orders[1] + 1).as("no holes in the account events' global order").isEqualTo(orders[0]);
    }

    @Test
    void the_application_refuses_to_start_without_an_activity_token_key() {
        var builder = new SpringApplicationBuilder(ReconciliationApplication.class)
                .properties("RECONCILIATION_DB_URL=" + postgres.getJdbcUrl(),
                            "RECONCILIATION_DB_USER=" + postgres.getUsername(),
                            "RECONCILIATION_DB_PASSWORD=" + postgres.getPassword());
        assertThatThrownBy(() -> builder.run().close())
                .satisfies(e -> assertThat(causeChainMessages(e)).contains("RECONCILIATION_ACTIVITY_TOKEN_KEY"));
    }

    /** Opening cash plus every L line's cash, per account; the file's refs map REF-i to account-i */
    private static Map<String, BigDecimal> expectedBalances(byte[] content) {
        var balances = new TreeMap<String, BigDecimal>();
        for (int i = 0; i < ACCOUNTS; i++) balances.put("account-" + i, OPENING_CASH);
        long lineNo = 0;
        for (var text : new String(content, StandardCharsets.UTF_8).split("\n")) {
            if (!text.startsWith(ReconciliationFile.LINE + "|")) continue;
            var line = ReconciliationFile.parseLine(text.strip(), lineNo++);
            balances.merge("account-" + line.externalRef().substring("REF-".length()), line.cash(), BigDecimal::add);
        }
        balances.replaceAll((account, cash) -> cash.setScale(2));
        return balances;
    }

    private Map<String, BigDecimal> viewBalances() {
        var balances = new TreeMap<String, BigDecimal>();
        jdbc.query("SELECT account_id, cash FROM recon_account_view", rs -> {
            balances.put(rs.getString(1), rs.getBigDecimal(2).setScale(2));
        });
        return balances;
    }

    private static String causeChainMessages(Throwable e) {
        var messages = new StringBuilder();
        for (var t = e; t != null; t = t.getCause()) messages.append(t.getMessage()).append('\n');
        return messages.toString();
    }

    private static String generateTokenKey() {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
