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

package dk.trustworks.essentials.examples.trading._durable_workflows;

import dk.trustworks.essentials.examples.trading._demo_harness.OrderFlowLoadGenerator;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.Side;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * E2 and the baseline in the demo on the {@code event-log,workflows} profiles: both sides run a self-filled order to
 * settlement, and the demo's order flow drives one E2 workflow per order to an end.
 */
@Testcontainers
@SpringBootTest(properties = {
        "trading-demo.queue-load.enabled=false",
        "trading-demo.market-data.synthetic.tick-interval=200ms",
        "trading-demo.workflows.day-close-after=PT5S",
        "trading-demo.workflows.settlement-after=PT8S",
        // The default pool (10) is exhausted once the engine and the baseline consume beside the demo's processors
        "spring.datasource.hikari.maximum-pool-size=40"
}, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"event-log", "workflows"})
@DirtiesContext // close while this class's container is still up; a cached context outlives it and stalls the next context switch
class OrderWorkflowsIT {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("trading-demo-workflows-it-db")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
    }

    @Autowired
    private GateModes              modes;
    @Autowired
    private JdbcTemplate           jdbc;
    @Autowired
    private OrderFlowLoadGenerator orderFlow;
    @Autowired
    private TestRestTemplate       restTemplate;

    @Test
    void both_sides_settle_a_self_filled_order_with_the_same_steps() {
        for (var mode : StepJournal.Mode.values()) {
            for (var i = 0; i < 10; i++) {
                modes.side(mode).start(GateModes.order(GateFills.GATE_PREFIX + mode + "-" + i, "ACC-1", "ACME", i % 2 == 0 ? Side.BUY : Side.SELL, 10,
                                                       new BigDecimal("100.00"), Duration.ofMinutes(5), Duration.ofSeconds(2)));
            }
        }
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(count("SELECT count(*) FROM wf_instances WHERE status = 'COMPLETED' AND workflow_id LIKE 'GATE-%'")).isEqualTo(10);
            assertThat(count("SELECT count(*) FROM wfgate_baseline_orders WHERE outcome = 'SETTLED'")).isEqualTo(10);
        });
        for (var mode : StepJournal.Mode.values()) {
            assertThat(jdbc.queryForList("SELECT step FROM wfgate_steps WHERE mode = ? AND order_id = ? ORDER BY at", String.class,
                                         mode.name(), GateFills.GATE_PREFIX + mode + "-0"))
                    .as("%s", mode).containsExactly("reserve", "submit", "settle");
        }
    }

    @Test
    void the_demo_order_flow_drives_one_e2_workflow_per_order_to_an_end() {
        modes.switchTo(GateModes.Mode.E2);
        await().atMost(Duration.ofSeconds(30)).ignoreExceptions()
               .until(() -> orderFlow.start(new OrderFlowLoadGenerator.Settings(5, 4, 2, 40, 20, "ACME")) != null);
        await().atMost(Duration.ofMinutes(3)).until(() -> !"RUNNING".equals(orderFlow.status().state()));
        var result = orderFlow.status();
        assertThat(result.state()).as("%s", result).isEqualTo("COMPLETED");

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(count("SELECT count(*) FROM wf_instances WHERE workflow_id NOT LIKE 'GATE-%' AND type_name = 'OrderLifecycle'")).isEqualTo(result.placed());
            assertThat(count("SELECT count(*) FROM wf_instances WHERE workflow_id NOT LIKE 'GATE-%' AND type_name = 'OrderLifecycle' AND status <> 'COMPLETED'")).isZero();
        });
        assertThat(count("SELECT count(*) FROM wf_instances WHERE status = 'FAILED'")).isZero();

        // A resting order keeps filling after its process settled on the compressed clock: that fill is dropped, not
        // refused (a refusal dead-letters the feed's message and blocks the order's key)
        var ended = jdbc.queryForObject("SELECT workflow_id FROM wf_instances WHERE workflow_id NOT LIKE 'GATE-%' AND type_name = 'OrderLifecycle' LIMIT 1", String.class);
        modes.side(StepJournal.Mode.E2).fill(ended, new TradingMessages.Fill("late-fill", 1, new BigDecimal("100.00")));

        // The console's Workflows page and the admin API behind it list the instances
        var operator = restTemplate.withBasicAuth("operator@demo.local", "operator-demo-password");
        var instances = operator.getForEntity("/api/essentials/admin/v1/workflows/instances", String.class);
        assertThat(instances.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(instances.getBody()).contains("OrderLifecycle");
        assertThat(operator.getForObject("/essentials/admin", String.class)).contains("data-view=\"workflows\"")
                                                                            .contains("/essentials-admin/contrib/workflows/workflows.js");
    }

    private long count(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }
}
