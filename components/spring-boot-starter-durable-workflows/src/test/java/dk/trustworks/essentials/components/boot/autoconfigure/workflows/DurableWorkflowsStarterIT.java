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
package dk.trustworks.essentials.components.boot.autoconfigure.workflows;

import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import org.junit.jupiter.api.*;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A small Spring Boot application on PostgreSQL with the event-log starter and the durable workflows starter: a
 * workflow with a transactional activity runs to completion, and the activity's write commits with it; a workflow with a
 * rollback-only activity runs to completion, and the activity's write is rolled back with its unit of work. Together the
 * two show that a {@code JdbcTemplate} write in an activity joins the Spring transaction of the engine's unit of work
 * instead of autocommitting on a connection of its own.
 */
@Testcontainers(disabledWithoutDocker = true)
class DurableWorkflowsStarterIT {
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.5-bookworm");

    @BeforeEach
    void emptyDatabase() throws Exception {
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public; CREATE TABLE greetings (workflow_id TEXT PRIMARY KEY, greeting TEXT NOT NULL)");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
        @Bean
        GreetingFlow.GreetActivity greetActivity(JdbcTemplate jdbc) {
            return new GreetingFlow.GreetActivity(jdbc);
        }

        @Bean
        GreetingFlow.DryRunActivity dryRunActivity(JdbcTemplate jdbc) {
            return new GreetingFlow.DryRunActivity(jdbc);
        }

        @Bean
        DurableWorkflowsCustomizer redelivery() {
            return builder -> {
                builder.setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 5));
                CUSTOMIZED.incrementAndGet();
            };
        }
    }

    static final AtomicInteger CUSTOMIZED = new AtomicInteger();

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(Application.class)
                .withPropertyValues("spring.datasource.url=" + postgres.getJdbcUrl(),
                                    "spring.datasource.username=" + postgres.getUsername(),
                                    "spring.datasource.password=" + postgres.getPassword(),
                                    "essentials.event-log.enabled=true",
                                    "essentials.workflows.enabled=true",
                                    "essentials.workflows.definitions=" + GreetingFlow.class.getName() + "," + GreetingFlow.DryRunFlow.class.getName(),
                                    "essentials.workflows.activity-tokens.keys.k1=" + DurableWorkflowsAutoConfigurationTest.SECRET);
    }

    @Test
    void runs_a_workflow_with_a_transactional_activity_to_completion() {
        CUSTOMIZED.set(0);
        runner().run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(CUSTOMIZED).as("the DurableWorkflowsCustomizer bean is applied to the engine's builder").hasValue(1);
            var workflows = ctx.getBean(DurableWorkflows.class);
            assertThat(workflows).isInstanceOf(EventLogDurableWorkflows.class);
            await().atMost(Duration.ofSeconds(10)).until(() -> ((EventLogDurableWorkflows) workflows).isStarted());

            var id = WorkflowId.of("greet-1");
            workflows.start(GreetingFlow.class, id, new GreetingFlow.Input("ada"));

            await().atMost(Duration.ofSeconds(30))
                   .untilAsserted(() -> assertThat(workflows.status(GreetingFlow.class, id)).hasValueSatisfying(
                           status -> assertThat(status.status()).isEqualTo(WorkflowInstanceStatus.COMPLETED)));
            var jdbc = ctx.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT greeting FROM greetings WHERE workflow_id = ?", String.class, id.toString())).isEqualTo("hello ada");
            // The instances view projects through the event-log starter's Spring page transactions, which bind no JDBI handle
            await().atMost(Duration.ofSeconds(30))
                   .untilAsserted(() -> assertThat(jdbc.queryForList("SELECT status FROM wf_instances WHERE workflow_id = ?", String.class, id.toString()))
                           .containsExactly(WorkflowInstanceStatus.COMPLETED.name()));
        });
    }

    @Test
    void a_rollback_only_activitys_write_is_rolled_back_with_its_unit_of_work() {
        runner().run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var workflows = ctx.getBean(DurableWorkflows.class);
            await().atMost(Duration.ofSeconds(10)).until(() -> ((EventLogDurableWorkflows) workflows).isStarted());

            var id = WorkflowId.of("dry-run-1");
            workflows.start(GreetingFlow.DryRunFlow.class, id, new GreetingFlow.Input("ada"));

            await().atMost(Duration.ofSeconds(30))
                   .untilAsserted(() -> assertThat(workflows.status(GreetingFlow.DryRunFlow.class, id)).hasValueSatisfying(
                           status -> assertThat(status.status()).isEqualTo(WorkflowInstanceStatus.COMPLETED)));
            // The JdbcTemplate write only disappears when it joined the Spring transaction of the activity's unit of work;
            // written on an autocommitted connection of its own, the row would remain
            var jdbc = ctx.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM greetings WHERE workflow_id = ?", Integer.class, id.toString())).isZero();
        });
    }

    @Test
    void validate_mode_takes_the_schema_from_the_harness() {
        runner().run(ctx -> assertThat(ctx).hasNotFailed());
        runner().withPropertyValues("essentials.schema.mode=validate")
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(DurableWorkflows.class));
    }
}
