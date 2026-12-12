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

import dk.trustworks.essentials.components.boot.autoconfigure.eventlog.EventLogAutoConfiguration;
import dk.trustworks.essentials.components.boot.autoconfigure.postgresql.EssentialsComponentsProperties;
import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.WorkflowActivity;
import dk.trustworks.essentials.components.workflows.persistence.*;
import dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgrade;
import org.slf4j.*;
import org.springframework.beans.factory.*;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.util.ClassUtils;

import java.util.*;

/**
 * Durable workflows on the event log, active with {@code essentials.workflows.enabled=true} once
 * {@code spring-boot-starter-postgresql-event-log} has built the {@link EventLog} and its event store. Builds on that
 * starter and never declares its beans again.
 * <ul>
 *     <li>{@link WorkflowRegistry}: the definitions named in {@code essentials.workflows.definitions} and those of every
 *     {@link WorkflowDefinitionRegistrar} bean, then every {@link WorkflowActivity @WorkflowActivity} bean, then every
 *     {@link WorkflowUpgrade} bean. A {@link WorkflowDefinition} bean is refused ({@link WorkflowDefinitionBeanGuard})</li>
 *     <li>{@link EventLogDurableWorkflows} (the {@link DurableWorkflows} bean) with the {@link DurableQueues} bean, the
 *     instances view, the schema ownership of {@code essentials.schema.mode}, meters when a MeterRegistry exists and
 *     signed activity tokens. It is an Essentials {@code Lifecycle}: the {@code LifecycleManager} starts it (its queue
 *     consumers and view) once the context is refreshed and stops it on shutdown</li>
 *     <li>{@link DurableWorkflowsSchemaContributor}, applied by the schema harness outside {@code create} mode</li>
 * </ul>
 */
@AutoConfiguration(after = EventLogAutoConfiguration.class,
                   afterName = "dk.trustworks.essentials.components.boot.autoconfigure.postgresql.EssentialsComponentsConfiguration")
@ConditionalOnClass({EventLogDurableWorkflows.class, EventLog.class})
@ConditionalOnProperty(prefix = "essentials.workflows", name = "enabled", havingValue = "true")
@ConditionalOnBean(EventLog.class)
@EnableConfigurationProperties({EssentialsDurableWorkflowsProperties.class, EssentialsComponentsProperties.class})
public class DurableWorkflowsAutoConfiguration {
    private static final Logger log = LoggerFactory.getLogger(DurableWorkflowsAutoConfiguration.class);

    @Bean
    static WorkflowDefinitionBeanGuard workflowDefinitionBeanGuard() {
        return new WorkflowDefinitionBeanGuard();
    }

