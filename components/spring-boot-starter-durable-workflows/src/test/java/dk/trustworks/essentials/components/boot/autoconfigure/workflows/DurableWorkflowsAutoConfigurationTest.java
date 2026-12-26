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

import dk.trustworks.essentials.components.boot.autoconfigure.admin.workflows.DurableWorkflowsAdminAutoConfiguration;
import dk.trustworks.essentials.components.eventlog.EventLog;
import dk.trustworks.essentials.components.eventlog.PageTransactionSource;
import dk.trustworks.essentials.components.eventlog.processor.EventLogEventStore;
import dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues;
import dk.trustworks.essentials.components.foundation.schema.SchemaMode;
import dk.trustworks.essentials.shared.security.EssentialsSecurityProvider;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.api.DurableWorkflowsApi;
import dk.trustworks.essentials.components.workflows.persistence.*;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.beans.factory.config.CustomScopeConfigurer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.*;
import org.springframework.context.annotation.*;
import org.springframework.context.support.SimpleThreadScope;
import org.springframework.core.annotation.AliasFor;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;

import java.lang.annotation.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DurableWorkflowsAutoConfigurationTest {
    static final String SECRET = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    /** Infrastructure the event-log starter would provide, mocked; the engine is mocked too, since building it needs PostgreSQL */
    @Configuration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean
        EventLog eventLog() {
            return mock(EventLog.class);
        }

        @Bean
        DurableQueues durableQueues() {
            return mock(DurableQueues.class);
        }

        @Bean
        EventLogDurableWorkflows engine() {
            var engine = mock(EventLogDurableWorkflows.class);
            when(engine.queries()).thenReturn(mock(DurableWorkflowsQueries.class));
            return engine;
        }

        @Bean
        GreetingFlow.GreetActivity greetActivity() {
            return new GreetingFlow.GreetActivity(null);
        }

        @Bean
        WorkflowDefinitionRegistrar v2() {
            return definitions -> definitions.register(GreetingFlow.V2.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DefinitionBean {
        @Bean
        GreetingFlow greetingFlow() {
            return new GreetingFlow();
        }
    }

    public record Ping(String value) {
    }

    public record Pong(String value) {
    }

    /** Proxied by a class-based (CGLIB) proxy because of {@code @Transactional} on its method */
    @WorkflowActivity("Test.Transactional")
    public static class TransactionalActivity implements Activity<Ping, String> {
        @Override
        @Transactional
        public String execute(Ping request, ActivityContext ctx) {
            return "pong " + request.value();
        }
    }

    @WorkflowActivity("Test.JdkProxied")
    public static class JdkProxiedActivity implements Activity<Pong, String> {
        @Override
        public String execute(Pong request, ActivityContext ctx) {
            return "ping " + request.value();
        }
    }

    /** An application's own activity annotation, carrying {@code @WorkflowActivity} as a meta-annotation */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @WorkflowActivity("") // the value comes from the alias below
    public @interface AuditedActivity {
        @AliasFor(annotation = WorkflowActivity.class, attribute = "value")
        String value();
    }

    @AuditedActivity("Test.MetaAnnotated")
    public static class MetaAnnotatedActivity implements Activity<Ping, String> {
        @Override
        public String execute(Ping request, ActivityContext ctx) {
            return "meta " + request.value();
        }
    }

    /** Not annotated itself: inherits the activity of its superclass, as a test double that overrides one step does */
    public static class SubclassedActivity extends JdkProxiedActivity {
        @Override
        public String execute(Pong request, ActivityContext ctx) {
            return "sub " + request.value();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class UnproxiedActivities {
        @Bean
        MetaAnnotatedActivity metaAnnotatedActivity() {
            return new MetaAnnotatedActivity();
        }

        @Bean
        SubclassedActivity subclassedActivity() {
            return new SubclassedActivity();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class ProxiedActivities {
        static final AtomicInteger jdkInterceptions = new AtomicInteger();

        @Bean
        PlatformTransactionManager transactionManager() {
            var transactionManager = mock(PlatformTransactionManager.class);
            when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
            return transactionManager;
        }

        @Bean
        TransactionalActivity transactionalActivity() {
            return new TransactionalActivity();
        }

        /** A JDK proxy: implements Activity only, so neither the annotation nor the request type is on its class */
        @Bean
        Activity<?, ?> jdkProxiedActivity() {
            var factory = new ProxyFactory(new JdkProxiedActivity());
            factory.setInterfaces(Activity.class);
            factory.addAdvice((MethodInterceptor) invocation -> {
                jdkInterceptions.incrementAndGet();
                return invocation.proceed();
            });
            return (Activity<?, ?>) factory.getProxy();
        }
    }

    /** An {@link Activity} that is not a workflow activity (no annotation); counts its instances */
    public static class NotAWorkflowActivity implements Activity<Ping, String> {
        static final AtomicInteger instances = new AtomicInteger();

        public NotAWorkflowActivity() {
            instances.incrementAndGet();
        }

        @Override
        public String execute(Ping request, ActivityContext ctx) {
            return "not " + request.value();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class NonActivityBeans {
        @Bean
        @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
        NotAWorkflowActivity prototypeNotAWorkflowActivity() {
            return new NotAWorkflowActivity();
        }

        @Bean
        @Lazy
        NotAWorkflowActivity lazyNotAWorkflowActivity() {
            return new NotAWorkflowActivity();
        }
    }

    @WorkflowActivity("Test.Scoped")
    public static class ScopedActivity implements Activity<Ping, String> {
        @Override
        public String execute(Ping request, ActivityContext ctx) {
            return "scoped " + request.value();
        }
    }

    /** A scoped activity behind a class-based scoped proxy: the proxy and its {@code scopedTarget.} bean both carry the annotation */
    @Configuration(proxyBeanMethods = false)
    static class ScopedActivities {
        @Bean
        static CustomScopeConfigurer threadScope() {
            var configurer = new CustomScopeConfigurer();
            configurer.addScope("thread", new SimpleThreadScope());
            return configurer;
        }

        @Bean
        @Scope(value = "thread", proxyMode = ScopedProxyMode.TARGET_CLASS)
        ScopedActivity scopedActivity() {
            return new ScopedActivity();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
            .withUserConfiguration(Infrastructure.class)
            .withPropertyValues("essentials.workflows.enabled=true",
                                "essentials.workflows.definitions=" + GreetingFlow.class.getName(),
                                "essentials.workflows.activity-tokens.keys.k1=" + SECRET);

    static Throwable rootCause(Throwable failure) {
        assertThat(failure).as("the context should have failed to start").isNotNull();
        var cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    @Test
    void disabled_by_default() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
                                      .withUserConfiguration(Infrastructure.class)
                                      .run(ctx -> {
                                          assertThat(ctx).hasNotFailed();
                                          assertThat(ctx).doesNotHaveBean(WorkflowRegistry.class);
                                          assertThat(ctx).doesNotHaveBean(EssentialsDurableWorkflowsProperties.class);
                                      });
    }

    @Test
    void enabled_registers_definitions_from_the_property_and_registrars_and_the_activity_beans() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(WorkflowRegistry.class);
            assertThat(registry.types()).containsExactlyInAnyOrder(WorkflowType.of("GreetingFlow", 1), WorkflowType.of("GreetingFlow", 2));
            assertThat(registry.activity("Greeting.Greet")).isPresent();
            assertThat(ctx).hasSingleBean(DurableWorkflowsSchemaContributor.class);
            assertThat(ctx).hasSingleBean(DurableWorkflows.class);
        });
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void proxied_activity_beans_register_with_their_target_class_and_run_through_the_proxy() {
        ProxiedActivities.jdkInterceptions.set(0);
        runner.withUserConfiguration(ProxiedActivities.class).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(WorkflowRegistry.class);

            var transactional = registry.activity("Test.Transactional").orElseThrow();
            assertThat(transactional.requestType()).isEqualTo(Ping.class);
            assertThat(AopUtils.isCglibProxy(transactional.activity())).isTrue();
            assertThat(transactional.activity()).isSameAs(ctx.getBean(TransactionalActivity.class));
            assertThat(((Activity) transactional.activity()).execute(new Ping("a"), mock(ActivityContext.class))).isEqualTo("pong a");
            var transactionManager = ctx.getBean(PlatformTransactionManager.class);
            verify(transactionManager).getTransaction(any());
            verify(transactionManager).commit(any());

            var jdkProxied = registry.activity("Test.JdkProxied").orElseThrow();
            assertThat(jdkProxied.requestType()).isEqualTo(Pong.class);
            assertThat(AopUtils.isJdkDynamicProxy(jdkProxied.activity())).isTrue();
            assertThat(((Activity) jdkProxied.activity()).execute(new Pong("b"), mock(ActivityContext.class))).isEqualTo("ping b");
            assertThat(ProxiedActivities.jdkInterceptions).hasValue(1);

            assertThat(registry.activity("Greeting.Greet")).isPresent();
        });
    }

    @Test
    void activity_beans_without_the_annotation_are_not_instantiated() {
        NotAWorkflowActivity.instances.set(0);
        runner.withUserConfiguration(NonActivityBeans.class).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(WorkflowRegistry.class).activity("Greeting.Greet")).isPresent();
            assertThat(NotAWorkflowActivity.instances).hasValue(0);
        });
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void a_scoped_activity_bean_registers_once_as_its_scoped_proxy() {
        runner.withUserConfiguration(ScopedActivities.class).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var scoped = ctx.getBean(WorkflowRegistry.class).activity("Test.Scoped").orElseThrow();
            assertThat(scoped.requestType()).isEqualTo(Ping.class);
            assertThat(scoped.activity()).isSameAs(ctx.getBean("scopedActivity"));
            assertThat(AopUtils.isAopProxy(scoped.activity())).isTrue();
            assertThat(((Activity) scoped.activity()).execute(new Ping("a"), mock(ActivityContext.class))).isEqualTo("scoped a");
        });
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void unproxied_activity_beans_register_with_a_meta_annotation_or_an_inherited_one() {
        runner.withUserConfiguration(UnproxiedActivities.class).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(WorkflowRegistry.class);

            var meta = registry.activity("Test.MetaAnnotated").orElseThrow();
            assertThat(meta.requestType()).isEqualTo(Ping.class);
            assertThat(meta.activity()).isSameAs(ctx.getBean(MetaAnnotatedActivity.class));
            assertThat(((Activity) meta.activity()).execute(new Ping("a"), mock(ActivityContext.class))).isEqualTo("meta a");

            var inherited = registry.activity("Test.JdkProxied").orElseThrow();
            assertThat(inherited.requestType()).isEqualTo(Pong.class);
            assertThat(inherited.activity()).isSameAs(ctx.getBean(SubclassedActivity.class));
        });
    }

    @Test
    void the_engine_clock_is_the_single_clock_bean_and_several_are_ignored_with_one_info_line() {
        var clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        new ApplicationContextRunner().run(ctx -> assertThat(DurableWorkflowsAutoConfiguration.engineClock(ctx)).isNull());
        new ApplicationContextRunner().withBean("clock", Clock.class, () -> clock)
                                      .run(ctx -> assertThat(DurableWorkflowsAutoConfiguration.engineClock(ctx)).isSameAs(clock));

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DurableWorkflowsAutoConfiguration.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        var level = logger.getLevel();
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        try {
            new ApplicationContextRunner().withBean("clockA", Clock.class, () -> clock)
                                          .withBean("clockB", Clock.class, Clock::systemUTC)
                                          .run(ctx -> assertThat(DurableWorkflowsAutoConfiguration.engineClock(ctx)).isNull());
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).contains("clockA", "clockB");
        });
    }

    @Test
    void inactive_without_the_event_log() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
                                      .withPropertyValues("essentials.workflows.enabled=true")
                                      .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(WorkflowRegistry.class));
    }

    @Test
    void a_workflow_definition_bean_is_refused() {
        runner.withUserConfiguration(DefinitionBean.class)
              .run(ctx -> assertThat(rootCause(ctx.getStartupFailure())).hasMessageContaining("Bean 'greetingFlow'")
                                         .hasMessageContaining("must not be Spring beans"));
    }

    @Test
    void an_unknown_definition_class_is_refused() {
        runner.withPropertyValues("essentials.workflows.definitions=com.acme.Missing")
              .run(ctx -> assertThat(rootCause(ctx.getStartupFailure())).hasMessageContaining("com.acme.Missing"));
    }

    @Test
    void blank_definition_entries_are_skipped() {
        runner.withPropertyValues("essentials.workflows.definitions=" + GreetingFlow.class.getName() + ", ,")
              .run(ctx -> {
                  assertThat(ctx).hasNotFailed();
                  assertThat(ctx.getBean(WorkflowRegistry.class).types()).contains(WorkflowType.of("GreetingFlow", 1));
              });
    }

    @Test
    void properties_are_bound() {
        runner.withPropertyValues("essentials.workflows.parallel-consumers=7",
                                  "essentials.workflows.types.GreetingFlow.parallel-consumers=16",
                                  "essentials.workflows.max-concurrent-activities=9",
                                  "essentials.workflows.snapshot-every=0",
                                  "essentials.workflows.max-history-events=500",
                                  "essentials.workflows.max-scheduled-per-transition=11",
                                  "essentials.workflows.max-payload-bytes=2048",
                                  "essentials.workflows.allow-missing-versions=true",
                                  "essentials.workflows.verify-determinism=GreetingFlow",
                                  "essentials.workflows.shutdown-grace-period=5s",
                                  "essentials.workflows.instances-view.enabled=false",
                                  "essentials.workflows.instances-gauge-refresh-interval=1m",
                                  "essentials.workflows.max-transition-attempts=5",
                                  "essentials.workflows.backpressure-delay=2s",
                                  "essentials.workflows.worker-id=node-a")
              .run(ctx -> {
                  var p = ctx.getBean(EssentialsDurableWorkflowsProperties.class);
                  assertThat(p.getParallelConsumers()).isEqualTo(7);
                  assertThat(p.getTypes()).containsOnlyKeys("GreetingFlow");
                  assertThat(p.getTypes().get("GreetingFlow").getParallelConsumers()).isEqualTo(16);
                  assertThat(p.getMaxConcurrentActivities()).isEqualTo(9);
                  assertThat(p.getSnapshotEvery()).isZero();
                  assertThat(p.getMaxHistoryEvents()).isEqualTo(500);
                  assertThat(p.getMaxScheduledPerTransition()).isEqualTo(11);
                  assertThat(p.getMaxPayloadBytes()).isEqualTo(2048);
                  assertThat(p.isAllowMissingVersions()).isTrue();
                  assertThat(p.toDeterminismVerification().appliesTo(WorkflowName.of("GreetingFlow"))).isTrue();
                  assertThat(p.toDeterminismVerification().appliesTo(WorkflowName.of("Other"))).isFalse();
                  assertThat(p.getShutdownGracePeriod()).isEqualTo(Duration.ofSeconds(5));
                  assertThat(p.getInstancesView().isEnabled()).isFalse();
                  assertThat(p.getInstancesGaugeRefreshInterval()).isEqualTo(Duration.ofMinutes(1));
                  assertThat(p.getMaxTransitionAttempts()).isEqualTo(5);
                  assertThat(p.getBackpressureDelay()).isEqualTo(Duration.ofSeconds(2));
                  assertThat(p.getWorkerId()).isEqualTo("node-a");
              });
    }

    /** Infrastructure without an engine bean, so the starter's own durableWorkflows method runs */
    @Configuration(proxyBeanMethods = false)
    static class InfrastructureWithoutEngine {
        @Bean
        EventLog eventLog() {
            return mock(EventLog.class);
        }

        @Bean
        DurableQueues durableQueues() {
            return mock(DurableQueues.class);
        }

        @Bean
        EventLogEventStore eventStore() {
            return mock(EventLogEventStore.class);
        }

        /** What the event-log starter provides; durableWorkflows hands it to the builder */
        @Bean
        PageTransactionSource pageTransactions() {
            return mock(PageTransactionSource.class);
        }

        /** Applied by durableWorkflows after the property setters, so its value must win */
        @Bean
        DurableWorkflowsCustomizer parallelConsumersCustomizer() {
            return builder -> builder.setParallelConsumers(3);
        }
    }

    @Test
    void every_property_reaches_the_engine_builder_and_a_customizer_overrides_it() {
        // The builder is final and has no getters: the static builder() hands out a mock that records each setter
        var builder = mock(EventLogDurableWorkflows.Builder.class, RETURNS_SELF);
        var engine = mock(EventLogDurableWorkflows.class);
        when(builder.build()).thenReturn(engine);
        try (var engines = mockStatic(EventLogDurableWorkflows.class)) {
            engines.when(EventLogDurableWorkflows::builder).thenReturn(builder);
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
                    .withUserConfiguration(InfrastructureWithoutEngine.class)
                    .withPropertyValues("essentials.workflows.enabled=true",
                                        "essentials.workflows.definitions=" + GreetingFlow.class.getName(),
                                        "essentials.workflows.activity-tokens.keys.k1=" + SECRET,
                                        "essentials.workflows.activity-tokens.accept-unsigned=true",
                                        "essentials.workflows.parallel-consumers=7",
                                        "essentials.workflows.types.GreetingFlow.parallel-consumers=16",
                                        "essentials.workflows.max-transition-attempts=5",
                                        "essentials.workflows.max-concurrent-activities=9",
                                        "essentials.workflows.backpressure-delay=2s",
                                        "essentials.workflows.shutdown-grace-period=5s",
                                        "essentials.workflows.max-scheduled-per-transition=11",
                                        "essentials.workflows.max-payload-bytes=2048",
                                        "essentials.workflows.max-history-events=500",
                                        "essentials.workflows.snapshot-every=0",
                                        "essentials.workflows.allow-missing-versions=true",
                                        "essentials.workflows.verify-determinism=GreetingFlow",
                                        "essentials.workflows.instances-view.enabled=false",
                                        "essentials.workflows.instances-gauge-refresh-interval=1m",
                                        "essentials.workflows.worker-id=node-a",
                                        // Not the default mode, so a dropped setSchemaOwnership leaves the builder's own default and fails below
                                        "essentials.schema.mode=validate")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        assertThat(ctx.getBean(DurableWorkflows.class)).isSameAs(engine);
                        verify(builder).setRegistry(ctx.getBean(WorkflowRegistry.class));
                        verify(builder).setEventStore(ctx.getBean(EventLogEventStore.class));
                        verify(builder).setEventLog(ctx.getBean(EventLog.class));
                        verify(builder).setDurableQueues(ctx.getBean(DurableQueues.class));
                        verify(builder).setPageTransactions(ctx.getBean(PageTransactionSource.class));
                    });
        }
        verify(builder).setSchemaOwnership(SchemaMode.VALIDATE.schemaOwnership());
        verify(builder).setParallelConsumers(WorkflowName.of("GreetingFlow"), 16);
        verify(builder).setMaxTransitionAttempts(5);
        verify(builder).setMaxConcurrentActivities(9);
        verify(builder).setBackpressureDelay(Duration.ofSeconds(2));
        verify(builder).setShutdownGracePeriod(Duration.ofSeconds(5));
        verify(builder).setMaxScheduledPerTransition(11);
        verify(builder).setMaxPayloadBytes(2048);
        verify(builder).setMaxHistoryEvents(500);
        verify(builder).setSnapshotEvery(0);
        verify(builder).setAllowMissingVersions(true);
        verify(builder).setInstancesView(false);
        verify(builder).setInstancesGaugeRefreshInterval(Duration.ofMinutes(1));
        verify(builder).setWorkerId("node-a");
        verify(builder).setAcceptUnsignedTokens(true);
        verify(builder).setActivityTokenKeys(argThat(keys -> keys.keyIds().equals(List.of("k1"))));
        verify(builder).setDeterminismVerification(argThat(d -> d.appliesTo(WorkflowName.of("GreetingFlow")) && !d.appliesTo(WorkflowName.of("Other"))));

        // The property is applied first and the customizer second, so the customizer's value is the one the engine gets
        var order = inOrder(builder);
        order.verify(builder).setParallelConsumers(7);
        order.verify(builder).setParallelConsumers(3);
        order.verify(builder).build();
    }

    @Test
    void defaults_match_the_engine_builder() {
        var p = new EssentialsDurableWorkflowsProperties();
        assertThat(p.getMaxScheduledPerTransition()).isEqualTo(dk.trustworks.essentials.components.workflows.engine.TransitionLimits.DEFAULT_MAX_SCHEDULED_PER_TRANSITION);
        assertThat(p.getMaxPayloadBytes()).isEqualTo(dk.trustworks.essentials.components.workflows.engine.TransitionLimits.DEFAULT_MAX_PAYLOAD_BYTES);
        assertThat(p.getMaxHistoryEvents()).isEqualTo(dk.trustworks.essentials.components.workflows.engine.TransitionLimits.DEFAULT_MAX_HISTORY_EVENTS);
        assertThat(p.getSnapshotEvery()).isEqualTo(WorkflowSnapshots.DEFAULT_SNAPSHOT_EVERY);
        assertThat(p.getInstancesGaugeRefreshInterval()).isEqualTo(MicrometerWorkflowMeters.DEFAULT_INSTANCES_REFRESH_INTERVAL);
        assertThat(p.getParallelConsumers()).isEqualTo(EventLogDurableWorkflows.Builder.DEFAULT_PARALLEL_CONSUMERS);
        assertThat(p.getMaxTransitionAttempts()).isEqualTo(EventLogDurableWorkflows.Builder.DEFAULT_MAX_TRANSITION_ATTEMPTS);
        assertThat(p.getMaxConcurrentActivities()).isEqualTo(EventLogDurableWorkflows.Builder.DEFAULT_MAX_CONCURRENT_ACTIVITIES);
        assertThat(p.getBackpressureDelay()).isEqualTo(EventLogDurableWorkflows.Builder.DEFAULT_BACKPRESSURE_DELAY);
        assertThat(p.getShutdownGracePeriod()).isEqualTo(EventLogDurableWorkflows.Builder.DEFAULT_SHUTDOWN_GRACE_PERIOD);
        assertThat(p.getTypes()).as("no type overrides the global settings by default").isEmpty();
        assertThat(p.getActivityTokens().isEnabled()).isTrue();
        assertThat(p.toDeterminismVerification().appliesTo(WorkflowName.of("GreetingFlow"))).isFalse();
    }

    @Test
    void keys_are_bound_and_never_shown() {
        runner.withPropertyValues("essentials.workflows.activity-tokens.keys.k2=" + SECRET,
                                  "essentials.workflows.activity-tokens.current-key-id=k2",
                                  "essentials.workflows.activity-tokens.accept-unsigned=true")
              .run(ctx -> {
                  var tokens = ctx.getBean(EssentialsDurableWorkflowsProperties.class).getActivityTokens();
                  var keys = tokens.toActivityTokenKeys().orElseThrow();
                  assertThat(keys.current().keyId()).isEqualTo("k2");
                  assertThat(keys.keyIds()).containsExactlyInAnyOrder("k1", "k2");
                  assertThat(tokens.isAcceptUnsigned()).isTrue();
                  assertThat(tokens.toString() + ctx.getBean(EssentialsDurableWorkflowsProperties.class) + keys).doesNotContain(SECRET);
              });
    }

    @Test
    void properties_to_string_shows_every_bound_setting() {
        // Every setting gets a non-default value, so a field left out of toString() fails the assertion
        var properties = new EssentialsDurableWorkflowsProperties();
        properties.setEnabled(true);
        properties.setDefinitions(List.of("com.example.FlowA", "com.example.FlowB"));
        properties.setParallelConsumers(9);
        var busy = new EssentialsDurableWorkflowsProperties.TypeSettings();
        busy.setParallelConsumers(16);
        properties.setTypes(Map.of("Busy", busy));
        properties.setMaxTransitionAttempts(7);
        properties.setMaxConcurrentActivities(64);
        properties.setBackpressureDelay(Duration.ofMillis(123));
        properties.setShutdownGracePeriod(Duration.ofSeconds(45));
        properties.setMaxScheduledPerTransition(321);
        properties.setMaxPayloadBytes(4096);
        properties.setMaxHistoryEvents(5000);
        properties.setSnapshotEvery(25);
        properties.setAllowMissingVersions(true);
        properties.setVerifyDeterminism(List.of("GreetingFlow"));
        properties.setWorkerId("worker-a");
        properties.getInstancesView().setEnabled(false);
        properties.setInstancesGaugeRefreshInterval(Duration.ofSeconds(17));
        var tokens = properties.getActivityTokens();
        tokens.setEnabled(false);
        tokens.setCurrentKeyId("k2");
        var keys = new LinkedHashMap<String, String>();
        keys.put("k1", SECRET);
        keys.put("k2", SECRET);
        tokens.setKeys(keys);
        tokens.setAcceptUnsigned(true);

        assertThat(properties.toString()).contains("enabled=true",
                                                   "definitions=[com.example.FlowA, com.example.FlowB]",
                                                   "parallelConsumers=9",
                                                   "types={Busy=TypeSettings{parallelConsumers=16}}",
                                                   "maxTransitionAttempts=7",
                                                   "maxConcurrentActivities=64",
                                                   "backpressureDelay=PT0.123S",
                                                   "shutdownGracePeriod=PT45S",
                                                   "maxScheduledPerTransition=321",
                                                   "maxPayloadBytes=4096",
                                                   "maxHistoryEvents=5000",
                                                   "snapshotEvery=25",
                                                   "allowMissingVersions=true",
                                                   "verifyDeterminism=[GreetingFlow]",
                                                   "workerId=worker-a",
                                                   "instancesView=false",
                                                   "instancesGaugeRefreshInterval=PT17S",
                                                   "activityTokens=ActivityTokens{enabled=false, currentKeyId=k2, keyIds=[k1, k2], acceptUnsigned=true}")
                                         .doesNotContain(SECRET);
    }

    @Test
    void refuses_to_start_without_a_key() {
        // The real engine bean (not the mock) checks the key before it touches the database
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
                                      .withBean(EventLog.class, () -> mock(EventLog.class))
                                      .withBean(DurableQueues.class, () -> mock(DurableQueues.class))
                                      .withBean(dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore.class,
                                                () -> mock(dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore.class))
                                      .withPropertyValues("essentials.workflows.enabled=true")
                                      .run(ctx -> assertThat(rootCause(ctx.getStartupFailure()))
                                                                 .hasMessageContaining("no key is configured")
                                                                 .hasMessageContaining("essentials.workflows.activity-tokens.enabled=false"));
    }

    @Test
    void a_key_left_as_an_unresolved_placeholder_is_named() {
        // Spring Boot binds a map value whose placeholder it cannot resolve as the literal placeholder
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
                                      .withBean(EventLog.class, () -> mock(EventLog.class))
                                      .withBean(DurableQueues.class, () -> mock(DurableQueues.class))
                                      .withBean(dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore.class,
                                                () -> mock(dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore.class))
                                      .withPropertyValues("essentials.workflows.enabled=true",
                                                          "essentials.workflows.activity-tokens.keys.k1=${UNSET_ACTIVITY_TOKEN_KEY_FOR_TEST}")
                                      .run(ctx -> assertThat(rootCause(ctx.getStartupFailure()))
                                                                 .hasMessageContaining("essentials.workflows.activity-tokens.keys.k1")
                                                                 .hasMessageContaining("${UNSET_ACTIVITY_TOKEN_KEY_FOR_TEST}"));
    }

    @Test
    void an_event_store_that_is_not_the_event_logs_is_refused() {
        // A valid key, so the real engine bean gets past the key check to the EventStore check
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(DurableWorkflowsAutoConfiguration.class))
                                      .withBean(EventLog.class, () -> mock(EventLog.class))
                                      .withBean(DurableQueues.class, () -> mock(DurableQueues.class))
                                      .withBean(dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore.class,
                                                () -> mock(dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore.class))
                                      .withPropertyValues("essentials.workflows.enabled=true",
                                                          "essentials.workflows.activity-tokens.keys.k1=" + SECRET)
                                      .run(ctx -> assertThat(rootCause(ctx.getStartupFailure()))
                                                                 .hasMessageContaining("need the event log's EventLogEventStore")
                                                                 .hasMessageContaining("remove the application's own EventStore bean")
                                                                 .hasMessageNotContaining(SECRET));
    }

    @Test
    void two_keys_without_a_current_key_id_are_refused_naming_both() {
        var tokens = new EssentialsDurableWorkflowsProperties.ActivityTokens();
        tokens.setKeys(new LinkedHashMap<>(Map.of("k1", SECRET, "k2", SECRET)));
        assertThatThrownBy(tokens::toActivityTokenKeys).isInstanceOf(IllegalStateException.class)
                                                       .hasMessageContaining("essentials.workflows.activity-tokens.current-key-id")
                                                       .hasMessageContaining("k1")
                                                       .hasMessageContaining("k2")
                                                       .hasMessageNotContaining(SECRET);
    }

    @Test
    void a_current_key_id_that_names_no_configured_key_is_refused() {
        var tokens = new EssentialsDurableWorkflowsProperties.ActivityTokens();
        tokens.setKeys(new LinkedHashMap<>(Map.of("k1", SECRET)));
        tokens.setCurrentKeyId("k9");
        assertThatThrownBy(tokens::toActivityTokenKeys).isInstanceOf(IllegalStateException.class)
                                                       .hasMessageContaining("'k9' is not one of the keys")
                                                       .hasMessageContaining("k1")
                                                       .hasMessageNotContaining(SECRET);
    }

    @Test
    void signing_switched_off_needs_no_key() {
        var tokens = new EssentialsDurableWorkflowsProperties.ActivityTokens();
        tokens.setEnabled(false);
        assertThat(tokens.toActivityTokenKeys()).isEmpty();
    }

    @Test
    void the_admin_auto_configuration_picks_up_the_engine_and_registry() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DurableWorkflowsAdminAutoConfiguration.class, DurableWorkflowsAutoConfiguration.class))
                .withUserConfiguration(Infrastructure.class)
                .withBean(EssentialsSecurityProvider.class, () -> mock(EssentialsSecurityProvider.class))
                .withPropertyValues("essentials.workflows.enabled=true",
                                    "essentials.workflows.definitions=" + GreetingFlow.class.getName(),
                                    "essentials.workflows.activity-tokens.enabled=false")
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(DurableWorkflowsApi.class));
    }

    @Test
    void configuration_metadata_is_generated() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("META-INF/spring-configuration-metadata.json")) {
            assertThat(in).as("META-INF/spring-configuration-metadata.json (needs -proc:full)").isNotNull();
            var json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(json).contains("essentials.workflows.activity-tokens.keys", "essentials.workflows.definitions",
                                      "essentials.workflows.instances-view.enabled", "essentials.workflows.verify-determinism",
                                      "essentials.workflows.types");
        }
    }
}
