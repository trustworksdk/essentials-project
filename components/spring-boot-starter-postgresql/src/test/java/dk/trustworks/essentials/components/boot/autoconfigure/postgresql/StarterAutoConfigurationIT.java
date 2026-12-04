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

package dk.trustworks.essentials.components.boot.autoconfigure.postgresql;

import dk.trustworks.essentials.components.foundation.fencedlock.FencedLockManager;
import dk.trustworks.essentials.components.foundation.fencedlock.api.DBFencedLockApi;
import dk.trustworks.essentials.components.foundation.json.*;
import dk.trustworks.essentials.jackson.immutable.EssentialsImmutableJacksonModule;
import dk.trustworks.essentials.components.foundation.messaging.queue.api.DurableQueuesApi;
import dk.trustworks.essentials.components.foundation.messaging.queue.health.DurableQueuesHealthIndicator;
import dk.trustworks.essentials.components.foundation.postgresql.api.*;
import dk.trustworks.essentials.components.foundation.postgresql.stats.PostgresqlStatisticsTable;
import dk.trustworks.essentials.components.foundation.scheduler.api.*;
import dk.trustworks.essentials.components.foundation.ttl.TTLJob;
import dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues;
import dk.trustworks.essentials.components.queue.postgresql.QueueChangeNotification;
import dk.trustworks.essentials.shared.network.Network;
import dk.trustworks.essentials.shared.security.EssentialsSecurityProvider;
import dk.trustworks.essentials.components.foundation.test.classpath.WithoutJarsClassLoader;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.*;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.test.context.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.waitAtMost;

@Testcontainers
public class StarterAutoConfigurationIT {

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("starter-test-db")
            .withUsername("test-user")
            .withPassword("secret-password");