    /**
     * Definitions first (property, then registrars), then activities, then upgrades: an upgrade names versions that
     * must already be registered.
     */
    @Bean
    @ConditionalOnMissingBean
    public WorkflowRegistry workflowRegistry(EssentialsDurableWorkflowsProperties properties,
                                             ObjectProvider<WorkflowDefinitionRegistrar> registrars,
                                             ListableBeanFactory beanFactory,
                                             ObjectProvider<WorkflowUpgrade> upgrades) {
        var registry = new WorkflowRegistry();
        var classLoader = beanFactory instanceof ConfigurableBeanFactory configurable ? configurable.getBeanClassLoader() : null;
        for (var className : properties.getDefinitions()) {
            registry.register(definitionClass(className.trim(), classLoader));
        }
        var definitions = new WorkflowDefinitionRegistrar.Definitions() {
            @Override
            public WorkflowDefinitionRegistrar.Definitions register(Class<? extends WorkflowDefinition<?, ?>> definitionClass) {
                registry.register(definitionClass);
                return this;
            }

            @Override
            public WorkflowDefinitionRegistrar.Definitions register(WorkflowDefinition<?, ?> definition) {
                registry.register(definition);
                return this;
            }
        };
        registrars.orderedStream().forEach(registrar -> registrar.registerDefinitions(definitions));
        beanFactory.getBeansWithAnnotation(WorkflowActivity.class).values().forEach(registry::registerActivity);
        upgrades.orderedStream().forEach(registry::registerUpgrade);
        if (registry.types().isEmpty()) {
            log.warn("Durable workflows are enabled but no workflow definition is registered: list them in essentials.workflows.definitions " +
                     "or register them from a WorkflowDefinitionRegistrar bean");
        }
        return registry;
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends WorkflowDefinition<?, ?>> definitionClass(String className, ClassLoader classLoader) {
        Class<?> type;
        try {
            type = ClassUtils.forName(className, classLoader);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalStateException("essentials.workflows.definitions names '" + className + "', which is not on the class path", e);
        }
        if (!WorkflowDefinition.class.isAssignableFrom(type)) {
            throw new IllegalStateException("essentials.workflows.definitions names '" + className + "', which is not a " + WorkflowDefinition.class.getName());
        }
        return (Class<? extends WorkflowDefinition<?, ?>>) type;
    }

    @Bean
    @ConditionalOnMissingBean
    public DurableWorkflowsSchemaContributor durableWorkflowsSchemaContributor() {
        return new DurableWorkflowsSchemaContributor();
    }

    @Bean
    @ConditionalOnMissingBean({EventLogDurableWorkflows.class, DurableWorkflows.class})
    public EventLogDurableWorkflows durableWorkflows(EssentialsDurableWorkflowsProperties properties,
                                                     EssentialsComponentsProperties componentsProperties,
                                                     WorkflowRegistry registry,
                                                     EventLog eventLog,
                                                     ConfigurableEventStore<?> eventStore,
                                                     DurableQueues durableQueues,
                                                     ObjectProvider<PageTransactionSource> pageTransactions,
                                                     ObjectProvider<DurableWorkflowsMeters> meters) {
        // Checked first: a missing key is a configuration error, reported before anything touches the database
        var tokenKeys = properties.getActivityTokens().toActivityTokenKeys();
        if (!(eventStore instanceof EventLogEventStore eventLogEventStore)) {
            throw new IllegalStateException("Durable workflows need the event log's EventLogEventStore, but the EventStore bean is a " +
                                            eventStore.getClass().getName() + "; remove the application's own EventStore bean or build EventLogDurableWorkflows yourself");
        }
        var builder = EventLogDurableWorkflows.builder()
                                              .setRegistry(registry)
                                              .setEventStore(eventLogEventStore)
                                              .setEventLog(eventLog)
                                              .setDurableQueues(durableQueues)
                                              // The event-log starter's page transactions: the Spring unit-of-work factory exposes no Jdbi
                                              .setPageTransactions(pageTransactions.getIfAvailable())
                                              .setSchemaOwnership(componentsProperties.getSchema().getMode().schemaOwnership())
                                              .setParallelConsumers(properties.getParallelConsumers())
                                              .setMaxTransitionAttempts(properties.getMaxTransitionAttempts())
                                              .setMaxConcurrentActivities(properties.getMaxConcurrentActivities())
                                              .setBackpressureDelay(properties.getBackpressureDelay())
                                              .setShutdownGracePeriod(properties.getShutdownGracePeriod())
                                              .setMaxScheduledPerTransition(properties.getMaxScheduledPerTransition())
                                              .setMaxPayloadBytes(properties.getMaxPayloadBytes())
                                              .setMaxHistoryEvents(properties.getMaxHistoryEvents())
                                              .setSnapshotEvery(properties.getSnapshotEvery())
                                              .setAllowMissingVersions(properties.isAllowMissingVersions())
                                              .setDeterminismVerification(properties.toDeterminismVerification())
                                              .setInstancesView(properties.getInstancesView().isEnabled())
                                              .setInstancesGaugeRefreshInterval(properties.getInstancesGaugeRefreshInterval());
        if (properties.getWorkerId() != null && !properties.getWorkerId().isBlank()) {
            builder.setWorkerId(properties.getWorkerId());
        }
        tokenKeys.ifPresentOrElse(keys -> {
                                      builder.setActivityTokenKeys(keys).setAcceptUnsignedTokens(properties.getActivityTokens().isAcceptUnsigned());
                                      // ActivityTokenKeys.toString() shows key ids only
                                      log.info("Durable workflows sign activity tokens with {} (accept unsigned: {})", keys, properties.getActivityTokens().isAcceptUnsigned());
                                  },
                                  () -> log.warn("Durable workflows activity token signing is switched off (essentials.workflows.activity-tokens.enabled=false): " +
                                                 "every activity token is accepted unverified"));
        meters.orderedStream().forEach(m -> m.apply(builder));
        return builder.build();
    }

    /**
     * The engine's meters ({@code MicrometerWorkflowMeters}) when Micrometer is on the class path and a MeterRegistry
     * bean exists
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class MicrometerMetersConfiguration {
        @Bean
        DurableWorkflowsMeters durableWorkflowsMicrometerMeters(ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries) {
            return builder -> {
                var registry = registries.getIfAvailable();
                if (registry != null) {
                    builder.setMeterRegistry(registry);
                }
            };
        }
    }
}
