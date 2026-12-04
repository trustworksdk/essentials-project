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

package dk.trustworks.essentials.components.boot.autoconfigure.mongodb;


import com.fasterxml.jackson.annotation.*;
import com.mongodb.*;
import dk.trustworks.essentials.shared.measurement.*;
import dk.trustworks.essentials.components.distributed.fencedlock.springdata.mongo.MongoFencedLockManager;
import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.interceptor.micrometer.*;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.json.*;
import dk.trustworks.essentials.components.foundation.lifecycle.*;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.health.DurableQueuesHealthIndicator;
import dk.trustworks.essentials.components.foundation.messaging.queue.micrometer.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.reactive.command.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.spring.mongo.SpringMongoTransactionAwareUnitOfWorkFactory;
import dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues;
import dk.trustworks.essentials.jackson.immutable.EssentialsImmutableJacksonModule;
import dk.trustworks.essentials.jackson.types.EssentialTypesJacksonModule;
import dk.trustworks.essentials.reactive.*;
import dk.trustworks.essentials.reactive.command.*;
import dk.trustworks.essentials.reactive.command.interceptor.CommandBusInterceptor;
import dk.trustworks.essentials.reactive.spring.ReactiveHandlersBeanPostProcessor;
import dk.trustworks.essentials.types.CharSequenceType;
import dk.trustworks.essentials.types.springdata.mongo.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.*;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.*;
import org.springframework.context.event.EventListener;
import org.springframework.core.convert.converter.*;
import org.springframework.data.mongodb.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;