    @DynamicPropertySource
    static void setProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgreSQLContainer::getJdbcUrl);
        registry.add("spring.datasource.password", postgreSQLContainer::getPassword);
        registry.add("spring.datasource.username", postgreSQLContainer::getUsername);
    }

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            DataSourceAutoConfiguration.class,
                            DataSourceTransactionManagerAutoConfiguration.class,
                            EssentialsComponentsConfiguration.class
                    ))
                    .withBean(EssentialsSecurityProvider.AllAccessSecurityProvider.class)
                    // The starter itself registers no @TTLJob bean since the queue statistics feature was
                    // removed in 0.60, so verify_api_beans supplies one — otherwise its executor-jobs
                    // assertion would pass vacuously against an empty scheduler.
                    .withBean(TestTtlJob.class)
                    .withInitializer(ctx -> TestPropertyValues.of(
                            "spring.datasource.url=" + postgreSQLContainer.getJdbcUrl(),
                            "spring.datasource.username=" + postgreSQLContainer.getUsername(),
                            "spring.datasource.password=" + postgreSQLContainer.getPassword(),
                            "essentials.scheduler.enabled=true"
                    ).applyTo(ctx.getEnvironment())); // needed

    /** A minimal {@code @TTLJob} bean, pointed at the queue table the starter creates anyway. */
    @TTLJob(name = "starter_autoconfiguration_it_ttl",
            tableName = PostgresqlDurableQueues.DEFAULT_DURABLE_QUEUES_TABLE_NAME,
            timestampColumn = "added_ts",
            defaultTtlDays = 90)
    static class TestTtlJob {
    }

    @Test
    void verify_api_beans() {
        contextRunner.run(ctx -> {
            assertThat(ctx).hasSingleBean(DBFencedLockApi.class);
            DBFencedLockApi dbFencedLockApi = ctx.getBean(DBFencedLockApi.class);
            assertThat(dbFencedLockApi.getAllLocks("principal")).isNotNull();

            assertThat(ctx).hasSingleBean(DurableQueuesApi.class);
            DurableQueuesApi durableQueuesApi = ctx.getBean(DurableQueuesApi.class);
            assertThat(durableQueuesApi.getQueueNames("principal")).isNotNull();

            assertThat(ctx).hasSingleBean(PostgresqlQueryStatisticsApi.class);
            PostgresqlQueryStatisticsApi postgresqlQueryStatisticsApi = ctx.getBean(PostgresqlQueryStatisticsApi.class);
            assertThat(postgresqlQueryStatisticsApi.getTopTenSlowestQueries("principal")).isNotNull();
            assertThat(postgresqlQueryStatisticsApi.getSlowestQueries("principal", QueryStatisticsOrder.MEAN_TIME, 25)).isNotNull();

            assertThat(ctx).hasSingleBean(PostgresqlTableStatisticsApi.class);
            var tableStatistics = ctx.getBean(PostgresqlTableStatisticsApi.class).fetchTableStatistics("principal");
            assertThat(tableStatistics).extracting(ApiTableStatistics::section, ApiTableStatistics::tableName)
                                       .contains(tuple(PostgresqlStatisticsTable.SECTION_DURABLE_QUEUES, "durable_queues"),
                                                 tuple(PostgresqlStatisticsTable.SECTION_FENCED_LOCKS, "fenced_locks"),
                                                 tuple(PostgresqlStatisticsTable.SECTION_INFRASTRUCTURE, "essentials_schema_history"));

            assertThat(ctx).hasSingleBean(SchedulerApi.class);
            SchedulerApi schedulerApi = ctx.getBean(SchedulerApi.class);
            // getExecutorJobs reads the scheduled-jobs table, and the scheduler writes a job there only once it holds its
            // fenced lock - acquired asynchronously, on the lock manager's thread, after the context has started
            waitAtMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                List<ApiExecutorJob> executorJobs = schedulerApi.getExecutorJobs("principal", 0, 10);
                assertThat(executorJobs)
                        .as("TestTtlJob must have been registered with the scheduler")
                        .isNotEmpty();
            });
        });
    }

    @Test
    void verify_essentials_properties() {
        contextRunner
                .withPropertyValues("essentials.immutable-jackson-module-enabled=true")
                .run(ctx -> {
                    EssentialsComponentsProperties props = ctx.getBean(EssentialsComponentsProperties.class);
                    assertThat(props.isImmutableJacksonModuleEnabled()).isTrue();
                });
    }

    /**
     * {@code essentials.immutable-jackson-module-enabled} defaults to {@code true} for the persistence mapper only (N-11,
     * 0.60.1). Spring Boot's web {@code JsonMapper} keeps the 0.60.0 behaviour: the module bean - and with it the web
     * mapper's Objenesis fallback - exists only when the property is set to {@code true} explicitly, because on the web
     * mapper it changes HTTP request binding (a body Jackson cannot construct gets null fields instead of a 400).
     */
    @Test
    void by_default_the_immutable_jackson_module_is_on_for_the_persistence_mapper_only() {
        contextRunner.run(ctx -> {
            assertThat(ctx).doesNotHaveBean(EssentialsImmutableJacksonModule.class);
            assertThat(persistenceMapperOf(ctx).registeredModules()).hasAtLeastOneElementOfType(EssentialsImmutableJacksonModule.class);
        });
    }

    @Test
    void an_explicit_true_puts_the_immutable_jackson_module_on_both_the_web_and_the_persistence_mapper() {
        contextRunner
                .withPropertyValues("essentials.immutable-jackson-module-enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(EssentialsImmutableJacksonModule.class);
                    assertThat(persistenceMapperOf(ctx).registeredModules()).hasAtLeastOneElementOfType(EssentialsImmutableJacksonModule.class);
                });
    }

    @Test
    void an_explicit_false_removes_the_immutable_jackson_module_from_both_and_leaves_the_wire_format_alone() {
        contextRunner
                .withPropertyValues("essentials.immutable-jackson-module-enabled=false")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(EssentialsImmutableJacksonModule.class);
                    var persistenceMapper = persistenceMapperOf(ctx);
                    assertThat(persistenceMapper.registeredModules()).noneMatch(EssentialsImmutableJacksonModule.class::isInstance);
                    assertThat(EssentialsObjectMappers.findWireFormatDeviations(persistenceMapper)).isEmpty();
                });
    }

    private static tools.jackson.databind.ObjectMapper persistenceMapperOf(org.springframework.context.ApplicationContext ctx) {
        return ((Jackson3JSONSerializer) ctx.getBean(JSONSerializer.class)).getObjectMapper();
    }

    @Test
    void the_fenced_lock_manager_instance_id_defaults_to_hostname_and_pid() {
        contextRunner.run(ctx -> assertThat(ctx.getBean(FencedLockManager.class).getLockManagerInstanceId())
                .isEqualTo(Network.hostName() + ":" + ProcessHandle.current().pid()));
    }

    @Test
    void the_fenced_lock_manager_instance_id_is_bound_from_properties() {
        contextRunner
                .withPropertyValues("essentials.fenced-lock-manager.instance-id=order-service-node-a")
                .run(ctx -> assertThat(ctx.getBean(FencedLockManager.class).getLockManagerInstanceId())
                        .isEqualTo("order-service-node-a"));
    }

    @Test
    void requiring_a_unit_of_work_for_enqueue_is_off_by_default_and_bound_from_properties() {
        contextRunner.run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).isRequireActiveUnitOfWorkForEnqueue()).isFalse());
        contextRunner
                .withPropertyValues("essentials.durable-queues.require-active-unit-of-work-for-enqueue=true")
                .run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).isRequireActiveUnitOfWorkForEnqueue()).isTrue());
    }

    @Test
    void the_claim_heartbeat_is_off_by_default_and_the_max_claim_refresh_duration_is_bound_from_properties() {
        // messageHandlingTimeout() reports the larger of the timeout (30 s by default) and the max claim refresh duration
        contextRunner.run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).messageHandlingTimeout()).as("heartbeat off").contains(Duration.ofSeconds(30)));
        contextRunner
                .withPropertyValues("essentials.durable-queues.max-claim-refresh-duration=2m")
                .run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).messageHandlingTimeout()).contains(Duration.ofMinutes(2)));
        contextRunner
                .withPropertyValues("essentials.durable-queues.max-claim-refresh-duration=0")
                .run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).messageHandlingTimeout()).as("heartbeat off").contains(Duration.ofSeconds(30)));
    }

    @Test
    void queue_change_notification_is_the_table_trigger_by_default_and_bound_from_properties() {
        contextRunner.run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).getChangeNotification()).isEqualTo(QueueChangeNotification.TABLE_TRIGGER));
        contextRunner
                .withPropertyValues("essentials.durable-queues.change-notification=after-commit")
                .run(ctx -> assertThat(ctx.getBean(PostgresqlDurableQueues.class).getChangeNotification()).isEqualTo(QueueChangeNotification.AFTER_COMMIT));
    }

    @Test
    void the_dead_letter_health_indicator_is_registered_by_default_and_reports_up() {
        contextRunner.run(ctx -> {
            assertThat(ctx).hasSingleBean(DurableQueuesHealthIndicator.class);

            var health = ctx.getBean(DurableQueuesHealthIndicator.class).health();
            assertThat(health.getStatus())
                    .as("no threshold is configured by default, so the indicator must never be able to fail a probe")
                    .isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry(DurableQueuesHealthIndicator.DETAIL_DEAD_LETTER_THRESHOLD, 0L)
                                           .containsKey(DurableQueuesHealthIndicator.DETAIL_TOTAL_DEAD_LETTER_MESSAGES);
        });
    }

    @Test
    void the_dead_letter_health_indicator_can_be_turned_off() {
        contextRunner
                .withPropertyValues("management.health.durable-queues.enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(DurableQueuesHealthIndicator.class));
    }

    @Test
    void the_dead_letter_threshold_is_bound_from_properties() {
        contextRunner
                .withPropertyValues("essentials.durable-queues.health.dead-letter-threshold=25",
                                    "essentials.durable-queues.health.cache-time-to-live=1s")
                .run(ctx -> {
                    var health = ctx.getBean(EssentialsComponentsProperties.class).getDurableQueues().getHealth();
                    assertThat(health.getDeadLetterThreshold()).isEqualTo(25L);
                    assertThat(health.getCacheTimeToLive()).isEqualTo(Duration.ofSeconds(1));

                    assertThat(ctx.getBean(DurableQueuesHealthIndicator.class).health().getDetails())
                            .containsEntry(DurableQueuesHealthIndicator.DETAIL_DEAD_LETTER_THRESHOLD, 25L);
                });
    }

    /**
     * The baseline for the optional-dependency scenarios below: run the same way, through a class loader over the full
     * test classpath, {@link OptionalLibrariesScenario} sees every bean it reports except the tracing interceptor, which
     * need a {@code Tracer} bean it never registers.
     */
    @Test
    void the_optional_libraries_scenario_sees_the_metrics_and_health_beans_with_every_optional_library_present() throws Throwable {
        try (var everything = WithoutJarsClassLoader.fromTestClasspathWithout("everything", List.of())) {
            assertThat(startTheStarterThrough(everything)).isEqualTo("durableQueuesMicrometerInterceptor,micrometerDurableQueueMessageObserver,durableQueuesHealthIndicator");
        }
    }

    /**
     * micrometer-tracing is an optional dependency, so an application without it - here one with Micrometer metrics, as
     * Actuator gives it - must start, just without the tracing interceptor. It did not while the interceptor's
     * {@code Tracer} and {@code Propagator} parameters sat on {@link EssentialsComponentsConfiguration} itself: introspecting the
     * auto-configuration failed with {@code NoClassDefFoundError: io/micrometer/tracing/Tracer}.
     */
    @Test
    void an_application_without_micrometer_tracing_starts_without_the_tracing_interceptor() throws Throwable {
        try (var withoutTracing = WithoutJarsClassLoader.withoutMicrometerTracing()) {
            assertThat(withoutTracing.hides("io.micrometer.tracing.Tracer")).isTrue();

            assertThat(startTheStarterThrough(withoutTracing)).isEqualTo("durableQueuesMicrometerInterceptor,micrometerDurableQueueMessageObserver,durableQueuesHealthIndicator");
        }
    }

    /**
     * micrometer-core is an optional dependency, so an application without any Micrometer library of its own - no
     * Actuator - must start, just without the metrics beans. It did not while {@link EssentialsComponentsConfiguration} named
     * {@code MeterRegistry} in its bean method signatures, directly or as {@code Optional<MeterRegistry>}: the context
     * failed with {@code NoClassDefFoundError} or {@code TypeNotPresentException} for
     * {@code io.micrometer.core.instrument.MeterRegistry}. micrometer-observation stays, as spring-context depends on it.
     */
    @Test
    void an_application_without_micrometer_starts_without_the_metrics_beans() throws Throwable {
        try (var withoutMicrometer = WithoutJarsClassLoader.withoutMicrometer()) {
            assertThat(withoutMicrometer.hides("io.micrometer.core.instrument.MeterRegistry")).isTrue();
            assertThat(withoutMicrometer.hides("io.micrometer.tracing.Tracer")).isTrue();

            assertThat(startTheStarterThrough(withoutMicrometer)).isEqualTo("durableQueuesHealthIndicator");
        }
    }

    /**
     * spring-boot-health is a {@code provided} dependency, so an application without it - Micrometer metrics but no
     * Actuator - must start, just without the health indicators. It did not while {@link EssentialsComponentsConfiguration} named
     * {@code HealthIndicator} in a bean method's return type: introspecting the auto-configuration failed with
     * {@code NoClassDefFoundError: org/springframework/boot/health/contributor/HealthIndicator}.
     */
    @Test
    void an_application_without_spring_boot_health_starts_without_the_health_indicators() throws Throwable {
        try (var withoutHealth = WithoutJarsClassLoader.withoutSpringBootHealth()) {
            assertThat(withoutHealth.hides("org.springframework.boot.health.contributor.HealthIndicator")).isTrue();

            assertThat(startTheStarterThrough(withoutHealth)).isEqualTo("durableQueuesMicrometerInterceptor,micrometerDurableQueueMessageObserver");
        }
    }

    private static Object startTheStarterThrough(WithoutJarsClassLoader classLoader) throws Throwable {
        return classLoader.runStatic(OptionalLibrariesScenario.class.getName(),
                                     "startTheStarter",
                                     postgreSQLContainer.getJdbcUrl(),
                                     postgreSQLContainer.getUsername(),
                                     postgreSQLContainer.getPassword());
    }
}
