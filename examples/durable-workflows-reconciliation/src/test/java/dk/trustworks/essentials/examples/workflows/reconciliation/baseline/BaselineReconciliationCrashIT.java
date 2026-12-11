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
import dk.trustworks.essentials.examples.workflows.reconciliation.CrashableDataSource;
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

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The baseline's one crash fault: two instances share a database, and the instance that first reaches the inside of a
 * chunk's apply (accounts adjusted and marked, the unit of work not yet committed) is killed there. The other instance
 * gets the chunk's message once the queue's handling timeout has passed and applies it; the chunk applies once.
 */
@Testcontainers
class BaselineReconciliationCrashIT {
    static final int        ACCOUNTS      = 1_500;
    static final BigDecimal OPENING_CASH  = new BigDecimal("10000.00");
    static final Duration   QUEUE_TIMEOUT = Duration.ofSeconds(5);

    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    final Map<String, AtomicBoolean>      crashed  = new ConcurrentHashMap<>();
    final AtomicReference<String>         victim   = new AtomicReference<>();
    final CountDownLatch                  reached  = new CountDownLatch(1);
    final CountDownLatch                  released = new CountDownLatch(1);
    final List<BaselineReconciliationApp> nodes    = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = adminConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        nodes.add(node("baseline-node-a"));
        nodes.add(node("baseline-node-b"));
    }

    BaselineReconciliationApp node(String name) throws SQLException {
        return BaselineReconciliationApp.builder(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                                        .nodeName(name)
                                        .queues(q -> q.setMessageHandlingTimeout(QUEUE_TIMEOUT).setMaxClaimRefreshDuration(Duration.ofMinutes(2)))
                                        .dataSources(ds -> new CrashableDataSource(ds, crashed.computeIfAbsent(name, n -> new AtomicBoolean())))
                                        .faults(new ReconciliationProcessHandlers.Faults() {
                                            @Override
                                            public void applied(String importId, long chunk) {
                                                // the first apply to get here, and every later one on the same node, parks until the test ends
                                                if (victim.compareAndSet(null, name)) reached.countDown();
                                                if (name.equals(victim.get())) {
                                                    try {
                                                        released.await();
                                                    } catch (InterruptedException e) {
                                                        Thread.currentThread().interrupt();
                                                    }
                                                    throw new IllegalStateException(name + " has crashed");
                                                }
                                            }
                                        })
                                        .start();
    }

    @AfterEach
    void tearDown() {
        released.countDown();
        for (var node : nodes) {
            try {
                node.close();
            } catch (RuntimeException e) {
                if (!crashed.get(node.nodeName()).get()) throw e;
            }
        }
    }

    @Test
    void a_node_killed_inside_an_apply_before_it_commits_has_the_chunk_applied_once_by_the_other_node() throws Exception {
        var refs     = new ArrayList<String>();
        var accounts = new LinkedHashMap<String, String>();
        for (int i = 0; i < ACCOUNTS; i++) {
            refs.add("REF-" + i);
            accounts.put("REF-" + i, "account-" + i);
        }
        var survivorProbe = nodes.getFirst();
        survivorProbe.openAccounts(accounts, OPENING_CASH);
        var content = new ReconciliationFileGenerator(2026).generate(2_500, refs, 0.0);
        var id      = nodes.getFirst().importFile(content);

        assertThat(reached.await(2, TimeUnit.MINUTES)).as("an apply reached the fault point").isTrue();
        var dead     = nodes.stream().filter(n -> n.nodeName().equals(victim.get())).findFirst().orElseThrow();
        var survivor = nodes.stream().filter(n -> n != dead).findFirst().orElseThrow();
        simulateCrash(dead);

        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(250))
               .until(() -> survivor.process(id).map(ReconciliationProcess::status).orElse(null),
                      s -> s == ReconciliationProcess.Status.FINISHED || s == ReconciliationProcess.Status.FAILED);
        var process = survivor.process(id).orElseThrow();
        assertThat(process.outcome()).contains(Outcome.APPLIED);
        assertThat(process.appliedChunks()).containsExactly(0L, 1L);

        long commands = count(survivor, "SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + id + "'");
        assertThat(count(survivor, "SELECT count(*) FROM recon_staging_commands WHERE workflow_id = '" + id + "' AND applied_event_order IS NULL"))
                .as("unapplied commands").isZero();
        assertThat(count(survivor, "SELECT count(*) FROM recon_reports WHERE workflow_id = '" + id + "'")).isEqualTo(1);
        var eventTable = survivor.jdbi().withHandle(h -> h.createQuery("SELECT event_table FROM el_aggregate_types WHERE aggregate_type = 'Accounts'")
                                                          .mapTo(String.class).one());
        var orders = survivor.jdbi().withHandle(h -> h.createQuery("SELECT count(*), min(global_order), max(global_order) FROM " + eventTable)
                                                      .map((rs, c) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).one());
        assertThat(orders[0]).as("no chunk applied twice: one event per opening and per command").isEqualTo(ACCOUNTS + commands);
        assertThat(orders[2] - orders[1] + 1).as("no global_order hole").isEqualTo(orders[0]);
        assertThat(count(survivor, "SELECT count(*) FROM durable_queues WHERE is_dead_letter_message")).isZero();

        // exact balances in the caught-up view
        var wrong = survivor.jdbi().withHandle(h -> h.createQuery("SELECT count(*) FROM recon_account_view v LEFT JOIN recon_staging_commands c " +
                                                                  "ON c.account_id = v.account_id AND c.workflow_id = :wf " +
                                                                  "WHERE v.cash <> :opening + coalesce(c.cash_delta, 0)")
                                                     .bind("wf", id).bind("opening", OPENING_CASH).mapTo(Long.class).one());
        assertThat(wrong).as("accounts whose balance does not add up").isZero();
        assertThat(count(survivor, "SELECT count(*) FROM recon_account_view")).isEqualTo(ACCOUNTS);
    }

    /**
     * A process crash, as close as one JVM gets to it: the node's connection requests fail from now on, its server
     * sessions are ended with {@code pg_terminate_backend} (its open apply rolls back and its locks go), then its pool is
     * closed and its components stopped only to end their threads
     */
    private void simulateCrash(BaselineReconciliationApp node) {
        crashed.get(node.nodeName()).set(true);
        try (var connection = adminConnection();
             var statement = connection.prepareStatement("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = ? AND pid <> pg_backend_pid()")) {
            statement.setString(1, node.nodeName());
            statement.executeQuery().close();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not end the sessions of " + node.nodeName(), e);
        }
        node.pool().close();
        try {
            node.close();
        } catch (RuntimeException expected) {
            // the components' stops fail on the connections they no longer get
        }
    }

    static Connection adminConnection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    static long count(BaselineReconciliationApp node, String sql) {
        return node.jdbi().withHandle(h -> h.createQuery(sql).mapTo(Long.class).one());
    }
}
