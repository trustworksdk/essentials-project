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


import com.fasterxml.jackson.annotation.*;
import dk.trustworks.essentials.shared.measurement.*;
import dk.trustworks.essentials.components.boot.autoconfigure.postgresql.EssentialsComponentsProperties.*;
import dk.trustworks.essentials.components.distributed.fencedlock.postgresql.*;
import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.fencedlock.api.*;
import dk.trustworks.essentials.components.foundation.interceptor.micrometer.*;
import dk.trustworks.essentials.components.foundation.jdbi.EssentialsQueryTagger;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.json.*;
import dk.trustworks.essentials.components.foundation.lifecycle.*;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.health.DurableQueuesHealthIndicator;
import dk.trustworks.essentials.components.foundation.messaging.queue.micrometer.MicrometerDurableQueueMessageObserver;
import dk.trustworks.essentials.components.foundation.messaging.queue.observability.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.api.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.micrometer.*;
import dk.trustworks.essentials.components.foundation.postgresql.*;
import dk.trustworks.essentials.components.foundation.schema.SchemaMode;
import dk.trustworks.essentials.components.foundation.postgresql.api.*;
import dk.trustworks.essentials.components.foundation.postgresql.stats.*;
import dk.trustworks.essentials.components.foundation.postgresql.micrometer.RecordSqlExecutionTimeLogger;
import dk.trustworks.essentials.components.foundation.postgresql.ttl.PostgresqlTTLManager;
import dk.trustworks.essentials.components.foundation.reactive.command.*;
import dk.trustworks.essentials.components.foundation.scheduler.*;
import dk.trustworks.essentials.components.foundation.scheduler.api.*;
import dk.trustworks.essentials.components.foundation.scheduler.executor.ExecutorScheduledJobRepository;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.*;
import dk.trustworks.essentials.components.foundation.transaction.spring.jdbi.SpringTransactionAwareJdbiUnitOfWorkFactory;
import dk.trustworks.essentials.components.foundation.ttl.TTLJobBeanPostProcessor;
import dk.trustworks.essentials.components.queue.postgresql.*;
import dk.trustworks.essentials.jackson.immutable.EssentialsImmutableJacksonModule;
import dk.trustworks.essentials.jackson.types.EssentialTypesJacksonModule;
import dk.trustworks.essentials.reactive.*;
import dk.trustworks.essentials.reactive.command.*;
import dk.trustworks.essentials.reactive.command.interceptor.CommandBusInterceptor;
import dk.trustworks.essentials.reactive.spring.ReactiveHandlersBeanPostProcessor;
import dk.trustworks.essentials.shared.security.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.postgres.PostgresPlugin;
import org.slf4j.*;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.*;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Postgresql focused Essentials Components auto configuration<br>
 * <br>
 * <u><b>Security:</b></u><br>
 * If you in your own Spring Boot application choose to override the Beans defined by this starter,
 * then you need to check the component document to learn about the Security implications of each configuration.
 * <br>
 * <u>{@link PostgresqlFencedLockManager}</u><br>
 * To support customization of {@link PostgresqlFencedLockManager} storage table name, the {@link EssentialsComponentsProperties#getFencedLockManager()}'s {@link FencedLockManagerProperties#setFencedLocksTableName(String)}
 * will be directly used in constructing SQL statements through string concatenation, which exposes the component to SQL injection attacks.<br>
 * <br>
 * It is the responsibility of the user of this component to sanitize the {@code fencedLocksTableName}
 * to ensure the security of all the SQL statements generated by this component. The {@link PostgresqlFencedLockStorage} component will
 * call the {@link PostgresqlUtil#checkIsValidTableOrColumnName(String)} method to validate the table name as a first line of defense.<br>
 * However, Essentials components as well as {@link PostgresqlUtil#checkIsValidTableOrColumnName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting SQL against SQL injection threats.<br>
 * <b>The responsibility for implementing protective measures against SQL Injection lies exclusively with the users/developers using the Essentials components and its supporting classes.</b><br>
 * Users must ensure thorough sanitization and validation of API input parameters, values, column names, function names, table names, and index names.<br>
 * Insufficient attention to these practices may leave the application vulnerable to SQL injection, potentially endangering the security and integrity of the database.<br>
 * <br>
 * It is highly recommended that the {@code fencedLocksTableName} value is only derived from a controlled and trusted source.<br>
 * To mitigate the risk of SQL injection attacks, external or untrusted inputs should never directly provide the {@code fencedLocksTableName} value.<br>
 * <b>Failure to adequately sanitize and validate this value could expose the application to SQL injection
 * vulnerabilities, compromising the security and integrity of the database.</b><br>
 * <br>
 * <u>{@link PostgresqlDurableQueues}</u><br>
 * To support customization of {@link PostgresqlDurableQueues} storage table name, the {@link EssentialsComponentsProperties#getDurableQueues()}'s {@link DurableQueuesProperties#setSharedQueueTableName(String)}
 * will be directly used in constructing SQL statements through string concatenation, which exposes the component to SQL injection attacks.<br>
 * It is the responsibility of the user of this component to sanitize the {@code sharedQueueTableName}
 * to ensure the security of all the SQL statements generated by this component. The {@link PostgresqlDurableQueues} component will
 * call the {@link PostgresqlUtil#checkIsValidTableOrColumnName(String)} method to validate the table name as a first line of defense.<br>
 * The {@link PostgresqlUtil#checkIsValidTableOrColumnName(String)} provides an initial layer of defense against SQL injection by applying naming conventions intended to reduce the risk of malicious input.<br>
 * However, Essentials components as well as {@link PostgresqlUtil#checkIsValidTableOrColumnName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting SQL against SQL injection threats.<br>
 * <b>The responsibility for implementing protective measures against SQL Injection lies exclusively with the users/developers using the Essentials components and its supporting classes.</b><br>
 * Users must ensure thorough sanitization and validation of API input parameters, values, column names, function names, table names, and index names.<br>
 * Insufficient attention to these practices may leave the application vulnerable to SQL injection, potentially endangering the security and integrity of the database.<br>
 * <br>
 * It is highly recommended that the {@code sharedQueueTableName} value is only derived from a controlled and trusted source.<br>
 * To mitigate the risk of SQL injection attacks, external or untrusted inputs should never directly provide the {@code sharedQueueTableName} value.<br>
 * <b>Failure to adequately sanitize and validate this value could expose the application to SQL injection
 * vulnerabilities, compromising the security and integrity of the database.</b>
 *
 * @see dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues
 * @see dk.trustworks.essentials.components.distributed.fencedlock.postgresql.PostgresqlFencedLockManager
 * @see dk.trustworks.essentials.components.distributed.fencedlock.postgresql.PostgresqlFencedLockStorage
 * @see MultiTableChangeListener
 */
// Ordered after Spring Boot's Micrometer auto-configurations, so the @ConditionalOnBean checks for Tracer, Propagator,
// ObservationRegistry and MeterRegistry see the beans those create. Named, not referenced: they are optional (provided).
@AutoConfiguration(afterName = {
        "org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration",
        "org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration",
        "org.springframework.boot.micrometer.tracing.autoconfigure.NoopTracerAutoConfiguration",
        "org.springframework.boot.micrometer.tracing.brave.autoconfigure.BraveAutoConfiguration",
        "org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"
})
@EnableConfigurationProperties(EssentialsComponentsProperties.class)
public class EssentialsComponentsConfiguration {
    public static final Logger log = LoggerFactory.getLogger(EssentialsComponentsConfiguration.class);

    /**
     * Auto-registers any {@link CommandHandler} with the single {@link CommandBus} bean found<br>
     * AND auto-registers any {@link EventHandler} with all {@link EventBus} beans found
     *
     * @return the {@link ReactiveHandlersBeanPostProcessor} bean
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "essentials", name = "reactive-bean-post-processor-enabled", havingValue = "true", matchIfMissing = true)
    public static ReactiveHandlersBeanPostProcessor reactiveHandlersBeanPostProcessor() {
        return new ReactiveHandlersBeanPostProcessor();
    }


    /**
     * Essential Jackson module which adds support for serializing and deserializing any Essentials types, including
     * {@code Map} keys of a {@code SingleValueType} (the module registers its own key deserializers, so no
     * {@code keyUsing} annotation is needed).
     * <p>
     * Published as a bean so Spring Boot adds it to the application's auto-configured (web) {@code JsonMapper}. The
     * Essentials persistence {@link JSONSerializer} does not pick it up from here - see {@link #jsonSerializer(EssentialsComponentsProperties)}.
     *
     * @return the Essential Jackson module which adds support for serializing and deserializing any Essentials types
     */
    @Bean
    @ConditionalOnMissingBean
    public EssentialTypesJacksonModule essentialJacksonModule() {
        return new EssentialTypesJacksonModule();
    }

    /**
     * Essential Immutable Jackson module which adds support for serializing and deserializing objects with no {@link JsonCreator} or a default constructor
     * <p>
     * Published as a bean so Spring Boot adds it to the application's auto-configured (web) {@code JsonMapper}, and
     * therefore created only when {@code essentials.immutable-jackson-module-enabled=true} is set <em>explicitly</em>
     * (the 0.60.0 behaviour). On the web mapper the module changes HTTP request binding: a request body Jackson cannot
     * construct gets its fields left {@code null} through Objenesis instead of failing with a 400. The property's
     * default {@code true} applies to the persistence {@link JSONSerializer} only - see {@link #jsonSerializer(EssentialsComponentsProperties)}.
     *
     * @return the Essential Immutable Jackson module which adds support for serializing and deserializing objects with no {@link JsonCreator} or a default constructor
     */
    @Bean
    @ConditionalOnClass(name = "org.objenesis.ObjenesisStd")
    // No matchIfMissing: the default true is the persistence mapper's, not the web mapper's (N-11)
    @ConditionalOnProperty(prefix = "essentials", name = "immutable-jackson-module-enabled", havingValue = "true")
    @ConditionalOnMissingBean
    public EssentialsImmutableJacksonModule essentialsImmutableJacksonModule() {
        return new EssentialsImmutableJacksonModule();
    }

    /**
     * {@link Jdbi} is the JDBC API used by the all the Postgresql specific components such as
     * PostgresqlEventStore, {@link PostgresqlFencedLockManager} and {@link PostgresqlDurableQueues}
     *
     * @param dataSource the Spring managed datasource
     * @return the {@link Jdbi} instance
     */
    @Bean
    @ConditionalOnMissingBean
    public Jdbi jdbi(DataSource dataSource,
                     EssentialsComponentsProperties properties,
                     BeanFactory beanFactory) {
        var jdbi = Jdbi.create(new TransactionAwareDataSourceProxy(dataSource));
        jdbi.installPlugin(new PostgresPlugin());
        if (properties.getMetrics().getSql().isEnabled()) {
            EssentialsQueryTagger.tagQueries(jdbi);
            jdbi.setSqlLogger(new RecordSqlExecutionTimeLogger(measurementTakerFor(beanFactory,
                                                                                  properties.getMetrics().getSql().isEnabled(),
                                                                                  properties.getMetrics().getSql().toLogThresholds(),
                                                                                  RecordSqlExecutionTimeLogger.class),
                                                               properties.getTracingProperties().getModuleTag())
                             );
        } else {
            jdbi.setSqlLogger(new SqlExecutionTimeLogger());
        }

        return jdbi;
    }

    /**
     * Define the {@link SpringTransactionAwareJdbiUnitOfWorkFactory}, but only if an EventStore specific variant isn't on the classpath.<br>
     * The {@link SpringTransactionAwareJdbiUnitOfWorkFactory} supports joining {@link UnitOfWork}'s
     * with the underlying Spring managed Transaction (i.e. supports methods annotated with @Transactional)
     *
     * @param jdbi               the jdbi instance
     * @param transactionManager the Spring Transactional manager as we allow Spring to demarcate the transaction
     * @return The {@link SpringTransactionAwareJdbiUnitOfWorkFactory}
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnMissingClass("dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.spring.SpringTransactionAwareEventStoreUnitOfWorkFactory")
    public HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory(Jdbi jdbi,
                                                                                           PlatformTransactionManager transactionManager,
                                                                                           EssentialsComponentsProperties properties) {
        var unitOfWorkFactory = new SpringTransactionAwareJdbiUnitOfWorkFactory(jdbi, transactionManager);
        unitOfWorkFactory.setTransactionIsolation(properties.getUnitOfWork().getTransactionIsolation());
        return unitOfWorkFactory;
    }

    /**
     * The {@link PostgresqlFencedLockManager} that coordinates distributed locks
     *
     * @param jdbi              the jbdi instance
     * @param unitOfWorkFactory the {@link UnitOfWorkFactory} for coordinating {@link UnitOfWork}/Transactions
     * @param eventBus          the {@link EventBus} where {@link FencedLockEvents} are published
     * @param properties        the auto configure properties
     * @return The {@link PostgresqlFencedLockManager}
     */
    @Bean
    @ConditionalOnMissingBean
    public FencedLockManager fencedLockManager(Jdbi jdbi,
                                               HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory,
                                               EventBus eventBus,
                                               EssentialsComponentsProperties properties) {
        var builder = PostgresqlFencedLockManager.builder()
                                          .setJdbi(jdbi)
                                          .setUnitOfWorkFactory(unitOfWorkFactory)
                                          .setLockManagerInstanceId(properties.getFencedLockManager().getInstanceId())
                                          .setLockTimeOut(properties.getFencedLockManager().getLockTimeOut())
                                          .setLockConfirmationInterval(properties.getFencedLockManager().getLockConfirmationInterval())
                                          .setFencedLocksTableName(properties.getFencedLockManager().getFencedLocksTableName())
                                          .setReleaseAcquiredLocksInCaseOfIOExceptionsDuringLockConfirmation(properties.getFencedLockManager().isReleaseAcquiredLocksInCaseOfIOExceptionsDuringLockConfirmation())
                                          .setSpreadLocks(properties.getFencedLockManager().isSpreadLocks())
                                          .setSpreadLocksAcquireGrace(properties.getFencedLockManager().getSpreadLocksAcquireGrace())
                                          .setSpreadLocksRebalanceInterval(properties.getFencedLockManager().getSpreadLocksRebalanceInterval())
                                          .setEventBus(eventBus)
                                          .setSchemaOwnership(properties.getSchema().getMode().schemaOwnership());
        // Started at once in the create mode, as it always was. Otherwise the lifecycle manager starts it, after the
        // schema harness has run: its lock-confirmation thread reads the lock table straight away
        return properties.getSchema().getMode() == SchemaMode.CREATE ? builder.buildAndStart() : builder.build();
    }

    /**
     * The {@link PostgresqlDurableQueues} that handles messaging and supports the {@link Inboxes}/{@link Outboxes} implementations
     *
     * @param unitOfWorkFactory                the {@link UnitOfWorkFactory}
     * @param jsonSerializer                   the {@link JSONSerializer} responsible for serializing Message payloads
     * @param optionalMultiTableChangeListener the optional {@link MultiTableChangeListener}
     * @param properties                       the auto configure properties
     * @return the {@link PostgresqlDurableQueues}
     */
    @Bean
    @ConditionalOnMissingBean
    public DurableQueues durableQueues(HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory,
                                       JSONSerializer jsonSerializer,
                                       Optional<MultiTableChangeListener<TableChangeNotification>> optionalMultiTableChangeListener,
                                       EssentialsComponentsProperties properties,
                                       List<DurableQueuesInterceptor> durableQueuesInterceptors,
                                       List<DurableQueueMessageObserver> durableQueueMessageObservers) {
        var durableQueuesBuilder = PostgresqlDurableQueues.builder();
        if (properties.getDurableQueues().getConsumerStopTimeout() != null) {
            durableQueuesBuilder.setConsumerStopTimeout(properties.getDurableQueues().getConsumerStopTimeout());
        }
        if (properties.getDurableQueues().getMaxClaimRefreshDuration() != null) {
            durableQueuesBuilder.setMaxClaimRefreshDuration(properties.getDurableQueues().getMaxClaimRefreshDuration());
        }
        var durableQueues = durableQueuesBuilder
                                                   .setSchemaOwnership(properties.getSchema().getMode().schemaOwnership())
                                                   .setMessageObserver(DurableQueueMessageObserver.composite(durableQueueMessageObservers))
                                                   .setUnitOfWorkFactory(unitOfWorkFactory)
                                                   .setMessageHandlingTimeout(properties.getDurableQueues().getMessageHandlingTimeout())
                                                   .setJsonSerializer(jsonSerializer)
                                                   .setSharedQueueTableName(properties.getDurableQueues().getSharedQueueTableName())
                                                   .setMultiTableChangeListener(optionalMultiTableChangeListener.orElse(null))
                                                   .setUseCentralizedMessageFetcher(properties.getDurableQueues().isUseCentralizedMessageFetcher())
                                                   .setCentralizedMessageFetcherPollingInterval(properties.getDurableQueues().getCentralizedMessageFetcherPollingInterval())
                                                   .setUseBatchedFetch(properties.getDurableQueues().isUseBatchedFetch())
                                                   .setBatchedFetchSwitchThreshold(properties.getDurableQueues().getBatchedFetchSwitchThreshold())
                                                   .setBatchedFetchWarnRowsThreshold(properties.getDurableQueues().getBatchedFetchWarnRowsThreshold())
                                                   .setOrderedClaimSkipRecheckInterval(properties.getDurableQueues().getOrderedClaimSkipRecheckInterval())
                                                   .setRequireActiveUnitOfWorkForEnqueue(properties.getDurableQueues().isRequireActiveUnitOfWorkForEnqueue())
                                                   .setChangeNotification(properties.getDurableQueues().getChangeNotification())
                                                   .setQueuePollingOptimizerFactory(consumeFromQueue -> new SimpleQueuePollingOptimizer(consumeFromQueue,
                                                                                                                                        (long) (consumeFromQueue.getPollingInterval().toMillis() *
                                                                                                                                                                      properties.getDurableQueues()
                                                                                                                                                                                .getPollingDelayIntervalIncrementFactor()),
                                                                                                                                        properties.getDurableQueues()
                                                                                                                                                                        .getMaxPollingInterval()
                                                                                                                                                                        .toMillis()
                                                   ))
                                                    .setCentralizedQueuePollingOptimizerFactory(queueName -> new CentralizedQueuePollingOptimizer(queueName,
                                                            properties.getDurableQueues().getCentralizedMessageFetcherPollingInterval().toMillis(),
                                                            properties.getDurableQueues().getMaxPollingInterval().toMillis(),
                                                            properties.getDurableQueues().getCentralizedPollingDelayBackOffFactor(),
                                                            0.1
                                                    ))
                                                    .build();
        durableQueues.addInterceptors(durableQueuesInterceptors);
        return durableQueues;
    }

    /**
     * The in-memory replacement for the queue statistics feature removed in 0.60.
     * <p>
     * The dependency direction is deliberately the reverse of the old one: the registry is created first and the
     * queue is handed an observer that writes into it. Statistics no longer receive the queue and then run
     * {@code CREATE TRIGGER} on its table, so enabling them is a configuration change rather than a schema
     * migration.
     */
    @Bean
    @ConditionalOnMissingBean
    public QueueStatisticsRegistry queueStatisticsRegistry() {
        return new QueueStatisticsRegistry();
    }

    @Bean
    @ConditionalOnMissingBean(StatisticsCollectingDurableQueueMessageObserver.class)
    public StatisticsCollectingDurableQueueMessageObserver statisticsCollectingDurableQueueMessageObserver(QueueStatisticsRegistry queueStatisticsRegistry) {
        return new StatisticsCollectingDurableQueueMessageObserver(queueStatisticsRegistry);
    }

    /**
     * The {@link MultiTableChangeListener} that fans PostgreSQL LISTEN/NOTIFY out to the event store and the queues.<br>
     * Its LISTEN connection is borrowed from the application's pool for as long as it polls, unless
     * {@code essentials.multi-table-change-listener.dedicated-connection=true}: then it opens its own, outside the pool,
     * from the same {@link JdbcConnectionDetails} (URL, user name and password) Spring Boot built the pool from.
     */
    @Bean
    @ConditionalOnMissingBean
    public MultiTableChangeListener<TableChangeNotification> multiTableChangeListener(Jdbi jdbi,
                                                                                      JSONSerializer jsonSerializer,
                                                                                      EventBus eventBus,
                                                                                      EssentialsComponentsProperties properties,
                                                                                      ObjectProvider<JdbcConnectionDetails> jdbcConnectionDetails) {
        var listenerProperties = properties.getMultiTableChangeListener();
        var builder = MultiTableChangeListener.builder()
                                              .setJdbi(jdbi)
                                              .setJsonSerializer(jsonSerializer)
                                              .setEventBus(eventBus)
                                              .setPollingInterval(listenerProperties.getPollingInterval())
                                              .setFilterDuplicateNotifications(listenerProperties.isFilterDuplicateNotifications());
        if (listenerProperties.isDedicatedConnection()) {
            var connectionDetails = jdbcConnectionDetails.getIfAvailable();
            if (connectionDetails == null) {
                throw new IllegalStateException("essentials.multi-table-change-listener.dedicated-connection=true needs the database's JDBC URL, " +
                                                        "but there is no JdbcConnectionDetails bean (normally created from spring.datasource.url). " +
                                                        "Set spring.datasource.url, or define your own MultiTableChangeListener bean using MultiTableChangeListener.builder().setListenerDataSource(...)");
            }
            builder.setListenerDataSource(new DriverManagerDataSource(connectionDetails.getJdbcUrl(),
                                                                      connectionDetails.getUsername(),
                                                                      connectionDetails.getPassword()));
        }
        return builder.build();
    }

    /**
     * The {@link Inboxes} instance using the provided {@link DurableQueues} implementation for message durability and retry
     *
     * @param durableQueues     the {@link DurableQueues} implementation responsible for message durability and retry
     * @param fencedLockManager the distributed locks manager for controlling message consumption across different nodes
     * @return the {@link Inboxes} instance using the provided {@link DurableQueues} implementation for message durability and retry
     */
    @Bean
    @ConditionalOnMissingBean
    public Inboxes inboxes(DurableQueues durableQueues,
                           FencedLockManager fencedLockManager) {
        return Inboxes.durableQueueBasedInboxes(durableQueues,
                                                fencedLockManager);
    }

    /**
     * The {@link Outboxes} instance using the provided {@link DurableQueues} implementation for message durability and retry
     *
     * @param durableQueues     the {@link DurableQueues} implementation responsible for message durability and retry
     * @param fencedLockManager the distributed locks manager for controlling message consumption across different nodes
     * @return the {@link Outboxes} instance using the provided {@link DurableQueues} implementation for message durability and retry
     */
    @Bean
    @ConditionalOnMissingBean
    public Outboxes outboxes(DurableQueues durableQueues,
                             FencedLockManager fencedLockManager) {
        return Outboxes.durableQueueBasedOutboxes(durableQueues,
                                                  fencedLockManager);
    }

    @Bean("essentialsCommandBus")
    @ConditionalOnMissingBean
    public DurableLocalCommandBus commandBus(DurableQueues durableQueues,
                                             UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory,
                                             Optional<QueueName> optionalCommandQueueName,
                                             Optional<RedeliveryPolicy> optionalCommandQueueRedeliveryPolicy,
                                             Optional<SendAndDontWaitErrorHandler> optionalSendAndDontWaitErrorHandler,
                                             List<CommandBusInterceptor> commandBusInterceptors,
                                             EssentialsComponentsProperties properties) {
        var durableCommandBusBuilder = DurableLocalCommandBus.builder()
                                                             .setDurableQueues(durableQueues);
        durableCommandBusBuilder.setParallelSendAndDontWaitConsumers(properties.getReactive().getCommandBusParallelSendAndDontWaitConsumers());
        optionalCommandQueueName.ifPresent(durableCommandBusBuilder::setCommandQueueName);
        optionalCommandQueueRedeliveryPolicy.ifPresent(durableCommandBusBuilder::setCommandQueueRedeliveryPolicy);
        optionalSendAndDontWaitErrorHandler.ifPresent(durableCommandBusBuilder::setSendAndDontWaitErrorHandler);
        durableCommandBusBuilder.addInterceptors(commandBusInterceptors);
        if (commandBusInterceptors.stream().noneMatch(commandBusInterceptor -> UnitOfWorkControllingCommandBusInterceptor.class.isAssignableFrom(commandBusInterceptor.getClass()))) {
            durableCommandBusBuilder.addInterceptors(new UnitOfWorkControllingCommandBusInterceptor(unitOfWorkFactory));
        }
        return durableCommandBusBuilder.build();
    }

    /**
     * Configure the {@link EventBus} to use for all event handlers
     *
     * @param onErrorHandler the error handler which will be called if any asynchronous subscriber/consumer fails to handle an event
     * @param properties     The configuration properties
     * @return the {@link EventBus} to use for all event handlers
     */
    @Bean("essentialsEventBus")
    @ConditionalOnMissingClass("dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.bus.EventStoreEventBus")
    @ConditionalOnMissingBean
    public EventBus eventBus(Optional<OnErrorHandler> onErrorHandler, EssentialsComponentsProperties properties) {
        var localEventBusBuilder = LocalEventBus.builder()
                                                .busName("default")
                                                .overflowMaxRetries(properties.getReactive().getOverflowMaxRetries())
                                                .parallelThreads(properties.getReactive().getEventBusParallelThreads())
                                                .backpressureBufferSize(properties.getReactive().getEventBusBackpressureBufferSize())
                                                .queuedTaskCapFactor(properties.getReactive().getQueuedTaskCapFactor());
        onErrorHandler.ifPresent(localEventBusBuilder::onErrorHandler);
        return localEventBusBuilder.build();
    }

    /**
     * {@link JSONSerializer} responsible for serializing/deserializing the raw Java events to and from JSON
     * (including handling {@link DurableQueues} message payload serialization and deserialization), with the canonical
     * Essentials mapper configuration from {@link EssentialsObjectMappers}.
     * <p>
     * {@code JacksonModule} beans in the {@link ApplicationContext} are deliberately <em>not</em> collected: those are
     * usually registered for the web layer, and adding them here would silently change the persisted JSON format. An
     * application that needs extra modules for persistence defines its own {@link JSONSerializer} bean, which this
     * backs off from.
     * <p>
     * {@code EssentialsImmutableJacksonModule} is registered on this mapper unless
     * {@code essentials.immutable-jackson-module-enabled=false} (default {@code true}). That changes nothing that is
     * written, only what can be read: without it a type Jackson cannot construct fails to deserialize instead of being
     * instantiated through Objenesis. The web mapper gets the module only with an explicit {@code true} - see
     * {@link #essentialsImmutableJacksonModule()}.
     *
     * @param properties the auto configure properties
     * @return the {@link JSONSerializer} responsible for serializing/deserializing the raw Java events to and from JSON
     */
    @Bean
    @ConditionalOnMissingClass("dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.JSONEventSerializer")
    @ConditionalOnMissingBean
    public JSONSerializer jsonSerializer(EssentialsComponentsProperties properties) {
        return EssentialsObjectMappers.createJSONSerializer(properties.isImmutableJacksonModuleEnabled());
    }

    /**
     * The {@link LifecycleManager} that handles starting and stopping life cycle beans
     *
     * @param properties the auto configure properties
     * @return the {@link LifecycleManager}
     */
    @Bean
    @ConditionalOnMissingBean
    public LifecycleManager lifecycleController(EssentialsComponentsProperties properties) {
        // The emit mode only writes the schema script: nothing may consume, poll or subscribe against a database that
        // does not have the schema yet
        return new DefaultLifecycleManager(this::onContextRefreshedEvent,
                                           properties.getLifeCycles().isStartLifeCycles() && properties.getSchema().getMode() != SchemaMode.EMIT,
                                           properties.getLifeCycles().getShutdownTimeout());
    }

    private void onContextRefreshedEvent(ApplicationContext applicationContext) {
        var callbacks = applicationContext.getBeansOfType(JdbiConfigurationCallback.class).values();
        if (!callbacks.isEmpty()) {
            var jdbi = applicationContext.getBean(Jdbi.class);
            callbacks.forEach(configureJdbiCallback -> {
                log.info("Calling {}: {}",
                         JdbiConfigurationCallback.class.getSimpleName(),
                         configureJdbiCallback.getClass().getName());
                configureJdbiCallback.configure(jdbi);
            });
        }
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.boot.devtools.restart.RestartScope")
    public SpringBootDevToolsClassLoaderChangeContextRefreshedListener contextRefreshedListener(JSONSerializer jsonSerializer) {
        return new SpringBootDevToolsClassLoaderChangeContextRefreshedListener(jsonSerializer);
    }

    private static class SpringBootDevToolsClassLoaderChangeContextRefreshedListener {
        private static final Logger         log = LoggerFactory.getLogger(SpringBootDevToolsClassLoaderChangeContextRefreshedListener.class);
        private final        JSONSerializer jsonSerializer;

        public SpringBootDevToolsClassLoaderChangeContextRefreshedListener(JSONSerializer jsonSerializer) {
            this.jsonSerializer = requireNonNull(jsonSerializer, "No jsonSerializer provided");
        }

        @EventListener
        public void handleContextRefresh(ContextRefreshedEvent event) {
            log.info("Updating the '{}'s ClassLoader to {} from {}",
                     jsonSerializer.getClass().getSimpleName(),
                     event.getApplicationContext().getClassLoader(),
                     jsonSerializer.getClassLoader());
            jsonSerializer.setClassLoader(event.getApplicationContext().getClassLoader());
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public RecordExecutionTimeMessageHandlerInterceptor measurementMessageHandlerInterceptor(EssentialsComponentsProperties properties,
                                                                                             BeanFactory beanFactory) {
        return new RecordExecutionTimeMessageHandlerInterceptor(measurementTakerFor(beanFactory,
                                                                                properties.getMetrics().getMessageHandler().isEnabled(),
                                                                                properties.getMetrics().getMessageHandler().toLogThresholds(),
                                                                                RecordExecutionTimeMessageHandlerInterceptor.class),
                                                           properties.getTracingProperties().getModuleTag());
    }

    @Bean
    @ConditionalOnMissingBean
    public RecordExecutionTimeCommandBusInterceptor measurementCommandBusInterceptor(EssentialsComponentsProperties properties,
                                                                                     BeanFactory beanFactory) {
        return new RecordExecutionTimeCommandBusInterceptor(measurementTakerFor(beanFactory,
                                                                            properties.getMetrics().getCommandBus().isEnabled(),
                                                                            properties.getMetrics().getCommandBus().toLogThresholds(),
                                                                            RecordExecutionTimeCommandBusInterceptor.class),
                                                       properties.getTracingProperties().getModuleTag());
    }

    @Bean
    @ConditionalOnMissingBean
    public RecordExecutionTimeDurableQueueInterceptor measurementDurableQueuesInterceptor(EssentialsComponentsProperties properties,
                                                                                          BeanFactory beanFactory) {
        return new RecordExecutionTimeDurableQueueInterceptor(measurementTakerFor(beanFactory,
                                                                              properties.getMetrics().getDurableQueues().isEnabled(),
                                                                              properties.getMetrics().getDurableQueues().toLogThresholds(),
                                                                              RecordExecutionTimeDurableQueueInterceptor.class),
                                                         properties.getTracingProperties().getModuleTag());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "essentials.scheduler", name = "enabled", havingValue = "true")
    public EssentialsScheduler essentialsScheduler(HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory,
                                                   FencedLockManager fencedLockManager,
                                                   EssentialsComponentsProperties properties) {
        return new DefaultEssentialsScheduler(unitOfWorkFactory, fencedLockManager, properties.getScheduler().getNumberOfThreads(),
                                              properties.getSchema().getMode().schemaOwnership());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(EssentialsScheduler.class)
    public PostgresqlTTLManager postgresqlTTLManager(HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory,
                                                     EssentialsScheduler scheduler,
                                                     EssentialsComponentsProperties properties) {
        return new PostgresqlTTLManager(scheduler, unitOfWorkFactory, properties.getSchema().getMode().schemaOwnership());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(PostgresqlTTLManager.class)
    public static TTLJobBeanPostProcessor ttlJobBeanPostProcessor(ConfigurableListableBeanFactory beanFactory, Environment environment) {
        return new TTLJobBeanPostProcessor(beanFactory, environment);
    }

    // Api ###################################################################################################

    @Bean
    @ConditionalOnMissingBean
    public EssentialsSecurityProvider essentialsSecurityProvider() {
        return new EssentialsSecurityProvider.NoAccessSecurityProvider();
    }

    @Bean
    @ConditionalOnMissingBean
    public EssentialsAuthenticatedUser essentialsAuthenticatedUser() {
        return new EssentialsAuthenticatedUser.NoAccessAuthenticatedUser();
    }

    @Bean
    @ConditionalOnMissingBean
    public DBFencedLockApi dbFencedLockApi(EssentialsSecurityProvider securityProvider,
                                           PostgresqlFencedLockManager fencedLockManager,
                                           UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory) {
        return new DefaultDBFencedLockApi(securityProvider,
                fencedLockManager,
                unitOfWorkFactory);
    }

    @Bean
    @ConditionalOnMissingBean
    public DurableQueuesApi durableQueuesApi(EssentialsSecurityProvider securityProvider,
                                             DurableQueues durableQueues,
                                             JSONSerializer jsonSerializer,
                                             QueueStatisticsRegistry queueStatisticsRegistry) {
        return new DefaultDurableQueuesApi(securityProvider,
                durableQueues,
                jsonSerializer,
                queueStatisticsRegistry);
    }

    @Bean
    @ConditionalOnMissingBean
    public PostgresqlQueryStatisticsApi postgresqlQueryStatisticsApi(EssentialsSecurityProvider securityProvider,
                                                                     HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory) {
        return new DefaultPostgresqlQueryStatisticsApi(securityProvider,
                unitOfWorkFactory);
    }

    /**
     * Reports the tables of every {@link PostgresqlStatisticsTableProvider} bean - this starter's own, and those
     * of the event store and shard-owned queue starters when they are present. An application can report tables
     * of its own by declaring a provider bean.
     */
    @Bean
    @ConditionalOnMissingBean
    public PostgresqlTableStatisticsApi postgresqlTableStatisticsApi(EssentialsSecurityProvider securityProvider,
                                                                     HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory,
                                                                     List<PostgresqlStatisticsTableProvider> tableProviders) {
        return new DefaultPostgresqlTableStatisticsApi(securityProvider, unitOfWorkFactory, tableProviders);
    }

    /**
     * The shared queue table - only while {@link DurableQueues} is backed by {@link PostgresqlDurableQueues}; the
     * shard-owned adapter replaces it with an engine that reports its own tables. Resolved per request, so asking
     * for the table never forces the queues to be created
     */
    @Bean
    public PostgresqlStatisticsTableProvider essentialsDurableQueuesStatisticsTables(ObjectProvider<DurableQueues> durableQueues) {
        return () -> durableQueues.getIfAvailable() instanceof PostgresqlDurableQueues postgresqlDurableQueues
                     ? List.of(new PostgresqlStatisticsTable(PostgresqlStatisticsTable.SECTION_DURABLE_QUEUES, postgresqlDurableQueues.getSharedQueueTableName()))
                     : List.of();
    }

    @Bean
    public PostgresqlStatisticsTableProvider essentialsFencedLocksStatisticsTables(ObjectProvider<FencedLockManager> fencedLockManager,
                                                                                   EssentialsComponentsProperties properties) {
        return () -> fencedLockManager.getIfAvailable() instanceof PostgresqlFencedLockManager
                     ? List.of(new PostgresqlStatisticsTable(PostgresqlStatisticsTable.SECTION_FENCED_LOCKS, properties.getFencedLockManager().getFencedLocksTableName()))
                     : List.of();
    }

    /**
     * The schema history and the scheduler's executor jobs. Either may be absent - no history in the {@code external}
     * schema mode, no job table while the scheduler is disabled - and an absent table is simply not reported
     */
    @Bean
    public PostgresqlStatisticsTableProvider essentialsInfrastructureStatisticsTables(EssentialsComponentsProperties properties) {
        return PostgresqlStatisticsTableProvider.of(PostgresqlStatisticsTable.SECTION_INFRASTRUCTURE,
                                                    properties.getSchema().getHistoryTableName(),
                                                    ExecutorScheduledJobRepository.DEFAULT_SCHEDULED_JOBS_TABLE_NAME);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "essentials.scheduler", name = "enabled", havingValue = "true")
    public SchedulerApi defaultSchedulerApi(EssentialsSecurityProvider securityProvider,
                                     EssentialsScheduler essentialsScheduler) {
        return new DefaultSchedulerApi(essentialsScheduler, securityProvider);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "essentials.scheduler", name = "enabled", havingValue = "false")
    public SchedulerApi noOpSchedulerApi() {
        return new NoOpSchedulerApi();
    }

    /**
     * Assembles the {@link MeasurementTaker} for one metrics subsystem.
     * <p>
     * The Micrometer registry is looked up here, through {@link OptionalMeterRegistry}, rather than injected as an
     * {@code Optional<MeterRegistry>} parameter, because that parameter type keeps an application without
     * micrometer-core from starting - see {@link OptionalMeterRegistry}. The per-subsystem {@link LogThresholds} are
     * why there is one taker per subsystem rather than a single global one — they differ per subsystem by design. A
     * disabled subsystem gets {@link MeasurementTaker#none()}, which the interceptors detect via
     * {@link MeasurementTaker#isRecording()} and skip all context assembly.
     *
     * @param beanFactory the bean factory the optionally-present Micrometer registry is looked up in
     * @param enabled     whether this subsystem records at all
     * @param thresholds  the log-level thresholds for this subsystem
     * @param loggerOwner the class the logging recorder logs under
     * @return the taker, or {@link MeasurementTaker#none()} when disabled
     */
    private static MeasurementTaker measurementTakerFor(BeanFactory beanFactory,
                                                        boolean enabled,
                                                        LogThresholds thresholds,
                                                        Class<?> loggerOwner) {
        if (!enabled) {
            return MeasurementTaker.none();
        }
        return MeasurementTaker.builder()
                               .setLoggingRecorder(loggerOwner, thresholds)
                               .setMeterRegistry(OptionalMeterRegistry.from(beanFactory))
                               .build();
    }

    /**
     * Holds the beans that need micrometer-core, an optional dependency of this starter. Spring reflects on every method
     * of a configuration class to deduce bean types, and reflecting on a method resolves its parameter and return types,
     * so a {@code MeterRegistry} parameter on the outer configuration class itself made every application without
     * micrometer-core fail to start with {@code NoClassDefFoundError: io/micrometer/core/instrument/MeterRegistry}. This
     * class is guarded by class <em>name</em>, so it is never reflected on unless micrometer-core is present.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class MicrometerMetricsConfiguration {
        /**
         * Counts processed, handled, retried and dead-lettered messages and gauges the queued and dead-letter messages per
         * queue. Registered whenever a {@link MeterRegistry} is present, independent of tracing, unless
         * {@code essentials.durable-queues.queue-metrics-enabled=false}. Until 0.61.0 it required
         * {@code management.tracing.enabled=true}.
         */
        @Bean
        @ConditionalOnBean(type = "io.micrometer.core.instrument.MeterRegistry")
        @ConditionalOnProperty(prefix = "essentials.durable-queues", name = "queue-metrics-enabled", havingValue = "true", matchIfMissing = true)
        public DurableQueuesMicrometerInterceptor durableQueuesMicrometerInterceptor(MeterRegistry meterRegistry,
                                                                                     EssentialsComponentsProperties properties) {
            return new DurableQueuesMicrometerInterceptor(meterRegistry, properties.getTracingProperties().getModuleTag());
        }

        /**
         * The dead-letter counter, registered whenever a {@link MeterRegistry} is present and deliberately
         * <em>not</em> gated behind {@code essentials.metrics.durable-queues.enabled}: that switch controls
         * execution-time measurement, and a timing switch must not turn an incident counter off.
         */
        @Bean
        @ConditionalOnBean(MeterRegistry.class)
        @ConditionalOnMissingBean(MicrometerDurableQueueMessageObserver.class)
        public MicrometerDurableQueueMessageObserver micrometerDurableQueueMessageObserver(MeterRegistry meterRegistry,
                                                                                            EssentialsComponentsProperties properties) {
            return new MicrometerDurableQueueMessageObserver(meterRegistry, properties.getTracingProperties().getModuleTag());
        }
    }

    /**
     * Holds the health indicator beans, which need spring-boot-health, an optional dependency of this starter. Guarded by
     * class <em>name</em> for the same reason as {@link MicrometerMetricsConfiguration}: a bean method on the outer
     * configuration class whose return type implements {@code HealthIndicator} made every application without
     * spring-boot-health fail to start with {@code NoClassDefFoundError: org/springframework/boot/health/contributor/HealthIndicator}.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
    static class HealthIndicatorConfiguration {
        /**
         * Surfaces dead-letter counts on {@code /actuator/health}. Registered by default, and reports {@code UP}
         * regardless of the counts until {@code essentials.durable-queues.health.dead-letter-threshold} is set to a
         * positive number — see {@link DurableQueuesHealthIndicator} for why that default is not timidity.
         * <p>
         * Turn it off entirely with {@code management.health.durable-queues.enabled=false}.
         */
        @Bean
        @ConditionalOnEnabledHealthIndicator("durablequeues")
        @ConditionalOnMissingBean(DurableQueuesHealthIndicator.class)
        public DurableQueuesHealthIndicator durableQueuesHealthIndicator(DurableQueues durableQueues,
                                                                         EssentialsComponentsProperties properties) {
            var health = properties.getDurableQueues().getHealth();
            return new DurableQueuesHealthIndicator(durableQueues,
                                                    health.getDeadLetterThreshold(),
                                                    health.getCacheTimeToLive());
        }
    }

    /**
     * Holds the bean that needs Micrometer Tracing, an optional dependency of this starter. Spring reflects on every
     * method of a configuration class to deduce bean types, and reflecting on a method resolves its parameter types, so
     * a {@code io.micrometer.tracing.Tracer} or {@code io.micrometer.tracing.propagation.Propagator} parameter on
     * {@link EssentialsComponentsConfiguration} itself made every application without micrometer-tracing fail to start with
     * {@code NoClassDefFoundError: io/micrometer/tracing/Tracer}. This class is guarded by class <em>name</em>, so it is
     * never reflected on unless those classes are present.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"io.micrometer.tracing.Tracer",
                                "io.micrometer.tracing.propagation.Propagator",
                                "io.micrometer.observation.ObservationRegistry"})
    static class MicrometerTracingConfiguration {
        /**
         * Starts an observation per durable queue operation and carries the trace context from the enqueuing thread to the
         * consumer. Registered when a Micrometer {@link Tracer}, {@link Propagator} and {@link ObservationRegistry} are all
         * present, unless {@code essentials.durable-queues.tracing-enabled=false}. It does not read
         * {@code management.tracing.export.enabled}: export is Spring Boot's concern (with OpenTelemetry, Spring Boot
         * itself swaps in a no-op propagator when export is disabled). Until 0.61.0 it required
         * {@code management.tracing.enabled=true}, which Spring Boot 4 no longer reads.
         */
        @Bean
        @ConditionalOnBean(type = {"io.micrometer.tracing.Tracer",
                                   "io.micrometer.tracing.propagation.Propagator",
                                   "io.micrometer.observation.ObservationRegistry"})
        @ConditionalOnProperty(prefix = "essentials.durable-queues", name = "tracing-enabled", havingValue = "true", matchIfMissing = true)
        public DurableQueuesMicrometerTracingInterceptor durableQueuesMicrometerTracingInterceptor(Tracer tracer,
                                                                                                   Propagator propagator,
                                                                                                   ObservationRegistry observationRegistry,
                                                                                                   EssentialsComponentsProperties properties) {
            return new DurableQueuesMicrometerTracingInterceptor(tracer,
                                                                 propagator,
                                                                 observationRegistry,
                                                                 properties.getDurableQueues().isVerboseTracing());
        }
    }
}