import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * MongoDB focused Essentials Components auto configuration<br>
 * <br>
 * <u><b>Security:</b></u><br>
 * If you in your own Spring Boot application choose to override the Beans defined by this starter,
 * then you need to check the component document to learn about the Security implications of each configuration.
 * <br>
 * <u>{@link MongoFencedLockManager}</u><br>
 * To support customization of storage collection name, the {@code fencedLocksCollectionName} will be directly used as Collection name,
 * which exposes the component to the risk of malicious input.<br>
 * <br>
 * <strong>Security Note:</strong><br>
 * It is the responsibility of the user of this component to sanitize the {@code fencedLocksCollectionName}
 * to ensure the security of the resulting MongoDB configuration and associated Queries/Updates/etc. The {@link dk.trustworks.essentials.components.distributed.fencedlock.springdata.mongo.MongoFencedLockStorage} component, used by {@link MongoFencedLockManager} will
 * call the {@link dk.trustworks.essentials.components.foundation.mongo.MongoUtil#checkIsValidCollectionName(String)} method to validate the collection name as a first line of defense.<br>
 * The method provided is designed as an initial layer of defense against users providing unsafe collection names, by applying naming conventions intended to reduce the risk of malicious input.<br>
 * However, Essentials components as well as {@link dk.trustworks.essentials.components.foundation.mongo.MongoUtil#checkIsValidCollectionName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting MongoDB configuration and associated Queries/Updates/etc..<br>
 * <b>The responsibility for implementing protective measures against malicious input lies exclusively with the users/developers using the Essentials components and its supporting classes.<br>
 * Users must ensure thorough sanitization and validation of API input parameters,  collection names.<br>
 * Insufficient attention to these practices may leave the application vulnerable to attacks, potentially endangering the security and integrity of the database.<br>
 * <br>
 * It is highly recommended that the {@code fencedLocksCollectionName} value is only derived from a controlled and trusted source.<br>
 * To mitigate the risk of malicious input attacks, external or untrusted inputs should never directly provide the {@code fencedLocksCollectionName} value.<br>
 * <b>Failure to adequately sanitize and validate this value could expose the application to malicious input attacks, compromising the security and integrity of the database.</b>
 * <br>
 * <u>{@link MongoDurableQueues}</u><br>
 * To support customization of storage collection name, the {@link MongoDurableQueues#getSharedQueueCollectionName()} will be directly used as Collection name,
 * which exposes the component to the risk of malicious input.<br>
 * <br>
 * <strong>Security Note:</strong><br>
 * It is the responsibility of the user of this component to sanitize the {@code sharedQueueCollectionName}
 * to ensure the security of the resulting MongoDB configuration and associated Queries/Updates/etc. The {@link MongoDurableQueues}, will
 * call the {@link dk.trustworks.essentials.components.foundation.mongo.MongoUtil#checkIsValidCollectionName(String)} method to validate the collection name as a first line of defense.<br>
 * The method provided is designed as an initial layer of defense against users providing unsafe collection names, by applying naming conventions intended to reduce the risk of malicious input.<br>
 * However, Essentials components as well as {@link dk.trustworks.essentials.components.foundation.mongo.MongoUtil#checkIsValidCollectionName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting MongoDB configuration and associated Queries/Updates/etc..<br>
 * <b>The responsibility for implementing protective measures against malicious input lies exclusively with the users/developers using the Essentials components and its supporting classes.<br>
 * Users must ensure thorough sanitization and validation of API input parameters,  collection names.<br>
 * Insufficient attention to these practices may leave the application vulnerable to attacks, potentially endangering the security and integrity of the database.<br>
 * <br>
 * It is highly recommended that the {@code sharedQueueCollectionName} value is only derived from a controlled and trusted source.<br>
 * To mitigate the risk of malicious input attacks, external or untrusted inputs should never directly provide the {@code sharedQueueCollectionName} value.<br>
 * <b>Failure to adequately sanitize and validate this value could expose the application to malicious input attacks, compromising the security and integrity of the database.</b>
 *
 * @see dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues
 * @see dk.trustworks.essentials.components.distributed.fencedlock.springdata.mongo.MongoFencedLockManager
 * @see dk.trustworks.essentials.components.distributed.fencedlock.springdata.mongo.MongoFencedLockStorage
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

    @Bean
    @ConditionalOnMissingBean
    public SingleValueTypeRandomIdGenerator registerIdGenerator() {
        return new SingleValueTypeRandomIdGenerator();
    }

    /**
     * Creates a {@link MongoCustomConversions} bean  (using <code>SpringDataJavaTimeCodecs</code>)
     * with optional additional char sequence types supported and generic converters.<br>
     * Registers <code>new SingleValueTypeConverter(LockName.class, QueueEntryId.class, QueueName.class)))</code> with the {@link MongoCustomConversions}
     * as {@link LockName}, {@link QueueEntryId} and {@link QueueName} are required by {@link FencedLockManager} and {@link DurableQueues}
     * and any additional {@link CharSequenceType}'s provided in the optional {@link AdditionalCharSequenceTypesSupported} parameter.<br>
     * Through the optional {@link AdditionalConverters} parameter it supports easily registration of additional {@link Converter}/{@link GenericConverter}'s/etc<br>
     * <br>
     * Example Spring Config:
     * <pre>{@code
     * @Bean
     * AdditionalCharSequenceTypesSupported additionalCharSequenceTypesSupported() {
     *     return new AdditionalCharSequenceTypesSupported(OrderId.class);
     * }
     *
     * @Bean
     * AdditionalConverters additionalGenericConverters() {
     *     return new AdditionalConverters(Jsr310Converters.StringToDurationConverter.INSTANCE,
     *                                     Jsr310Converters.DurationToStringConverter.INSTANCE);
     * }
     * }</pre>
     *
     * @param optionalAdditionalCharSequenceTypesSupported An optional additional concrete {@link CharSequenceType}'s that will be registered with the {@link SingleValueTypeConverter}
     *                                                     being added to the returned {@link MongoCustomConversions}
     * @param optionalAdditionalGenericConverters          An optional additional {@link Converter}/{@link GenericConverter}'s/etc. that will be
     *                                                     added to the returned  {@link MongoCustomConversions}
     * @return the {@link MongoCustomConversions}
     */
    @Bean
    @ConditionalOnMissingBean
    public MongoCustomConversions mongoCustomConversions(Optional<AdditionalCharSequenceTypesSupported> optionalAdditionalCharSequenceTypesSupported,
                                                         Optional<AdditionalConverters> optionalAdditionalGenericConverters) {
        return MongoCustomConversions.create(mongoConverterConfigurationAdapter -> {
            mongoConverterConfigurationAdapter.useSpringDataJavaTimeCodecs();
            List<Class<? extends CharSequenceType<?>>> allCharSequenceTypesSupported = new ArrayList<>(List.of(LockName.class, QueueEntryId.class, QueueName.class));
            optionalAdditionalCharSequenceTypesSupported.ifPresent(additionalCharSequenceTypesSupported -> allCharSequenceTypesSupported.addAll(additionalCharSequenceTypesSupported.charSequenceTypes));

            List<Object> allGenericConverters = new ArrayList<>(List.of(new SingleValueTypeConverter(allCharSequenceTypesSupported)));
            optionalAdditionalGenericConverters.ifPresent(additionalGenericConverters -> allGenericConverters.addAll(additionalGenericConverters.converters));
            mongoConverterConfigurationAdapter.registerConverters(allGenericConverters);
        });
    }

    /**
     * Provides the {@link MongoTransactionManager} required for the {@link SpringMongoTransactionAwareUnitOfWorkFactory}
     *
     * @param databaseFactory the database factory
     * @return the {@link MongoTransactionManager}
     */
    @Bean
    @ConditionalOnMissingBean
    public MongoTransactionManager transactionManager(MongoDatabaseFactory databaseFactory) {
        TransactionOptions transactionOptions = TransactionOptions.builder()
                                                                  .readConcern(ReadConcern.SNAPSHOT)
                                                                  .writeConcern(WriteConcern.ACKNOWLEDGED)
                                                                  .build();
        return new MongoTransactionManager(databaseFactory, transactionOptions);
    }

    /**
     * Define the {@link SpringMongoTransactionAwareUnitOfWorkFactory}<br>
     * The {@link SpringMongoTransactionAwareUnitOfWorkFactory} supports joining {@link UnitOfWork}'s
     * with the underlying Spring managed Transaction (i.e. supports methods annotated with @Transactional)
     *
     * @param transactionManager the Spring Mongo specific Transactional manager as we allow Spring to demarcate the transaction
     * @param databaseFactory    the Spring databaseFactory
     * @return The {@link SpringMongoTransactionAwareUnitOfWorkFactory}
     */
    @Bean
    @ConditionalOnMissingBean
    public SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory(MongoTransactionManager transactionManager,
                                                                          MongoDatabaseFactory databaseFactory) {
        return new SpringMongoTransactionAwareUnitOfWorkFactory(transactionManager, databaseFactory);
    }

    /**
     * The {@link MongoFencedLockManager} that coordinates distributed locks
     *
     * @param mongoTemplate     the {@link MongoTemplate}
     * @param unitOfWorkFactory the {@link UnitOfWorkFactory} for coordinating {@link UnitOfWork}/Transactions
     * @param eventBus          the {@link EventBus} where {@link FencedLockEvents} are published
     * @param properties        the auto configure properties
     * @return The {@link MongoFencedLockManager}
     */
    @Bean
    @ConditionalOnMissingBean
    public FencedLockManager fencedLockManager(MongoTemplate mongoTemplate,
                                               SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory,
                                               EventBus eventBus,
                                               EssentialsComponentsProperties properties) {
        return MongoFencedLockManager.builder()
                                     .setMongoTemplate(mongoTemplate)
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setLockManagerInstanceId(properties.getFencedLockManager().getInstanceId())
                                     .setLockTimeOut(properties.getFencedLockManager().getLockTimeOut())
                                     .setLockConfirmationInterval(properties.getFencedLockManager().getLockConfirmationInterval())
                                     .setFencedLocksCollectionName(properties.getFencedLockManager().getFencedLocksCollectionName())
                                     .setReleaseAcquiredLocksInCaseOfIOExceptionsDuringLockConfirmation(properties.getFencedLockManager().isReleaseAcquiredLocksInCaseOfIOExceptionsDuringLockConfirmation())
                                     .setSpreadLocks(properties.getFencedLockManager().isSpreadLocks())
                                     .setSpreadLocksAcquireGrace(properties.getFencedLockManager().getSpreadLocksAcquireGrace())
                                     .setSpreadLocksRebalanceInterval(properties.getFencedLockManager().getSpreadLocksRebalanceInterval())
                                     .setEventBus(eventBus)
                                     .buildAndStart();
    }


    /**
     * The {@link MongoDurableQueues} that handles messaging and supports the {@link Inboxes}/{@link Outboxes} implementations
     *
     * @param mongoTemplate     the {@link MongoTemplate}
     * @param unitOfWorkFactory the {@link UnitOfWorkFactory}
     * @param jsonSerializer    the {@link JSONSerializer} responsible for serializing Message payloads
     * @param properties        the auto configure properties
     * @return the {@link MongoDurableQueues}
     */
    @Bean
    @ConditionalOnMissingBean
    public DurableQueues durableQueues(MongoTemplate mongoTemplate,
                                       SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory,
                                       JSONSerializer jsonSerializer,
                                       EssentialsComponentsProperties properties,
                                       List<DurableQueuesInterceptor> durableQueuesInterceptors,
                                       List<DurableQueueMessageObserver> durableQueueMessageObservers) {
        Function<ConsumeFromQueue, QueuePollingOptimizer> pollingOptimizerFactory =
                consumeFromQueue -> new SimpleQueuePollingOptimizer(consumeFromQueue,
                                                                    (long) (consumeFromQueue.getPollingInterval().toMillis() *
                                                                                                  properties.getDurableQueues()
                                                                                                            .getPollingDelayIntervalIncrementFactor()),
                                                                    properties.getDurableQueues()
                                                                                                    .getMaxPollingInterval()
                                                                                                    .toMillis()
                );
        var durableQueuesBuilder = MongoDurableQueues.builder();
        if (properties.getDurableQueues().getMaxClaimRefreshDuration() != null) {
            durableQueuesBuilder.setMaxClaimRefreshDuration(properties.getDurableQueues().getMaxClaimRefreshDuration());
        }
        var durableQueues = durableQueuesBuilder
                                              .setMessageObserver(DurableQueueMessageObserver.composite(durableQueueMessageObservers))
                                              .setMongoTemplate(mongoTemplate)
                                              .setUnitOfWorkFactory(unitOfWorkFactory)
                                              .setMessageHandlingTimeout(properties.getDurableQueues().getMessageHandlingTimeout())
                                              .setJsonSerializer(jsonSerializer)
                                              .setSharedQueueCollectionName(properties.getDurableQueues().getSharedQueueCollectionName())
                                              .setQueuePollingOptimizerFactory(pollingOptimizerFactory)
                                              .setRequireActiveUnitOfWorkForEnqueue(properties.getDurableQueues().isRequireActiveUnitOfWorkForEnqueue())
                                              .build();
        durableQueues.addInterceptors(durableQueuesInterceptors);
        return durableQueues;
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

    /**
     * The {@link LifecycleManager} that handles starting and stopping life cycle beans
     *
     * @param properties the auto configure properties
     * @return the {@link LifecycleManager}
     */
    @Bean
    @ConditionalOnMissingBean
    public LifecycleManager lifecycleController(EssentialsComponentsProperties properties) {
        return new DefaultLifecycleManager(context -> {},
                                           properties.getLifeCycles().isStartLifeCycles(),
                                           properties.getLifeCycles().getShutdownTimeout());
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
         * <p>
         * Nothing about the counter is database-specific — {@link MongoDurableQueues} delivers through
         * {@code DefaultDurableQueueConsumer}, which is the class that notifies the observer.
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
