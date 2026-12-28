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

package dk.trustworks.essentials.components.queue.springdata.mongodb;

import com.mongodb.*;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import dk.trustworks.essentials.components.foundation.IOExceptionUtil;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import tools.jackson.databind.ObjectMapper;
import dk.trustworks.essentials.components.foundation.json.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.Message;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.components.foundation.mongo.MongoUtil;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.spring.mongo.SpringMongoTransactionAwareUnitOfWorkFactory;
import dk.trustworks.essentials.components.foundation.transaction.spring.mongo.SpringMongoTransactionAwareUnitOfWorkFactory.SpringMongoTransactionAwareUnitOfWork;
import dk.trustworks.essentials.shared.Exceptions;
import dk.trustworks.essentials.shared.functional.QuadFunction;
import org.slf4j.*;
import org.springframework.data.annotation.*;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.UncategorizedMongoDbException;
import org.springframework.data.mongodb.core.*;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.messaging.*;
import org.springframework.data.mongodb.core.query.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;

import static dk.trustworks.essentials.components.foundation.mongo.MongoUtil.isWriteConflict;
import static dk.trustworks.essentials.shared.Exceptions.rethrowIfCriticalError;
import static dk.trustworks.essentials.shared.FailFast.*;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;
import static dk.trustworks.essentials.shared.interceptor.DefaultInterceptorChain.sortInterceptorsByOrder;
import static dk.trustworks.essentials.shared.interceptor.InterceptorChain.newInterceptorChainForOperation;
import static org.springframework.data.mongodb.core.aggregation.Aggregation.*;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

/**
 * Spring-data MongoDB version of the {@link DurableQueues} concept.<br>
 * <br>
 * <u><b>Security:</b></u><br>
 * To support customization of storage collection name, the {@link #getSharedQueueCollectionName()} will be directly used as Collection name,
 * which exposes the component to the risk of malicious input.<br>
 * <br>
 * <strong>Security Note:</strong><br>
 * It is the responsibility of the user of this component to sanitize the {@code sharedQueueCollectionName}
 * to ensure the security of the resulting MongoDB configuration and associated Queries/Updates/etc. The {@link MongoDurableQueues}, will
 * call the {@link MongoUtil#checkIsValidCollectionName(String)} method to validate the collection name as a first line of defense.<br>
 * The method provided is designed as an initial layer of defense against users providing unsafe collection names, by applying naming conventions intended to reduce the risk of malicious input.<br>
 * However, Essentials components as well as {@link MongoUtil#checkIsValidCollectionName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting MongoDB configuration and associated Queries/Updates/etc..<br>
 * <b>The responsibility for implementing protective measures against malicious input lies exclusively with the users/developers using the Essentials components and its supporting classes.<br>
 * Users must ensure thorough sanitization and validation of API input parameters,  collection names.<br>
 * Insufficient attention to these practices may leave the application vulnerable to attacks, potentially endangering the security and integrity of the database.<br>
 * <br>
 * It is highly recommended that the {@code sharedQueueCollectionName} value is only derived from a controlled and trusted source.<br>
 * To mitigate the risk of malicious input attacks, external or untrusted inputs should never directly provide the {@code sharedQueueCollectionName} value.<br>
 * <b>Failure to adequately sanitize and validate this value could expose the application to malicious input attacks, compromising the security and integrity of the database.</b>
 */
public final class MongoDurableQueues implements DurableQueues {

    protected static final Logger                                            log                                    = LoggerFactory.getLogger(MongoDurableQueues.class);
    public static final    String                                            DEFAULT_DURABLE_QUEUES_COLLECTION_NAME = "durable_queues";
    /**
     * The {@code messageHandlingTimeout} {@link #builder()} applies when none is set. Matches
     * {@code PostgresqlDurableQueues.DEFAULT_MESSAGE_HANDLING_TIMEOUT} — the two implementations are alternatives for
     * the same job, so a value that differs between them is a trap, not a tuning decision.
     */
    public static final    Duration                                          DEFAULT_MESSAGE_HANDLING_TIMEOUT       = Duration.ofSeconds(30);
    private final          Function<ConsumeFromQueue, QueuePollingOptimizer> queuePollingOptimizerFactory;

    protected       SpringMongoTransactionAwareUnitOfWorkFactory        unitOfWorkFactory;
    protected final MongoTemplate                                       mongoTemplate;
    private final   JSONSerializer                                      jsonSerializer;
    protected final String                                              sharedQueueCollectionName;
    private final   ConcurrentMap<QueueName, MongoDurableQueueConsumer> durableQueueConsumers = new ConcurrentHashMap<>();
    private final   ConcurrentMap<QueueName, ReentrantLock>             localQueuePollLock    = new ConcurrentHashMap<>();
    private final   List<DurableQueuesInterceptor>                      interceptors          = new CopyOnWriteArrayList<>();
    private volatile DurableQueueMessageObserver                        messageObserver       = DurableQueueMessageObserver.none();
    private final    EnqueueOutsideUnitOfWorkGuard                      enqueueOutsideUnitOfWorkGuard = new EnqueueOutsideUnitOfWorkGuard(MongoDurableQueues.class);
    private final   MessageListenerContainer                            messageListenerContainer;


    private volatile boolean                           started;
    private volatile Duration                          consumerStopTimeout   = DEFAULT_CONSUMER_STOP_TIMEOUT;
    private          int                               messageHandlingTimeoutMs;
    /**
     * {@link #messageHandlingTimeout()} and {@link #maxUnservedAfterInstanceLoss()}, computed once from
     * {@link #messageHandlingTimeoutMs}: the consumer reads the first after every handler call
     */
    private          Optional<Duration>                messageHandlingTimeout;
    private          Optional<Duration>                maxUnservedAfterInstanceLoss;
    /**
     * Refreshes {@code deliveryTimestamp} of the messages this instance is handling, so the stuck-message reset does not
     * take them back while their handler runs - see {@link ClaimHeartbeat} and {@link #messageHandlingTimeout()}
     */
    private volatile ClaimHeartbeat                    claimHeartbeat;
    /**
     * Contains the timestamp of the last performed {@link #resetMessagesStuckBeingDelivered(QueueName)} check
     */
    protected        ConcurrentMap<QueueName, Instant> lastResetStuckMessagesCheckTimestamps = new ConcurrentHashMap<>();
    private          Subscription                      changeSubscription;

    /**
     * Create {@link DurableQueues} with sharedQueueCollectionName: {@value DEFAULT_DURABLE_QUEUES_COLLECTION_NAME}, default {@link ObjectMapper}
     * configuration
     *
     * @param mongoTemplate          the {@link MongoTemplate} used
     * @param messageHandlingTimeout Defines the timeout for messages being delivered, but haven't yet been acknowledged.
     *                               After this timeout the message delivery will be reset and the message will again be a candidate for delivery
     */
    public MongoDurableQueues(MongoTemplate mongoTemplate,
                              Duration messageHandlingTimeout) {
        this(             mongoTemplate,
             null,
             messageHandlingTimeout,
             createDefaultJSONSerializer(),
             DEFAULT_DURABLE_QUEUES_COLLECTION_NAME,
             null);
    }

    /**
     * Create {@link DurableQueues} custom jsonSerializer and sharedQueueCollectionName
     *
     * @param mongoTemplate                the {@link MongoTemplate} used
     * @param unitOfWorkFactory            the {@link UnitOfWorkFactory} needed to access the database
     * @param messageHandlingTimeout       The timeout for messages being delivered, but haven't yet been acknowledged.
     *                                     After this timeout the message delivery will be reset and the message will again be a candidate for delivery
     * @param jsonSerializer               the {@link JSONSerializer} that is used to serialize/deserialize message payloads
     * @param sharedQueueCollectionName    the name of the collection that will contain all messages (across all {@link QueueName}'s)<br>
     *                                     <strong>Note:</strong><br>
     *                                     To support customization of storage collection name, the {@code sharedQueueCollectionName} will be directly used as Collection name,
     *                                     which exposes the component to the risk of malicious input.<br>
     *                                     <br>
     *                                     <strong>Security Note:</strong><br>
     *                                     It is the responsibility of the user of this component to sanitize the {@code sharedQueueCollectionName}
     *                                     to ensure the security of the resulting MongoDB configuration and associated Queries/Updates/etc. The {@link MongoDurableQueues}, will
     *                                     call the {@link MongoUtil#checkIsValidCollectionName(String)} method to validate the collection name as a first line of defense.<br>
     *                                     The method provided is designed as an initial layer of defense against users providing unsafe collection names, by applying naming conventions intended to reduce the risk of malicious input.<br>
     *                                     However, {@link MongoUtil#checkIsValidCollectionName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting MongoDB configuration and associated Queries/Updates/etc..<br>
     *                                     <b>The responsibility for implementing protective measures against malicious input lies exclusively with the users/developers using the Essentials components and its supporting classes.<br>
     *                                     Users must ensure thorough sanitization and validation of API input parameters,  collection names.<br>
     *                                     Insufficient attention to these practices may leave the application vulnerable to attacks, potentially endangering the security and integrity of the database.<br>
     *                                     <br>
     *                                     It is highly recommended that the {@code sharedQueueCollectionName} value is only derived from a controlled and trusted source.<br>
     *                                     To mitigate the risk of malicious input attacks, external or untrusted inputs should never directly provide the {@code sharedQueueCollectionName} value.<br>
     *                                     <b>Failure to adequately sanitize and validate this value could expose the application to malicious input attacks, compromising the security and integrity of the database.</b>
     * @param queuePollingOptimizerFactory optional {@link QueuePollingOptimizer} factory that creates a {@link QueuePollingOptimizer} per {@link ConsumeFromQueue} command -
     *                                     if set to null {@link #createQueuePollingOptimizerFor(ConsumeFromQueue)} is used instead
     */
    MongoDurableQueues(                                 MongoTemplate mongoTemplate,
                                 SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory,
                                 Duration messageHandlingTimeout,
                                 JSONSerializer jsonSerializer,
                                 String sharedQueueCollectionName,
                                 Function<ConsumeFromQueue, QueuePollingOptimizer> queuePollingOptimizerFactory) {
        this.mongoTemplate = requireNonNull(mongoTemplate, "No mongoTemplate instance provided");
        // Retained for callers that supply one; each queue operation runs in its own transaction regardless.
        this.unitOfWorkFactory = unitOfWorkFactory;
        this.messageHandlingTimeoutMs = (int) requireNonNull(messageHandlingTimeout, "No messageHandlingTimeout instance provided").toMillis();
        this.messageHandlingTimeout = Optional.of(Duration.ofMillis(messageHandlingTimeoutMs));
        this.maxUnservedAfterInstanceLoss = Optional.of(Duration.ofMillis(2L * messageHandlingTimeoutMs));
        log.info("Using messageHandlingTimeout: {} seconds", messageHandlingTimeout);
        this.jsonSerializer = requireNonNull(jsonSerializer, "No messagePayloadObjectMapper");
        this.sharedQueueCollectionName = requireNonNull(sharedQueueCollectionName, "No sharedQueueCollectionName provided").toLowerCase(Locale.ROOT);
        this.queuePollingOptimizerFactory = queuePollingOptimizerFactory != null ? queuePollingOptimizerFactory : this::createQueuePollingOptimizerFor;
        MongoUtil.checkIsValidCollectionName(this.sharedQueueCollectionName);
        initializeQueueCollection();
        this.messageListenerContainer = new DefaultMessageListenerContainer(mongoTemplate);
        // Off unless the builder enables it (setMaxClaimRefreshDuration)
        configureClaimHeartbeat(Duration.ZERO);
    }

    /**
     * Context: support customization of storage collection name, the {@link #sharedQueueCollectionName} will be directly used as Collection name,
     * which exposes the component to the risk of malicious input.<br>
     * <br>
     * <strong>Security Note:</strong><br>
     * It is the responsibility of the user of this component to sanitize the {@code sharedQueueCollectionName}
     * to ensure the security of the resulting MongoDB configuration and associated Queries/Updates/etc. The {@link MongoDurableQueues}, will
     * call the {@link MongoUtil#checkIsValidCollectionName(String)} method to validate the collection name as a first line of defense.<br>
     * The method provided is designed as an initial layer of defense against users providing unsafe collection names, by applying naming conventions intended to reduce the risk of malicious input.<br>
     * However, {@link MongoUtil#checkIsValidCollectionName(String)} does not offer exhaustive protection, nor does it assure the complete security of the resulting MongoDB configuration and associated Queries/Updates/etc..<br>
     * <b>The responsibility for implementing protective measures against malicious input lies exclusively with the users/developers using the Essentials components and its supporting classes.<br>
     * Users must ensure thorough sanitization and validation of API input parameters,  collection names.<br>
     * Insufficient attention to these practices may leave the application vulnerable to attacks, potentially endangering the security and integrity of the database.<br>
     * <br>
     * It is highly recommended that the {@code sharedQueueCollectionName} value is only derived from a controlled and trusted source.<br>
     * To mitigate the risk of malicious input attacks, external or untrusted inputs should never directly provide the {@code sharedQueueCollectionName} value.<br>
     * <b>Failure to adequately sanitize and validate this value could expose the application to malicious input attacks, compromising the security and integrity of the database.</b>
     */
    private void initializeQueueCollection() {
        MongoUtil.checkIsValidCollectionName(this.sharedQueueCollectionName);
        if (!mongoTemplate.collectionExists(this.sharedQueueCollectionName)) {
            try {
                mongoTemplate.createCollection(this.sharedQueueCollectionName);
            } catch (Exception e) {
                if (!mongoTemplate.collectionExists(this.sharedQueueCollectionName)) {
                    throw new RuntimeException(msg("Failed to create Queue collection '{}'", this.sharedQueueCollectionName), e);
                }
            }
        }

        // Ensure indexes
        var indexes = Map.of("next_msg", new Index()
                                     .named("next_msg")
                                     .on("queueName", Sort.Direction.ASC)
                                     .on("nextDeliveryTimestamp", Sort.Direction.ASC)
                                     .on("isDeadLetterMessage", Sort.Direction.ASC)
                                     .on("isBeingDelivered", Sort.Direction.ASC)
                                     .on("key", Sort.Direction.ASC)
                                     .on("keyOrder", Sort.Direction.ASC),
                             "ordered_msg", new Index()
                                     .named("ordered_msg")
                                     .on("queueName", Sort.Direction.ASC)
                                     .on("key", Sort.Direction.ASC)
                                     .on("keyOrder", Sort.Direction.ASC),
                             "stuck_msgs", new Index()
                                     .named("stuck_msgs")
                                     .on("queueName", Sort.Direction.ASC)
                                     .on("deliveryTimestamp", Sort.Direction.ASC)
                                     .on("isBeingDelivered", Sort.Direction.ASC),
                             "find_msg", new Index()
                                     .named("find_msg")
                                     .on("id", Sort.Direction.ASC)
                                     .on("isBeingDelivered", Sort.Direction.ASC),
                             "resurrect_msg", new Index()
                                     .named("resurrect_msg")
                                     .on("id", Sort.Direction.ASC)
                                     .on("isDeadLetterMessage", Sort.Direction.ASC));
        var indexOperations = mongoTemplate.indexOps(this.sharedQueueCollectionName);
        var allIndexes      = indexOperations.getIndexInfo();
        indexes.forEach((indexName, index) -> {
            log.debug("Ensuring Index '{}' on Collection '{}': {}",
                      indexName,
                      this.sharedQueueCollectionName,
                      index);
            try {
                allIndexes.stream().filter(indexInfo -> indexInfo.getName().equals(indexName)).findFirst()
                          .ifPresent(indexInfo -> {
                              log.trace("[{}] Index '{}' - Existing index: {}\nNew index: {}",
                                        this.sharedQueueCollectionName,
                                        indexName,
                                        indexInfo,
                                        index);
                              if (!indexInfo.isIndexForFields(index.getIndexKeys().keySet())) {
                                  log.debug("[{}] Deleting outdated index '{}'",
                                            this.sharedQueueCollectionName,
                                            indexInfo.getName());
                                  indexOperations.dropIndex(indexInfo.getName());
                              }
                          });
                indexOperations
                        .ensureIndex(index);
            } catch (Exception e) {
                throw new IllegalStateException(msg("Failed to create index '{}'", indexName), e);
            }
        });
    }

    public final String getSharedQueueCollectionName() {
        return sharedQueueCollectionName;
    }

    @Override
    public final void start() {
        if (!started) {
            MongoUtil.checkIsValidCollectionName(this.sharedQueueCollectionName);
            started = true;
            log.info("Starting");
            interceptors.forEach(durableQueuesInterceptor -> durableQueuesInterceptor.setDurableQueues(this));
            sortInterceptorsByOrder(interceptors);
            // Before any consumer can claim a message
            claimHeartbeat.start();
            durableQueueConsumers.values().forEach(MongoDurableQueueConsumer::start);
            startCollectionListener();
            log.info("Started");
        }
    }

    @Override
    public final void stop() {
        if (started) {
            log.info("Stopping");
            for (MongoDurableQueueConsumer mongoDurableQueueConsumer : durableQueueConsumers.values()) {
                try {
                    mongoDurableQueueConsumer.stop();
                } catch (Exception ex) {
                    if (IOExceptionUtil.isIOException(ex)) {
                        log.debug("Error occurred while stopping DurableQueueConsumer", ex);
                    } else {
                        log.error("Error occurred while stopping DurableQueueConsumer", ex);
                    }
                }
            }
            stopCollectionListener();
            // After the consumers: a handler still finishing is no longer refreshed, and the reset takes its message
            // back once the claim is older than the message-handling-timeout
            claimHeartbeat.stop();
            started = false;
            log.info("Stopped");
        }
    }


    @Override
    public final boolean isStarted() {
        return started;
    }

    protected final void startCollectionListener() {
        MessageListener<ChangeStreamDocument<Document>, DurableQueuedMessage> listener = message -> {
            try {
                if (message.getBody() == null) {
                    // Ignore, as these are
                    log.error("Received notification with null payload: {}", message.getRaw());
                    return;
                }

                var queueName = message.getBody().queueName;
                log.trace("[{}:{}] Received QueueMessage notification",
                          queueName,
                          message.getBody().id);
                durableQueueConsumers.values()
                                     .stream()
                                     .filter(mongoDurableQueueConsumer -> mongoDurableQueueConsumer.queueName.equals(queueName))
                                     .forEach(mongoDurableQueueConsumer -> {
                                         mongoDurableQueueConsumer.messageAdded(message.getBody());
                                     });
            } catch (Exception e) {
                log.error("An error occurred while handling notification", e);
            }
        };
        ChangeStreamRequest<DurableQueuedMessage> request = ChangeStreamRequest.builder()
                                                                               .collection(this.sharedQueueCollectionName)
                                                                               .filter(newAggregation(
                                                                                       match(where("operationType").in("insert", "update", "replace")),
                                                                                       match(where("queueName").exists(true))
                                                                                                     ))
                                                                               .publishTo(listener)
                                                                               .build();

        changeSubscription = messageListenerContainer.register(request, DurableQueuedMessage.class, cause -> {
            if (cause instanceof UncategorizedMongoDbException && cause.getMessage() != null && cause.getMessage().contains("error 136")) {
                log.info("ChangeStream is NOT ENABLED for this collection/database/cluster. Error message received: {}",
                         cause.getMessage());
                log.info("ℹ️ If you're using DocumentDB then please see: https://docs.aws.amazon.com/documentdb/latest/developerguide/change_streams.html");
            } else {
                log.error(msg("ChangeStream listener error: {}", cause.getMessage()), cause);
            }
        });
        messageListenerContainer.start();
    }

    protected final void stopCollectionListener() {
        if (changeSubscription != null) {
            changeSubscription.cancel();
        }
        if (messageListenerContainer != null && messageListenerContainer.isRunning()) {
            messageListenerContainer.stop();
        }
    }

    @Override
    public final Optional<UnitOfWorkFactory<? extends UnitOfWork>> getUnitOfWorkFactory() {
        return Optional.ofNullable(unitOfWorkFactory);
    }

    /**
     * Twice the {@code messageHandlingTimeout}. A message claimed by a consumer that dies is only taken back by a
     * surviving instance's stuck-message reset ({@link #resetMessagesStuckBeingDelivered(QueueName)}), which resets claims
     * at least the timeout old and runs at most once per timeout per queue on each instance. A claim made just after a
     * reset is not yet old enough at the next one, so it is taken back by the one after that: up to two timeouts after
     * the claim.
     * <p>
     * Left out: the consumer's poll, which runs the reset and claims the message. Its interval is set per consumer
     * ({@code ConsumeFromQueue#getPollingInterval()}) and can grow while the queue is idle up to the polling optimizer's
     * ceiling; this method takes no queue, so it cannot name one, and with the default intervals it is small against the
     * timeout.
     */
    @Override
    public Optional<Duration> maxUnservedAfterInstanceLoss() {
        return maxUnservedAfterInstanceLoss;
    }

    /**
     * How long a handler may run before its message may be taken back as stuck and delivered again beside it.
     * <p>
     * A claim is taken back by the stuck-message reset once its {@code deliveryTimestamp} is older than the configured
     * {@code messageHandlingTimeout} ({@link Builder#setMessageHandlingTimeout(Duration)}). While a handler runs on a live
     * instance, that instance refreshes its claim (a claim heartbeat every third of the timeout, written only for
     * handlers that have run that long) when the heartbeat is enabled, so the message is not taken back - for up to
     * {@link Builder#setMaxClaimRefreshDuration(Duration)}. After that the claim is no longer refreshed and a WARN is
     * logged, so a hung handler's message is still recovered. The value returned is therefore the larger of the timeout
     * and that maximum; with the heartbeat off (the default) it is the timeout.
     * <p>
     * A message claimed by an instance that dies is not refreshed, and is taken back after the timeout - see
     * {@link #maxUnservedAfterInstanceLoss()}.
     */
    @Override
    public Optional<Duration> messageHandlingTimeout() {
        return messageHandlingTimeout;
    }

    /**
     * A common choice for {@link Builder#setMaxClaimRefreshDuration(Duration)}, which is off by default: how many
     * {@code messageHandlingTimeout}s a running handler's claim is kept alive by the claim heartbeat. Same as on
     * {@code PostgresqlDurableQueues}
     */
    public static final int DEFAULT_MAX_CLAIM_REFRESH_TIMEOUT_MULTIPLIER = ClaimHeartbeat.DEFAULT_MAX_REFRESH_TIMEOUT_MULTIPLIER;

    /**
     * Set by the {@link Builder} - see {@link Builder#setMaxClaimRefreshDuration(Duration)}. Must be called before
     * {@link #start()}
     *
     * @param maxClaimRefreshDuration how long a running handler's claim is refreshed; {@link Duration#ZERO} disables the heartbeat
     */
    synchronized void configureClaimHeartbeat(Duration maxClaimRefreshDuration) {
        requireNonNull(maxClaimRefreshDuration, "No maxClaimRefreshDuration provided");
        requireFalse(maxClaimRefreshDuration.isNegative(), "maxClaimRefreshDuration must not be negative");
        requireFalse(started, "The claim heartbeat cannot be configured while MongoDurableQueues is started");
        var timeout = Duration.ofMillis(messageHandlingTimeoutMs);
        // A BSON date has millisecond precision
        claimHeartbeat = ClaimHeartbeat.forMessageHandlingTimeout(timeout,
                                                                  maxClaimRefreshDuration,
                                                                  this::refreshClaims,
                                                                  ChronoUnit.MILLIS,
                                                                  "DurableQueues-" + sharedQueueCollectionName + "-ClaimHeartbeat");
        messageHandlingTimeout = Optional.of(ClaimHeartbeat.effectiveMessageHandlingTimeout(timeout, maxClaimRefreshDuration));
    }

    /**
     * For tests: the claim heartbeat
     */
    ClaimHeartbeat claimHeartbeat() {
        return claimHeartbeat;
    }

    /**
     * The {@link ClaimHeartbeat.Refresher}: one unordered bulk write with an {@code updateOne} per due claim, each fenced
     * on the claim it refreshes - the document must still be being delivered with exactly the {@code deliveryTimestamp}
     * this instance last wrote - so a claim taken back, and possibly claimed by another instance since, is never
     * extended. When every claim matched (the usual case) that one write is all; otherwise one query finds which did.
     * Package-private for tests.
     */
    Set<QueueEntryId> refreshClaims(Map<QueueEntryId, Instant> claims, Instant now) {
        var bulk = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, DurableQueuedMessage.class, this.sharedQueueCollectionName);
        claims.forEach((id, deliveryTimestamp) -> bulk.updateOne(query(where("id").is(id)
                                                                                  .and("isBeingDelivered").is(true)
                                                                                  .and("deliveryTimestamp").is(deliveryTimestamp)),
                                                                 new Update().set("deliveryTimestamp", now)));
        var matched = bulk.execute().getMatchedCount();
        if (matched == claims.size()) {
            return claims.keySet();
        }
        if (matched == 0) {
            return Set.of();
        }
        return mongoTemplate.find(query(where("id").in(claims.keySet())
                                                   .and("isBeingDelivered").is(true)
                                                   .and("deliveryTimestamp").is(now)),
                                  DurableQueuedMessage.class,
                                  this.sharedQueueCollectionName)
                            .stream()
                            .map(DurableQueuedMessage::getId)
                            .collect(Collectors.toSet());
    }

    @Override
    public DurableQueueMessageObserver getMessageObserver() {
        return messageObserver;
    }

    /**
     * Set the {@link DurableQueueMessageObserver} notified of how each delivery ended. Wrapped in
     * {@link DurableQueueMessageObserver#safe(DurableQueueMessageObserver)}, so a failure inside it can never
     * affect message delivery.
     *
     * @param messageObserver the observer; use {@link DurableQueueMessageObserver#composite(java.util.List)} for several
     */
    public void setMessageObserver(DurableQueueMessageObserver messageObserver) {
        this.messageObserver = DurableQueueMessageObserver.safe(requireNonNull(messageObserver, "No messageObserver provided"));
    }

    /**
     * How long stopping a consumer waits for its running message handlers to finish before it interrupts them - see
     * {@link DurableQueues#consumerStopTimeout()}. Default {@link #DEFAULT_CONSUMER_STOP_TIMEOUT}.
     *
     * @param consumerStopTimeout the timeout; {@link Duration#ZERO} interrupts the handlers at once
     */
    public void setConsumerStopTimeout(Duration consumerStopTimeout) {
        requireNonNull(consumerStopTimeout, "No consumerStopTimeout provided");
        requireFalse(consumerStopTimeout.isNegative(), "consumerStopTimeout must not be negative");
        this.consumerStopTimeout = consumerStopTimeout;
    }

    @Override
    public Duration consumerStopTimeout() {
        return consumerStopTimeout;
    }

    /**
     * Should {@code queueMessage}/{@code queueMessages} fail when called outside a {@link UnitOfWork} or Spring transaction?
     * Default {@code false}: such an enqueue commits on its own, and each call site's first one is logged at WARN. In Spring Boot:
     * {@value EnqueueOutsideUnitOfWorkGuard#REQUIRE_ACTIVE_UNIT_OF_WORK_FOR_ENQUEUE_PROPERTY}. See {@link EnqueueOutsideUnitOfWorkGuard}.
     *
     * @param requireActiveUnitOfWorkForEnqueue {@code true} to throw {@link NoActiveUnitOfWorkException} instead
     */
    public void setRequireActiveUnitOfWorkForEnqueue(boolean requireActiveUnitOfWorkForEnqueue) {
        enqueueOutsideUnitOfWorkGuard.setRequireActiveUnitOfWork(requireActiveUnitOfWorkForEnqueue);
    }

    /**
     * @return whether an enqueue outside a {@link UnitOfWork} or Spring transaction fails - see
     * {@link #setRequireActiveUnitOfWorkForEnqueue(boolean)}
     */
    public boolean isRequireActiveUnitOfWorkForEnqueue() {
        return enqueueOutsideUnitOfWorkGuard.isRequireActiveUnitOfWork();
    }

    /**
     * An enqueue joins a Spring transaction (through {@code MongoTemplate}'s session synchronization) or the Essentials
     * {@link UnitOfWork} wrapping one. Without a {@link UnitOfWorkFactory}, any active Spring transaction counts.
     */
    private void checkEnqueue(QueueName queueName) {
        enqueueOutsideUnitOfWorkGuard.checkEnqueue(queueName,
                                                   unitOfWorkFactory != null
                                                   ? EnqueueOutsideUnitOfWorkGuard.isUnitOfWorkActive(unitOfWorkFactory)
                                                   : org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
    }

    @Override
    public final DurableQueues addInterceptor(DurableQueuesInterceptor interceptor) {
        requireNonNull(interceptor, "No interceptor provided");
        log.info("Adding interceptor: {}", interceptor);
        interceptor.setDurableQueues(this);
        interceptors.add(interceptor);
        sortInterceptorsByOrder(interceptors);
        return this;
    }

    @Override
    public final DurableQueues removeInterceptor(DurableQueuesInterceptor interceptor) {
        requireNonNull(interceptor, "No interceptor provided");
        log.info("Removing interceptor: {}", interceptor);
        interceptors.remove(interceptor);
        sortInterceptorsByOrder(interceptors);
        return this;
    }


    @Override
    public final Set<QueueName> getQueueNames() {
        var consumerQueueNames = durableQueueConsumers.keySet();
        var dbQueueNames = new HashSet<>(mongoTemplate.findDistinct(new Query(),
                                                                    "queueName",
                                                                    this.sharedQueueCollectionName,
                                                                    QueueName.class));

        dbQueueNames.addAll(consumerQueueNames);
        return dbQueueNames;
    }

    @Override
    public Set<QueueName> getActiveQueueNames() {
        return durableQueueConsumers.keySet();
    }

    @Override
    public final QueueEntryId queueMessage(QueueMessage operation) {
        requireNonNull(operation, "You must provide a QueueMessage instance");
        checkEnqueue(operation.getQueueName());
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> queueMessage(operation.queueName,
                                                                  operation.getMessage(),
                                                                  false,
                                                                  operation.getCauseOfEnqueuing(),
                                                                  operation.getDeliveryDelay()))
                .proceed();
    }

    @Override
    public final QueueEntryId queueMessageAsDeadLetterMessage(QueueMessageAsDeadLetterMessage operation) {
        requireNonNull(operation, "You must provide a QueueMessageAsDeadLetterMessage instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> queueMessage(operation.queueName,
                                                                  operation.getMessage(),
                                                                  true,
                                                                  Optional.ofNullable(operation.getCauseOfError()),
                                                                  Optional.empty()))
                .proceed();
    }

    protected final QueueEntryId queueMessage(QueueName queueName, Message message, boolean isDeadLetterMessage, Optional<Exception> causeOfEnqueuing, Optional<Duration> deliveryDelay) {
        requireNonNull(queueName, "You must provide a queueName");
        requireNonNull(message, "You must provide a message");
        requireNonNull(causeOfEnqueuing, "You must provide a causeOfEnqueuing option");
        requireNonNull(deliveryDelay, "You must provide a deliveryDelay option");

        var queueEntryId          = QueueEntryId.random();
        var addedTimestamp        = Instant.now();
        var nextDeliveryTimestamp = isDeadLetterMessage ? null : addedTimestamp.plus(deliveryDelay.orElse(Duration.ZERO));

        var isOrderedMessage = message instanceof OrderedMessage;
        log.trace("[{}:{}] Queuing {}{}message{} with nextDeliveryTimestamp {}",
                  queueName,
                  queueEntryId,
                  isDeadLetterMessage ? "Dead Letter " : "",
                  isOrderedMessage ? "Ordered " : "",
                  isOrderedMessage ? msg(" {}:{}", ((OrderedMessage) message).getKey(), ((OrderedMessage) message).getOrder()) : "",
                  nextDeliveryTimestamp);


        var durableQueuedMessage = createDurableQueuedMessage(queueName, isDeadLetterMessage, addedTimestamp, nextDeliveryTimestamp, message);

        mongoTemplate.save(durableQueuedMessage, this.sharedQueueCollectionName);
        if (!isDeadLetterMessage) {
            signalLocalConsumerWhenDue(queueName, nextDeliveryTimestamp);
        }
        log.debug("[{}:{}] Queued {}{}message{} with nextDeliveryTimestamp {}",
                  queueName,
                  queueEntryId,
                  isDeadLetterMessage ? "Dead Letter " : "",
                  isOrderedMessage ? "Ordered " : "",
                  isOrderedMessage ? msg(" {}:{}", ((OrderedMessage) message).getKey(), ((OrderedMessage) message).getOrder()) : "",
                  nextDeliveryTimestamp);

        return durableQueuedMessage.getId();
    }

    @Override
    public final Optional<QueuedMessage> getDeadLetterMessage(GetDeadLetterMessage operation) {
        requireNonNull(operation, "You must specify a GetDeadLetterMessage instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> getQueuedMessage(operation.queueEntryId, true))
                .proceed();
    }

    @Override
    public final Optional<QueueName> getQueueNameFor(QueueEntryId queueEntryId) {
        var query = new Query(where("id").is(queueEntryId.toString()));
        return Optional.ofNullable(mongoTemplate.findOne(query,
                                                         DurableQueuedMessage.class,
                                                         this.sharedQueueCollectionName))
                       .map(DurableQueuedMessage::getQueueName);

    }

    @Override
    public final Optional<QueuedMessage> getQueuedMessage(GetQueuedMessage operation) {
        requireNonNull(operation, "You must specify a GetQueuedMessage instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> getQueuedMessage(operation.queueEntryId, false))
                .proceed();
    }

    protected final Optional<QueuedMessage> getQueuedMessage(QueueEntryId queueEntryId, boolean isDeadLetterMessage) {
        var query = new Query(where("id").is(queueEntryId)
                                         .and("isDeadLetterMessage").is(isDeadLetterMessage));
        return Optional.ofNullable(mongoTemplate.findOne(query,
                                                         DurableQueuedMessage.class,
                                                         this.sharedQueueCollectionName))
                       .map(durableQueuedMessage -> durableQueuedMessage.setDeserializeMessagePayloadFunction(this::deserializeMessagePayload));
    }

    private Object deserializeMessagePayload(QueueName queueName, QueueEntryId queueEntryId, byte[] messagePayload, String messagePayloadType) {
        requireNonNull(queueName, "No queueName provided");
        requireNonNull(queueEntryId, "No queueEntryId provided");
        requireNonNull(messagePayload, "No messagePayload provided");
        requireNonNull(messagePayloadType, "No messagePayloadType provided");

        try {
            return jsonSerializer.deserialize(messagePayload, messagePayloadType);
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            throw new DurableQueueDeserializationException(msg("Failed to deserialize message payload of type {}", messagePayloadType), e, queueName, queueEntryId);
        }
    }

    @Override
    public final List<QueueEntryId> queueMessages(QueueMessages operation) {
        requireNonNull(operation, "You must provide a QueueMessages instance");
        operation.validate();
        checkEnqueue(operation.getQueueName());


        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {
                                                   var queueName             = operation.getQueueName();
                                                   var deliveryDelay         = operation.getDeliveryDelay();
                                                   var payloads              = operation.getMessages();
                                                   var addedTimestamp        = Instant.now();
                                                   var nextDeliveryTimestamp = addedTimestamp.plus(deliveryDelay.orElse(Duration.ZERO));


                                                   var messages = payloads.stream()
                                                                          .map(message -> createDurableQueuedMessage(queueName, false, addedTimestamp, nextDeliveryTimestamp, message))
                                                                          .collect(Collectors.toList());

                                                   var insertedEntryIds = mongoTemplate.insert(messages,
                                                                                               this.sharedQueueCollectionName)
                                                                                       .stream()
                                                                                       .map(DurableQueuedMessage::getId)
                                                                                       .collect(Collectors.toList());
                                                   if (insertedEntryIds.size() != payloads.size()) {
                                                       throw new DurableQueueException(msg("Attempted to queue {} messages but only inserted {} messages", payloads.size(), insertedEntryIds.size()),
                                                                                       queueName);
                                                   }

                                                   signalLocalConsumerWhenDue(queueName, nextDeliveryTimestamp);
                                                   log.debug("[{}] Queued {} Messages with nextDeliveryTimestamp {} and entry-id's: {}",
                                                             queueName,
                                                             payloads.size(),
                                                             nextDeliveryTimestamp,
                                                             insertedEntryIds);
                                                   return insertedEntryIds;
                                               }).proceed();
    }

    private DurableQueuedMessage createDurableQueuedMessage(QueueName queueName, boolean isDeadLetterMessage, Instant addedTimestamp, Instant nextDeliveryTimestamp, Message message) {
        byte[] jsonPayload;
        try {
            jsonPayload = jsonSerializer.serializeAsBytes(message.getPayload());
        } catch (JSONSerializationException e) {
            throw new DurableQueueException(msg("Failed to serialize message payload of type", message.getPayload().getClass().getName()), e, queueName);
        }

        var    deliveryMode = QueuedMessage.DeliveryMode.NORMAL;
        String key          = null;
        var    keyOrder     = -1L;
        if (message instanceof OrderedMessage) {
            var orderedMessage = (OrderedMessage) message;
            deliveryMode = QueuedMessage.DeliveryMode.IN_ORDER;
            key = requireNonNull(orderedMessage.getKey(), "An OrderedMessage requires a non null key");
            requireTrue(orderedMessage.getOrder() >= 0, "An OrderedMessage requires an order >= 0");
            keyOrder = orderedMessage.getOrder();
        }

        return new DurableQueuedMessage(QueueEntryId.random(),
                                        queueName,
                                        false,
                                        jsonPayload,
                                        message.getPayload().getClass().getName(),
                                        addedTimestamp,
                                        nextDeliveryTimestamp,
                                        null,
                                        0,
                                        0,
                                        null,
                                        isDeadLetterMessage,
                                        message.getMetaData(),
                                        deliveryMode,
                                        key,
                                        keyOrder);
    }

    @Override
    public final Optional<QueuedMessage> retryMessage(RetryMessage operation) {
        requireNonNull(operation, "You must provide a RetryMessage instance");
        operation.validate();
        claimHeartbeat.release(operation.queueEntryId);
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {


                                                   var nextDeliveryTimestamp = Instant.now().plus(operation.getDeliveryDelay());
                                                   var queueEntryId          = operation.queueEntryId;
                                                   var findMessageToRetry = query(where("id").is(queueEntryId)
                                                                                             .and("isBeingDelivered").is(true)
                                                                                 );

                                                   // Before 0.60.1 the due time was computed but never stored, so every retry was redelivered at once
                                                   var update = new Update().inc("redeliveryAttempts", 1)
                                                                            .set("isBeingDelivered", false)
                                                                            .set("deliveryTimestamp", null)
                                                                            .set("nextDeliveryTimestamp", nextDeliveryTimestamp)
                                                                            .set("lastDeliveryError", operation.getCauseForRetry() != null ? DeliveryErrorDescription.describe(operation.getCauseForRetry()) : RetryMessage.MANUALLY_REQUESTED_REDELIVERY);
                                                   var updateResult = mongoTemplate.findAndModify(findMessageToRetry,
                                                                                                  update,
                                                                                                  FindAndModifyOptions.options().returnNew(true),
                                                                                                  DurableQueuedMessage.class,
                                                                                                  this.sharedQueueCollectionName);
                                                   if (updateResult != null && !updateResult.isBeingDelivered) {
                                                       log.debug("[{}] Marked Message with id '{}' for Retry at {}. Message entry after update: {}",
                                                                 updateResult.queueName,
                                                                 queueEntryId,
                                                                 nextDeliveryTimestamp,
                                                                 updateResult);
                                                       signalLocalConsumerWhenDue(updateResult.queueName, nextDeliveryTimestamp);
                                                       return Optional.of((QueuedMessage) updateResult);
                                                   } else {
                                                       log.error("Failed to Mark Message with id '{}' for Retry", queueEntryId);
                                                       return Optional.<QueuedMessage>empty();
                                                   }
                                               }).proceed();
    }

    @Override
    public final Optional<QueuedMessage> releaseUndeliveredMessage(ReleaseUndeliveredMessage operation) {
        requireNonNull(operation, "You must provide a ReleaseUndeliveredMessage instance");
        operation.validate();
        claimHeartbeat.release(operation.queueEntryId);
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {
                                                   var nextDeliveryTimestamp = Instant.now().plus(operation.getDeliveryDelay());
                                                   var queueEntryId          = operation.queueEntryId;
                                                   var findMessageToRelease = query(where("id").is(queueEntryId)
                                                                                               .and("isBeingDelivered").is(true));

                                                   // Unlike retryMessage, neither redeliveryAttempts nor lastDeliveryError is touched: no handler ran
                                                   var update = new Update().set("isBeingDelivered", false)
                                                                            .set("deliveryTimestamp", null)
                                                                            .set("nextDeliveryTimestamp", nextDeliveryTimestamp);
                                                   var updateResult = mongoTemplate.findAndModify(findMessageToRelease,
                                                                                                  update,
                                                                                                  FindAndModifyOptions.options().returnNew(true),
                                                                                                  DurableQueuedMessage.class,
                                                                                                  this.sharedQueueCollectionName);
                                                   if (updateResult != null) {
                                                       log.debug("[{}] Released undelivered Message with id '{}' for delivery at {}. Message entry after update: {}",
                                                                 updateResult.queueName,
                                                                 queueEntryId,
                                                                 nextDeliveryTimestamp,
                                                                 updateResult);
                                                       signalLocalConsumerWhenDue(updateResult.queueName, nextDeliveryTimestamp);
                                                       return Optional.of((QueuedMessage) updateResult);
                                                   } else {
                                                       // Already acknowledged, deleted or reset by the stuck-message reset - nothing to release
                                                       log.debug("Didn't release Message with id '{}' as it is no longer being delivered", queueEntryId);
                                                       return Optional.<QueuedMessage>empty();
                                                   }
                                               }).proceed();
    }

    @Override
    public final Optional<QueuedMessage> markAsDeadLetterMessage(MarkAsDeadLetterMessage operation) {
        requireNonNull(operation, "You must provide a MarkAsDeadLetterMessage instance");
        operation.validate();
        claimHeartbeat.release(operation.queueEntryId);
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {


                                                   var queueEntryId                         = operation.queueEntryId;
                                                   var findMessageToMarkAsDeadLetterMessage = query(where("id").is(queueEntryId));

                                                   var update = new Update().set("isBeingDelivered", false)
                                                                            .set("deliveryTimestamp", null)
                                                                            .set("nextDeliveryTimestamp", null)
                                                                            .set("isDeadLetterMessage", true)
                                                                            .set("lastDeliveryError", operation.getCauseForBeingMarkedAsDeadLetter());
                                                   var updateResult = mongoTemplate.findAndModify(findMessageToMarkAsDeadLetterMessage,
                                                                                                  update,
                                                                                                  FindAndModifyOptions.options().returnNew(true),
                                                                                                  DurableQueuedMessage.class,
                                                                                                  this.sharedQueueCollectionName);
                                                   if (updateResult != null && updateResult.isDeadLetterMessage) {
                                                       log.debug("[{}] Marked message with id '{}' as Dead Letter Message. Message entry after update: {}", updateResult.queueName, queueEntryId, updateResult);
                                                       return Optional.of((QueuedMessage) updateResult);
                                                   } else {
                                                       log.error("Failed to Mark as Message message with id '{}' as Dead Letter Message", queueEntryId);
                                                       return Optional.<QueuedMessage>empty();
                                                   }
                                               }).proceed();
    }

    @Override
    public final boolean markAsDeadLetterMessageDirect(MarkAsDeadLetterMessageDirect operation) {
        requireNonNull(operation, "You must provide a MarkAsDeadLetterMessageDirect instance");
        operation.validate();
        claimHeartbeat.release(operation.queueEntryId);
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {

                                                   var queueEntryId                         = operation.queueEntryId;
                                                   var findMessageToMarkAsDeadLetterMessage = query(where("id").is(queueEntryId));

                                                   var update = new Update().set("isBeingDelivered", false)
                                                                            .set("deliveryTimestamp", null)
                                                                            .set("nextDeliveryTimestamp", null)
                                                                            .set("isDeadLetterMessage", true)
                                                                            .set("lastDeliveryError", operation.getCauseForBeingMarkedAsDeadLetter());
                                                   // Use updateFirst instead of findAndModify to avoid returning/deserializing the document
                                                   var updateResult = mongoTemplate.updateFirst(findMessageToMarkAsDeadLetterMessage,
                                                                                                update,
                                                                                                DurableQueuedMessage.class,
                                                                                                this.sharedQueueCollectionName);
                                                   if (updateResult.getModifiedCount() > 0) {
                                                       log.debug("Marked message with id '{}' as Dead Letter Message (direct, no return)", queueEntryId);
                                                       return true;
                                                   } else {
                                                       log.error("Failed to Mark message with id '{}' as Dead Letter Message (direct)", queueEntryId);
                                                       return false;
                                                   }
                                               }).proceed();
    }

    @Override
    public final Optional<QueuedMessage> resurrectDeadLetterMessage(ResurrectDeadLetterMessage operation) {
        requireNonNull(operation, "You must provide a ResurrectDeadLetterMessage instance");
        operation.validate();
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {


                                                   var nextDeliveryTimestamp = Instant.now().plus(operation.getDeliveryDelay());

                                                   var queueEntryId = operation.queueEntryId;
                                                   var findMessageToResurrect = query(where("id").is(queueEntryId)
                                                                                                 .and("isDeadLetterMessage").is(true));

                                                   var update = new Update()
                                                           .set("nextDeliveryTimestamp", nextDeliveryTimestamp)
                                                           .set("isDeadLetterMessage", false);
                                                   var updateResult = mongoTemplate.findAndModify(findMessageToResurrect,
                                                                                                  update,
                                                                                                  FindAndModifyOptions.options().returnNew(true),
                                                                                                  DurableQueuedMessage.class,
                                                                                                  this.sharedQueueCollectionName);

                                                   if (updateResult != null && !updateResult.isDeadLetterMessage) {
                                                       var isOrderedMessage = updateResult.deliveryMode == QueuedMessage.DeliveryMode.IN_ORDER;
                                                       log.debug("[{}] Resurrected Dead Letter {}Message with id '{}' {} and nextDeliveryTimestamp: {}. Message entry after update: {}",
                                                                 updateResult.queueName,
                                                                 isOrderedMessage ? "Ordered " : "",
                                                                 queueEntryId,
                                                                 isOrderedMessage ? "(key: " + updateResult.getKey() + ", order: " + updateResult.getKeyOrder() + ")" : "",
                                                                 nextDeliveryTimestamp,
                                                                 updateResult);
                                                       signalLocalConsumerWhenDue(updateResult.queueName, nextDeliveryTimestamp);
                                                       return Optional.of((QueuedMessage) updateResult);
                                                   } else {
                                                       log.error("Failed to resurrect Dead Letter Message with id '{}'", queueEntryId);
                                                       return Optional.<QueuedMessage>empty();
                                                   }
                                               }).proceed();
    }

    @Override
    public final boolean acknowledgeMessageAsHandled(AcknowledgeMessageAsHandled operation) {
        requireNonNull(operation, "You must provide a AcknowledgeMessageAsHandled instance");
        claimHeartbeat.release(operation.queueEntryId);

        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {
                                                   log.debug("Acknowledging-Message-As-Handled regarding Message with id '{}'", operation.queueEntryId);


                                                   var queueEntryId = operation.queueEntryId;
                                                   var messagesDeleted = mongoTemplate.remove(
                                                           query(
                                                                   where("_id").is(queueEntryId.toString())
                                                                               .and("isDeadLetterMessage").is(false)
                                                                ), this.sharedQueueCollectionName).getDeletedCount();
                                                   if (messagesDeleted == 1) {
                                                       log.debug("Acknowledged message as handled and deleted it. Id: '{}'", queueEntryId);
                                                       return true;
                                                   } else if (getDeadLetterMessage(new GetDeadLetterMessage(operation.queueEntryId)).isPresent()) {
                                                       log.debug("Couldn't acknowledge message as it was marked as a Dead-Letter-Message during the message handling. Id: '{}'", queueEntryId);
                                                       return true;
                                                   } else {
                                                       log.error("Couldn't Acknowledge with id '{}' - it may already have been deleted", queueEntryId);
                                                       return false;
                                                   }
                                               })
                .proceed();

    }

    @Override
    public final boolean deleteMessage(DeleteMessage operation) {
        requireNonNull(operation, "You must provide a DeleteMessage instance");
        claimHeartbeat.release(operation.queueEntryId);

        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {


                                                   var queueEntryId    = operation.queueEntryId;
                                                   var messagesDeleted = mongoTemplate.remove(query(where("_id").is(queueEntryId.toString())), this.sharedQueueCollectionName).getDeletedCount();
                                                   if (messagesDeleted == 1) {
                                                       log.debug("Deleted Message with id '{}'", queueEntryId);
                                                       return true;
                                                   } else {
                                                       log.error("Couldn't Delete Message with id '{}' - it may already have been deleted", queueEntryId);
                                                       return false;
                                                   }
                                               }).proceed();
    }

    @Override
    public final Optional<QueuedMessage> getNextMessageReadyForDelivery(GetNextMessageReadyForDelivery operation) {
        requireNonNull(operation, "You must specify a GetNextMessageReadyForDelivery instance");
        Optional<QueuedMessage> claimed = newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {
                                                   log.trace("[{}] Performing GetNextMessageReadyForDelivery", operation.queueName);

                                                   // Use a lock to ensure less WriteConflict if multiple competing threads are busy polling the same queue
                                                   var queueName = operation.queueName;
                                                   var lock      = localQueuePollLock.computeIfAbsent(queueName, queueName_ -> new ReentrantLock(true));
                                                   try {
                                                       if (!lock.tryLock(1, TimeUnit.SECONDS)) {
                                                           log.trace("[{}]Timed out waiting to acquire lock to poll for next message ready to be delivered", queueName);
                                                           return Optional.<QueuedMessage>empty();
                                                       }
                                                   } catch (InterruptedException e) {
                                                       Thread.currentThread().interrupt();
                                                       return Optional.<QueuedMessage>empty();
                                                   }
                                                   try {
                                                       resetMessagesStuckBeingDelivered(queueName);

                                                       var whereCriteria = where("queueName").is(queueName)
                                                                                             .and("nextDeliveryTimestamp").lte(Instant.now())
                                                                                             .and("isDeadLetterMessage").is(false)
                                                                                             .and("isBeingDelivered").is(false);
                                                       var excludedKeys = operation.getExcludeOrderedMessagesWithKey() != null ? operation.getExcludeOrderedMessagesWithKey() : List.of();
                                                       if (!excludedKeys.isEmpty()) {
                                                           whereCriteria.and("key").not().in(excludedKeys);
                                                       }

                                                       // Lowest key order first, so an ordered message's predecessor is claimed before it. Before
                                                       // 0.60.1 the two fields were passed as one ("keyOrder, nextDeliveryTimestamp"), a field no
                                                       // document has, so claims came in no particular order
                                                       var nextMessageReadyForDeliveryQuery = query(whereCriteria)
                                                               .with(Sort.by(Sort.Direction.ASC, "keyOrder", "nextDeliveryTimestamp"))
                                                               .limit(1);

                                                       var update = new Update().inc("totalDeliveryAttempts", 1)
                                                                                .set("isBeingDelivered", true)
                                                                                .set("deliveryTimestamp", Instant.now());

                                                       var nextMessageToDeliver = mongoTemplate.findAndModify(nextMessageReadyForDeliveryQuery,
                                                                                                              update,
                                                                                                              FindAndModifyOptions.options().returnNew(true),
                                                                                                              DurableQueuedMessage.class,
                                                                                                              this.sharedQueueCollectionName);

                                                       if (nextMessageToDeliver != null && nextMessageToDeliver.isBeingDelivered()) {
                                                           var deliverMessage = resolveIfMessageShouldBeDelivered(queueName, nextMessageToDeliver);

                                                           if (deliverMessage) {
                                                               log.debug("[{}] Found a message ready for delivery: {}", queueName, nextMessageToDeliver.id);
                                                               try {
                                                                   return Optional.of(nextMessageToDeliver)
                                                                                  .map(durableQueuedMessage -> {
                                                                                      durableQueuedMessage.setDeserializeMessagePayloadFunction(this::deserializeMessagePayload);
                                                                                      // Perform deserialization early to catch issues
                                                                                      durableQueuedMessage.getMessage();
                                                                                      return (QueuedMessage) durableQueuedMessage;
                                                                                  });
                                                               } catch (DurableQueueDeserializationException e) {
                                                                   log.error("[{}] Marking Message as DeadLetterMessage due to DurableQueueDeserializationException while deserializing message with id '{}'", operation.queueName, e.queueEntryId.get(), e);
                                                                   markAsDeadLetterMessageInternal(e);
                                                                   return Optional.<QueuedMessage>empty();
                                                               }
                                                           } else {
                                                               log.trace("[{}] Didn't find a message ready for delivery (deliverMessage: {} for '{}')", queueName, deliverMessage, nextMessageToDeliver.getId());
                                                               return Optional.<QueuedMessage>empty();
                                                           }
                                                       } else {
                                                           log.trace("[{}] Didn't find a message ready for delivery", queueName);
                                                           return Optional.<QueuedMessage>empty();
                                                       }
                                                   } catch (Exception e) {
                                                       if (isWriteConflict(e)) {
                                                           log.trace("[{}] WriteConflict finding next message ready for delivery. Will retry", queueName);
                                                           return Optional.<QueuedMessage>empty();
                                                       } else if (e instanceof UncategorizedMongoDbException && e.getCause() instanceof MongoInterruptedException) {
                                                           log.trace("[{}] MongoInterruptedException", queueName);
                                                           return Optional.<QueuedMessage>empty();
                                                       } else if (IOExceptionUtil.isIOException(e)) {
                                                           log.debug("[{}] Experienced a Mongo related IO exception '{}'", queueName, e.getClass().getSimpleName());
                                                           return Optional.<QueuedMessage>empty();
                                                       } else if (e instanceof IllegalStateException && Objects.equals(e.getMessage(), "state should be: open")) {
                                                           log.trace("[{}] Mongo Session is not open", queueName);
                                                           return Optional.<QueuedMessage>empty();
                                                       }
                                                       throw new DurableQueueException(msg("Failed to perform getNextMessageReadyForDelivery for queue '{}'", queueName), e, queueName);
                                                   } finally {
                                                       lock.unlock();
                                                   }
                                               }).proceed();
        claimHeartbeat.track(claimed);
        return claimed;
    }

    private void markAsDeadLetterMessageInternal(DurableQueueDeserializationException e) {
        // Use markAsDeadLetterMessageDirect to avoid deserializing the message again
        markAsDeadLetterMessageDirect(e.queueEntryId.get(), e);
    }

    private boolean resolveIfMessageShouldBeDelivered(QueueName queueName, DurableQueuedMessage nextMessageToDeliver) {
        if (nextMessageToDeliver.getDeliveryMode() == QueuedMessage.DeliveryMode.IN_ORDER) {
            // Check if there's another ordered message queued with the same key and a keyOrder lower than the one we found
            // in which case we need to return the message and adjust the message, so it won't be delivered immediately (or mark it as a dead letter messasge in case the message with a
            // lower keyOrder is marked as such

            var queuedMessagesWithSameKeyAndALowerKeyOrder = mongoTemplate.find(query(where("queueName")
                                                                                              .is(queueName)
                                                                                              .and("key").is(nextMessageToDeliver.getKey())
                                                                                              .and("keyOrder").lt(nextMessageToDeliver.getKeyOrder()))
                                                                                        .with(Sort.by(Sort.Direction.ASC, "keyOrder"))
                                                                                        .limit(10),
                                                                                DurableQueuedMessage.class,
                                                                                this.sharedQueueCollectionName);
            if (queuedMessagesWithSameKeyAndALowerKeyOrder.size() > 0) {
                var findOrderedMessagesWithTheSameKeyAndAHigherOrder = query(where("queueName").is(queueName.toString())
                                                                                               .and("key").is(nextMessageToDeliver.key)
                                                                                               .and("keyOrder").gt(nextMessageToDeliver.keyOrder));
                var firstDeadLetterMessage = queuedMessagesWithSameKeyAndALowerKeyOrder.stream()
                                                                                       .filter(DurableQueuedMessage::isDeadLetterMessage)
                                                                                       .findFirst();
                if (firstDeadLetterMessage.isPresent()) {
                    var firstDeadLetterMessageWithSameKey = firstDeadLetterMessage.get();

                    var updateResult = mongoTemplate.findAndModify(query(where("id").is(nextMessageToDeliver.id)),
                                                                   new Update().set("totalDeliveryAttempts", nextMessageToDeliver.getTotalDeliveryAttempts() - 1)
                                                                               .set("isBeingDelivered", false)
                                                                               .set("deliveryTimestamp", null)
                                                                               .set("isDeadLetterMessage", true)
                                                                               .set("lastDeliveryError", msg("Marked as Dead Letter Message because message '{}' with same key and lower order '{}' is already marked as a Dead Letter Message",
                                                                                                             firstDeadLetterMessageWithSameKey.getId(),
                                                                                                             firstDeadLetterMessageWithSameKey.getKeyOrder())),
                                                                   FindAndModifyOptions.options().returnNew(true),
                                                                   DurableQueuedMessage.class,
                                                                   this.sharedQueueCollectionName);
                    if (updateResult != null && !updateResult.isBeingDelivered()) {
                        var reason = msg("Resetting message with id '{}' (key: '{}', order: {}) as not being delivered and marking it as a Dead Letter Message, because message '{}' (order: {}) is marked as a Dead Letter Message",
                                         nextMessageToDeliver.getId(),
                                         nextMessageToDeliver.getKey(),
                                         nextMessageToDeliver.getKeyOrder(),
                                         firstDeadLetterMessageWithSameKey.getId(),
                                         firstDeadLetterMessageWithSameKey.getKeyOrder());
                        log.debug("** [{}] {}. Message entry after update: {}", updateResult.getQueueName(), reason, updateResult);
                    } else {
                        log.error("** Failed to update isBeingDelivered for message with id '{}'", nextMessageToDeliver.getId());
                    }


                    var markAsDeadLetterMessageUpdate = new Update().set("nextDeliveryTimestamp", null)
                                                                    .set("isDeadLetterMessage", true)
                                                                    .set("lastDeliveryError", msg("Marked as Dead Letter Message because message '{}' with same key and lower order '{}' is already marked as a Dead Letter Message",
                                                                                                  firstDeadLetterMessageWithSameKey.getId(),
                                                                                                  firstDeadLetterMessageWithSameKey.getKeyOrder()));
                    var updatedResult = mongoTemplate.updateMulti(findOrderedMessagesWithTheSameKeyAndAHigherOrder,
                                                                  markAsDeadLetterMessageUpdate,
                                                                  this.sharedQueueCollectionName);
                    if (updatedResult.getModifiedCount() > 0) {
                        log.debug("** [{}] Marked {} message(s) with key '{}' and order > '{}' as Dead Letter Messages, because Message '{}' with same key '{}' and lower order '{}' was already marked as a Dead Letter Message",
                                  queueName,
                                  updatedResult.getModifiedCount(),
                                  firstDeadLetterMessageWithSameKey.getKey(),
                                  firstDeadLetterMessageWithSameKey.getKeyOrder(),
                                  firstDeadLetterMessageWithSameKey.getId(),
                                  firstDeadLetterMessageWithSameKey.getKey(),
                                  firstDeadLetterMessageWithSameKey.getKeyOrder());
                    }
                    return false;
                } else {
                    var messageWithTheHighestNextDeliveryTimestamp = queuedMessagesWithSameKeyAndALowerKeyOrder.stream()
                                                                                                               .sorted(Comparator.comparing(DurableQueuedMessage::getNextDeliveryTimestamp).reversed())
                                                                                                               .findFirst()
                                                                                                               .get();
                    var nextDeliveryTimestamp = messageWithTheHighestNextDeliveryTimestamp.getNextDeliveryTimestamp().plus(100, ChronoUnit.MILLIS);
                    var adjustNextDeliveryTimestampUpdate = new Update().set("totalDeliveryAttempts", nextMessageToDeliver.getTotalDeliveryAttempts() - 1)
                                                                        .set("isBeingDelivered", false)
                                                                        .set("nextDeliveryTimestamp", nextDeliveryTimestamp.toInstant());
                    var updateResult = mongoTemplate.findAndModify(query(where("id").is(nextMessageToDeliver.id)),
                                                                   adjustNextDeliveryTimestampUpdate,
                                                                   FindAndModifyOptions.options().returnNew(true),
                                                                   DurableQueuedMessage.class,
                                                                   this.sharedQueueCollectionName);
                    if (updateResult != null && updateResult.getNextDeliveryTimestamp().equals(nextDeliveryTimestamp)) {
                        var reason = msg("Adjusting message nextDeliveryTimestamp for message with id '{}' (key: '{}', order: {}) to ´{}´ because message '{}' (order: {}) has nextDeliveryTimestamp '{}'",
                                         nextMessageToDeliver.getId(),
                                         nextMessageToDeliver.getKey(),
                                         nextMessageToDeliver.getKeyOrder(),
                                         nextDeliveryTimestamp,
                                         messageWithTheHighestNextDeliveryTimestamp.getId(),
                                         messageWithTheHighestNextDeliveryTimestamp.getKeyOrder(),
                                         messageWithTheHighestNextDeliveryTimestamp.getNextDeliveryTimestamp());
                        log.debug("** [{}] {}. Message entry after update: {}", updateResult.getQueueName(), reason, updateResult);
                        signalLocalConsumerWhenDue(queueName, nextDeliveryTimestamp.toInstant());
                    } else {
                        log.error("** Failed to update nextDeliveryTimestamp for message with id '{}'", nextMessageToDeliver.getId());
                    }

                    var higherOrderNextDeliveryTimestamp = nextDeliveryTimestamp.plus(100, ChronoUnit.MILLIS).toInstant();
                    var updateNextDeliveryTimestamp      = new Update().set("nextDeliveryTimestamp", higherOrderNextDeliveryTimestamp);

                    var updatedResult = mongoTemplate.updateMulti(findOrderedMessagesWithTheSameKeyAndAHigherOrder, updateNextDeliveryTimestamp, this.sharedQueueCollectionName);
                    if (updatedResult.getModifiedCount() > 0) {
                        signalLocalConsumerWhenDue(queueName, higherOrderNextDeliveryTimestamp);
                        log.debug("** [{}] Updated {} messages nextDeliveryTimestamp to '{}', because Message '{}' with same key '{}' and lower order '{}' has nextDeliveryTimestamp '{}'",
                                  queueName,
                                  updatedResult.getModifiedCount(),
                                  nextDeliveryTimestamp,
                                  messageWithTheHighestNextDeliveryTimestamp.getId(),
                                  messageWithTheHighestNextDeliveryTimestamp.getKey(),
                                  messageWithTheHighestNextDeliveryTimestamp.getKeyOrder(),
                                  messageWithTheHighestNextDeliveryTimestamp.getNextDeliveryTimestamp());
                    }

                    return false;
                }
            }
        }
        return true;
    }

    /**
     * This operation will scan for messages that has been marked as {@link QueuedMessage#isBeingDelivered()} for longer
     * than {@link #messageHandlingTimeoutMs}<br>
     * All messages found will have {@link QueuedMessage#isBeingDelivered()} and {@link QueuedMessage#getDeliveryTimestamp()}
     * reset<br>
     *
     * @param queueName the queue for which we're looking for messages stuck being marked as {@link QueuedMessage#isBeingDelivered()}
     */
    protected final void resetMessagesStuckBeingDelivered(QueueName queueName) {
        // Reset stuck messages
        {
            var now                            = Instant.now();
            var lastStuckMessageResetTimestamp = lastResetStuckMessagesCheckTimestamps.get(queueName);
            if (lastStuckMessageResetTimestamp == null || Duration.between(now, lastStuckMessageResetTimestamp).abs().toMillis() > messageHandlingTimeoutMs) {
                if (log.isDebugEnabled()) {
                    log.debug("[{}] Looking for messages stuck marked as isBeingDelivered. Last check was performed: {}", queueName, lastStuckMessageResetTimestamp);
                }
                var stuckMessagesQuery = query(where("queueName").is(queueName)
                                                                 .and("isBeingDelivered").is(true)
                                                                 .and("deliveryTimestamp").lte(now.minusMillis(messageHandlingTimeoutMs)));

                var update = new Update()
                        .inc("redeliveryAttempts", 1)
                        .set("lastDeliveryError", "Handler Processing of the Message was determined to have Timed Out")
                        .set("isBeingDelivered", false)
                        .set("nextDeliveryTimestamp", now)
                        .set("deliveryTimestamp", null);

                var updateResult = mongoTemplate.updateMulti(stuckMessagesQuery,
                                                             update,
                                                             this.sharedQueueCollectionName);
                if (updateResult.getModifiedCount() > 0) {
                    log.debug("[{}] Reset {} messages stuck marked as isBeingDelivered", queueName, updateResult.getModifiedCount());
                } else {
                    log.debug("[{}] Didn't find any messages being stuck marked as isBeingDelivered", queueName);
                }
                lastResetStuckMessagesCheckTimestamps.put(queueName, now);
            }
        }
    }

    @Override
    public final boolean hasMessagesQueuedFor(QueueName queueName) {
        return getTotalMessagesQueuedFor(queueName) > 0;
    }


    @Override
    public final boolean hasOrderedMessageQueuedForKey(QueueName queueName, String key) {
        requireNonNull(queueName, "No queueName provided");
        requireNonNull(key, "No key provided");
        return mongoTemplate.count(query(where("queueName").is(queueName)
                                         .and("key").is(key)
                                         .and("deliveryMode").is(QueuedMessage.DeliveryMode.IN_ORDER.name())),
                                   this.sharedQueueCollectionName) > 0;
    }

    @Override
    public final long getTotalMessagesQueuedFor(GetTotalMessagesQueuedFor operation) {
        requireNonNull(operation, "You must specify a GetTotalMessagesQueuedFor instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> mongoTemplate.count(query(where("queueName").is(operation.queueName)
                                                                                                 .and("isDeadLetterMessage").is(false)),
                                                                         this.sharedQueueCollectionName))
                .proceed();
    }

    @Override
    public QueuedMessageCounts getQueuedMessageCountsFor(GetQueuedMessageCountsFor operation) {
        requireNonNull(operation, "You must specify a GetQueuedMessageCountsFor instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> {
                                                   var now            = Instant.now();
                                                   var matchOperation = Aggregation.match(Criteria.where("queueName").is(operation.queueName));
                                                   var aggregation = Aggregation.newAggregation(
                                                           matchOperation,
                                                           Aggregation.group("isDeadLetterMessage")
                                                                      .count().as("count")
                                                                      .first("isDeadLetterMessage").as("isDeadLetterMessage"));
                                                   var results = mongoTemplate.aggregate(aggregation, this.sharedQueueCollectionName, Map.class);

                                                   var numberOfQueuedMessages           = 0L;
                                                   var numberOfQueuedDeadLetterMessages = 0L;

                                                   for (var result : results.getMappedResults()) {
                                                       boolean isDeadLetter = (boolean) result.get("isDeadLetterMessage");
                                                       int     count        = (int) result.get("count");
                                                       if (isDeadLetter) {
                                                           numberOfQueuedDeadLetterMessages = count;
                                                       } else {
                                                           numberOfQueuedMessages = count;
                                                       }
                                                   }

                                                   var beingDelivered = mongoTemplate.count(
                                                           Query.query(Criteria.where("queueName").is(operation.queueName)
                                                                               .and("isDeadLetterMessage").is(false)
                                                                               .and("isBeingDelivered").is(true)),
                                                           this.sharedQueueCollectionName);

                                                   var oldestReady = mongoTemplate.findOne(
                                                           Query.query(Criteria.where("queueName").is(operation.queueName)
                                                                               .and("isDeadLetterMessage").is(false)
                                                                               .and("isBeingDelivered").is(false)
                                                                               .and("nextDeliveryTimestamp").lte(now))
                                                                .with(Sort.by(Sort.Direction.ASC, "nextDeliveryTimestamp"))
                                                                .limit(1),
                                                           DurableQueuedMessage.class,
                                                           this.sharedQueueCollectionName);

                                                   return new QueuedMessageCounts(operation.queueName,
                                                                                  numberOfQueuedMessages,
                                                                                  numberOfQueuedDeadLetterMessages,
                                                                                  beingDelivered,
                                                                                  oldestReady != null && oldestReady.getNextDeliveryTimestamp() != null
                                                                                  ? oldestReady.getNextDeliveryTimestamp().toInstant()
                                                                                  : null);
                                               })
                .proceed();
    }

    @Override
    public final long getTotalDeadLetterMessagesQueuedFor(GetTotalDeadLetterMessagesQueuedFor operation) {
        requireNonNull(operation, "You must specify a GetTotalDeadLetterMessagesQueuedFor instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> mongoTemplate.count(query(where("queueName").is(operation.queueName)
                                                                                                 .and("isDeadLetterMessage").is(true)),
                                                                         this.sharedQueueCollectionName))
                .proceed();
    }

    @Override
    public final List<QueuedMessage> getQueuedMessages(GetQueuedMessages operation) {
        requireNonNull(operation, "You must specify a GetQueuedMessages instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> queryQueuedMessages(operation.queueName, operation.getQueueingSortOrder(), IncludeMessages.QUEUED_MESSAGES, operation.getStartIndex(), operation.getPageSize()))
                .proceed();
    }

    @Override
    public List<QueuedMessage> getDeadLetterMessages(GetDeadLetterMessages operation) {
        requireNonNull(operation, "You must specify a GetDeadLetterMessages instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> queryQueuedMessages(operation.queueName, operation.getQueueingSortOrder(), IncludeMessages.DEAD_LETTER_MESSAGES, operation.getStartIndex(), operation.getPageSize()))
                .proceed();
    }

    protected enum IncludeMessages {
        ALL, DEAD_LETTER_MESSAGES, QUEUED_MESSAGES
    }

    protected final List<QueuedMessage> queryQueuedMessages(QueueName queueName, QueueingSortOrder queueingSortOrder, IncludeMessages includeMessages, long startIndex, long pageSize) {
        requireNonNull(queueName, "No queueName provided");
        requireNonNull(queueingSortOrder, "No queueingOrder provided");
        requireNonNull(includeMessages, "No includeMessages provided");

        var criteria = new AtomicReference<>(where("queueName").is(queueName));
        switch (includeMessages) {
            case ALL:
                // Do nothing
                break;
            case DEAD_LETTER_MESSAGES:
                criteria.set(criteria.get().and("isDeadLetterMessage").is(true));
                break;
            case QUEUED_MESSAGES:
                criteria.set(criteria.get().and("isDeadLetterMessage").is(false));
                break;
            default:
                throw new IllegalArgumentException("Unsupported IncludeMessages value: " + includeMessages);
        }
        var sortDirection = switch (queueingSortOrder) {
            case ASC -> Sort.Direction.ASC;
            case DESC -> Sort.Direction.DESC;
        };

        // Messages can share their addedTimestamp: the id makes the order total, so that pages neither repeat nor skip a message
        return mongoTemplate.find(query(criteria.get())
                                          .with(Sort.by(sortDirection, "addedTimestamp", "id"))
                                          .limit((int) pageSize)
                                          .skip(startIndex),
                                  DurableQueuedMessage.class,
                                  this.sharedQueueCollectionName)
                            .stream()
                            .map(durableQueuedMessage -> durableQueuedMessage.setDeserializeMessagePayloadFunction(this::deserializeMessagePayload))
                            .collect(Collectors.toList());
    }

    @Override
    public final int purgeQueue(PurgeQueue operation) {
        requireNonNull(operation, "You must specify a PurgeQueue instance");
        return newInterceptorChainForOperation(operation,
                                               interceptors,
                                               (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                               () -> (int) mongoTemplate.remove(query(where("queueName").is(operation.queueName)), this.sharedQueueCollectionName).getDeletedCount())
                .proceed();
    }

    @Override
    public final List<NextQueuedMessage> queryForMessagesSoonReadyForDelivery(QueueName queueName, Instant withNextDeliveryTimestampAfter, int maxNumberOfMessagesToReturn) {
        requireNonNull(queueName, "No queueName provided");
        requireNonNull(withNextDeliveryTimestampAfter, "No withNextDeliveryTimestampAfter provided");
        var criteria = where("queueName").is(queueName.toString())
                                         .and("isDeadLetterMessage").is(false)
                                         .and("isBeingDelivered").in(false)
                                         .and("nextDeliveryTimestamp").gt(withNextDeliveryTimestampAfter);
        var query = query(criteria)
                .limit(maxNumberOfMessagesToReturn)
                .with(Sort.by(Sort.Direction.ASC, "nextDeliveryTimestamp"));

        query.fields()
             .include("addedTimestamp", "nextDeliveryTimestamp");
        return mongoTemplate.find(query,
                                  DurableQueuedMessage.class,
                                  this.sharedQueueCollectionName)
                            .stream()
                            .map(durableQueuedMessage -> new NextQueuedMessage(durableQueuedMessage.id,
                                                                               queueName,
                                                                               durableQueuedMessage.addedTimestamp,
                                                                               durableQueuedMessage.nextDeliveryTimestamp))
                            .collect(Collectors.toList());
    }

    @Override
    public final DurableQueueConsumer consumeFromQueue(ConsumeFromQueue operation) {
        requireNonNull(operation, "No operation provided");
        if (durableQueueConsumers.containsKey(operation.queueName)) {
            throw new DurableQueueException("There is already an DurableConsumer for this queue", operation.queueName);
        }
        operation.validate();
        return durableQueueConsumers.computeIfAbsent(operation.queueName, _queueName -> {
            MongoDurableQueueConsumer consumer = (MongoDurableQueueConsumer) newInterceptorChainForOperation(operation,
                                                                                                             interceptors,
                                                                                                             (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                                                                                             () -> (DurableQueueConsumer) new MongoDurableQueueConsumer(
                                                                                                                     operation,
                                                                                                                     DurableQueueConsumerDependencies.<MongoDurableQueues, SpringMongoTransactionAwareUnitOfWork, SpringMongoTransactionAwareUnitOfWorkFactory>builder()
                                                                                                                             .setUnitOfWorkFactory(unitOfWorkFactory)
                                                                                                                             .setDurableQueues(this)
                                                                                                                             .setRemoveDurableQueueConsumer(this::removeQueueConsumer)
                                                                                                                             .setPollingIntervalMs(operation.getPollingInterval().toMillis())
                                                                                                                             .setQueuePollingOptimizer(queuePollingOptimizerFactory.apply(operation))
                                                                                                                             .setInterceptors(interceptors)
                                                                                                                             .build())).proceed();
            if (started) {
                consumer.start();
            }
            log.info("[{}] {} - {} {}",
                     operation.queueName,
                     operation.consumerName,
                     started ? "Started" : "Created",
                     consumer.getClass().getSimpleName()
                    );
            return consumer;
        });
    }

    /**
     * Override this method to provide another {@link QueuePollingOptimizer} than the default {@link SimpleQueuePollingOptimizer}
     *
     * @param operation the operation for which the {@link QueuePollingOptimizer} will be responsible
     * @return the {@link QueuePollingOptimizer}
     */
    protected final QueuePollingOptimizer createQueuePollingOptimizerFor(ConsumeFromQueue operation) {
        var pollingIntervalMs = operation.getPollingInterval().toMillis();
        return new SimpleQueuePollingOptimizer(operation,
                                               (long) (pollingIntervalMs * 0.5d),
                                               pollingIntervalMs * 20);
    }

    /**
     * Tell this node's consumer of {@code queueName} when a message this node scheduled for later becomes deliverable -
     * a delayed enqueue, a retry, a delayed resurrection - so a consumer that had backed off while idle polls then,
     * rather than up to its backoff cap later. The change stream does not cover it: it reports the write, which resets
     * the backoff before the message is due, and the next empty poll backs off again.
     * <p>
     * Inside a Spring transaction - which a {@link SpringMongoTransactionAwareUnitOfWork} is - the consumer is told once
     * it commits, as a message that is rolled back never comes due. Outside one the write has already committed.
     */
    private void signalLocalConsumerWhenDue(QueueName queueName, Instant dueAt) {
        if (dueAt == null || !dueAt.isAfter(Instant.now())) {
            // Deliverable now - the change stream's messageAdded resets the backoff
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    tellLocalConsumerWhenDue(queueName, dueAt);
                }
            });
        } else {
            tellLocalConsumerWhenDue(queueName, dueAt);
        }
    }

    private void tellLocalConsumerWhenDue(QueueName queueName, Instant dueAt) {
        var consumer = durableQueueConsumers.get(queueName);
        if (consumer == null) {
            return;
        }
        try {
            consumer.getQueuePollingOptimizer().messageScheduledFor(dueAt);
        } catch (Exception e) {
            log.debug("[{}] Could not tell the local consumer when a message becomes deliverable", queueName, e);
        }
    }

    final void removeQueueConsumer(DurableQueueConsumer durableQueueConsumer) {
        requireNonNull(durableQueueConsumer, "You must provide a durableQueueConsumer");
        requireFalse(durableQueueConsumer.isStarted(), msg("Cannot remove DurableQueueConsumer '{}' since it's started!", durableQueueConsumer.queueName()));
        var operation = new StopConsumingFromQueue(durableQueueConsumer);
        try {
            newInterceptorChainForOperation(operation,
                                            interceptors,
                                            (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                            () -> {
                                                lastResetStuckMessagesCheckTimestamps.remove(operation.durableQueueConsumer.queueName());
                                                return (DurableQueueConsumer) durableQueueConsumers.remove(durableQueueConsumer.queueName());
                                            })
                    .proceed();
        } catch (Exception e) {
            log.error(msg("Failed to perform {}", operation), e);
        }
    }

    /**
     * Create the default {@link JSONSerializer}, with the canonical Essentials mapper configuration.
     */
    public static JSONSerializer createDefaultJSONSerializer() {
        return EssentialsObjectMappers.createJSONSerializer();
    }

    public static ObjectMapper createDefaultObjectMapper() {
        return EssentialsObjectMappers.createJackson3ObjectMapper();
    }



    @Document
    public static class DurableQueuedMessage implements QueuedMessage {
        @Id
        private QueueEntryId id;
        private QueueName    queueName;
        private boolean      isBeingDelivered;
        private byte[]       messagePayload;
        private String       messagePayloadType;
        private Instant      addedTimestamp;
        private Instant      nextDeliveryTimestamp;

        private Instant deliveryTimestamp;
        private int     totalDeliveryAttempts;
        private int     redeliveryAttempts;

        private String          lastDeliveryError;
        private boolean         isDeadLetterMessage;
        private MessageMetaData metaData;

        private DeliveryMode deliveryMode = DeliveryMode.NORMAL;
        private String       key;
        private long         keyOrder     = -1L;

        @Transient
        private transient QuadFunction<QueueName, QueueEntryId, byte[], String, Object> deserializeMessagePayloadFunction;
        @Transient
        private transient Message                                                       message;
        @Transient
        private           Duration                                                      manuallyRequestedRedeliveryDelay;

        public DurableQueuedMessage() {
        }

        /**
         * Create a {@link DurableQueuedMessageBuilder} that names every argument.
         *
         * @return the builder
         */
        public static DurableQueuedMessageBuilder builder() {
            return new DurableQueuedMessageBuilder();
        }

        /**
         * @param id                    the queue entry id
         * @param queueName             the queue the message belongs to
         * @param isBeingDelivered      whether the message is currently being delivered
         * @param messagePayload        the serialized payload
         * @param messagePayloadType    the payload's type name
         * @param addedTimestamp        when the message was enqueued
         * @param nextDeliveryTimestamp when the message next becomes a delivery candidate
         * @param deliveryTimestamp     when the message was last delivered
         * @param totalDeliveryAttempts total number of delivery attempts so far
         * @param redeliveryAttempts    number of redelivery attempts so far
         * @param lastDeliveryError     the last delivery error, or {@code null}
         * @param isDeadLetterMessage   whether the message has been dead-lettered
         * @param metaData              the message meta-data
         * @param deliveryMode          {@code NORMAL} or {@code IN_ORDER}
         * @param key                   the ordering key, or {@code null} for an unordered message
         * @param keyOrder              the order within {@code key}, or {@code -1} for an unordered message
         */
        DurableQueuedMessage(QueueEntryId id,
                                    QueueName queueName,
                                    boolean isBeingDelivered,
                                    byte[] messagePayload,
                                    String messagePayloadType,
                                    Instant addedTimestamp,
                                    Instant nextDeliveryTimestamp,
                                    Instant deliveryTimestamp,
                                    int totalDeliveryAttempts,
                                    int redeliveryAttempts,
                                    String lastDeliveryError,
                                    boolean isDeadLetterMessage,
                                    MessageMetaData metaData,
                                    DeliveryMode deliveryMode,
                                    String key,
                                    long keyOrder) {
            this.id = id;
            this.queueName = queueName;
            this.isBeingDelivered = isBeingDelivered;
            this.messagePayload = messagePayload;
            this.messagePayloadType = messagePayloadType;
            this.addedTimestamp = addedTimestamp;
            this.nextDeliveryTimestamp = nextDeliveryTimestamp;
            this.deliveryTimestamp = deliveryTimestamp;
            this.totalDeliveryAttempts = totalDeliveryAttempts;
            this.redeliveryAttempts = redeliveryAttempts;
            this.lastDeliveryError = lastDeliveryError;
            this.isDeadLetterMessage = isDeadLetterMessage;
            this.metaData = metaData;
            this.deliveryMode = deliveryMode;
            this.key = key;
            this.keyOrder = keyOrder;
        }

        @Override
        public QueueEntryId getId() {
            return id;
        }

        @Override
        public QueueName getQueueName() {
            return queueName;
        }

        @Override
        public boolean isBeingDelivered() {
            return isBeingDelivered;
        }

        public byte[] getMessagePayload() {
            return messagePayload;
        }

        public String getMessagePayloadType() {
            return messagePayloadType;
        }

        @Override
        public OffsetDateTime getAddedTimestamp() {
            return addedTimestamp.atOffset(ZoneOffset.UTC);
        }

        @Override
        public OffsetDateTime getNextDeliveryTimestamp() {
            return nextDeliveryTimestamp.atOffset(ZoneOffset.UTC);
        }

        @Override
        public int getTotalDeliveryAttempts() {
            return totalDeliveryAttempts;
        }

        @Override
        public int getRedeliveryAttempts() {
            return redeliveryAttempts;
        }

        @Override
        public String getLastDeliveryError() {
            return lastDeliveryError;
        }

        @Override
        public boolean isDeadLetterMessage() {
            return isDeadLetterMessage;
        }

        @Override
        public OffsetDateTime getDeliveryTimestamp() {
            return deliveryTimestamp.atOffset(ZoneOffset.UTC);
        }

        @Override
        public void markForRedeliveryIn(Duration deliveryDelay) {
            this.manuallyRequestedRedeliveryDelay = deliveryDelay;
        }

        @Override
        public boolean isManuallyMarkedForRedelivery() {
            return manuallyRequestedRedeliveryDelay != null;
        }

        @Override
        public Duration getRedeliveryDelay() {
            return manuallyRequestedRedeliveryDelay;
        }

        @Override
        public DeliveryMode getDeliveryMode() {
            return deliveryMode;
        }

        public String getKey() {
            return key;
        }

        public long getKeyOrder() {
            return keyOrder;
        }

        @Override
        public Message getMessage() {
            requireNonNull(deserializeMessagePayloadFunction, "Internal Error: deserializeMessagePayloadFunction is null");
            if (message == null) {
                switch (deliveryMode) {
                    case NORMAL:
                        message = new Message(deserializeMessagePayloadFunction.apply(queueName,
                                                                                      id,
                                                                                      messagePayload,
                                                                                      messagePayloadType),
                                              getMetaData());
                        break;
                    case IN_ORDER:
                        message = new OrderedMessage(deserializeMessagePayloadFunction.apply(queueName,
                                                                                             id,
                                                                                             messagePayload,
                                                                                             messagePayloadType),
                                                     key,
                                                     keyOrder,
                                                     getMetaData());

                        break;
                }
            }
            return message;
        }

        @Override
        public MessageMetaData getMetaData() {
            if (metaData == null) {
                metaData = new MessageMetaData();
            }
            return metaData;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            DurableQueuedMessage that = (DurableQueuedMessage) o;
            return id.equals(that.id);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id);
        }

        @Override
        public String toString() {
            return "DurableQueuedMessage{" +
                    "id=" + id +
                    ", queueName=" + queueName +
                    ", isBeingDelivered=" + isBeingDelivered +
                    ", messagePayloadType='" + messagePayloadType + '\'' +
                    ", addedTimestamp=" + addedTimestamp +
                    ", nextDeliveryTimestamp=" + nextDeliveryTimestamp +
                    ", deliveryTimestamp=" + deliveryTimestamp +
                    ", totalDeliveryAttempts=" + totalDeliveryAttempts +
                    ", redeliveryAttempts=" + redeliveryAttempts +
                    ", isDeadLetterMessage=" + isDeadLetterMessage +
                    ", manuallyRequestedRedeliveryDelay=" + manuallyRequestedRedeliveryDelay +
                    ", deliveryMode=" + deliveryMode +
                    ", key=" + key +
                    ", keyOrder=" + keyOrder +
                    ", metaData=" + metaData +
                    '}';
        }

        public DurableQueuedMessage setDeserializeMessagePayloadFunction(QuadFunction<QueueName, QueueEntryId, byte[], String, Object> deserializeMessagePayloadFunction) {
            this.deserializeMessagePayloadFunction = requireNonNull(deserializeMessagePayloadFunction, "No deserializeMessagePayloadFunction provided");
            return this;
        }
    }

    /**
     * Creates a builder for a {@link MongoDurableQueues}.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for {@link MongoDurableQueues}, obtained from {@link #builder()}.
     * <p>
     * The previously-{@code Optional} constructor parameters are plain nullable fields here, each with a
     * plain-value setter and an {@code Optional} overload.
     */
    public static final class Builder {
        private MongoTemplate mongoTemplate;
        private SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory;
        /**
         * Defaulted, matching {@code PostgresqlDurableQueuesBuilder}. Until 0.60 these were left unset on the
         * builder, on the reasoning that failing fast beats a silent fallback collection — but the convenience
         * constructors that supplied these very defaults still existed then. With those removed, the builder is
         * the only way in, so refusing to default them would make every caller restate the framework's own
         * defaults.
         */
        private JSONSerializer jsonSerializer            = createDefaultJSONSerializer();
        private String         sharedQueueCollectionName = DEFAULT_DURABLE_QUEUES_COLLECTION_NAME;
        private Function<ConsumeFromQueue, QueuePollingOptimizer> queuePollingOptimizerFactory;
        // Aligned with PostgresqlDurableQueuesBuilder, which defaults the same way. Until 0.40.x this builder
        // produced FullyTransactional (it delegated to the constructor taking a unitOfWorkFactory), so the two
        // implementations disagreed about what "the default queue" means — the same divergence that was closed on the
        // PostgreSQL side between its constructors and its builder. FullyTransactional is the side documented as
        // broken for retries and dead-lettering, which is why convergence goes this way. Behaviour change for existing
        // builder callers; called out in the migration guide.
        private Duration messageHandlingTimeout = DEFAULT_MESSAGE_HANDLING_TIMEOUT;

        private DurableQueueMessageObserver messageObserver = DurableQueueMessageObserver.none();

        private boolean requireActiveUnitOfWorkForEnqueue = false;
        /**
         * {@code null} (or {@link Duration#ZERO}): no claim heartbeat - see {@link #setMaxClaimRefreshDuration(Duration)}
         */
        private Duration maxClaimRefreshDuration = null;

        /**
         * @param mongoTemplate required
         * @return this builder
         */
        public Builder setMongoTemplate(MongoTemplate mongoTemplate) {
            this.mongoTemplate = mongoTemplate;
            return this;
        }

        /**
         * @param unitOfWorkFactory required
         * @return this builder
         */
        public Builder setUnitOfWorkFactory(SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory) {
            this.unitOfWorkFactory = unitOfWorkFactory;
            return this;
        }

        /**
         * @param jsonSerializer required
         * @return this builder
         */
        public Builder setJsonSerializer(JSONSerializer jsonSerializer) {
            this.jsonSerializer = jsonSerializer;
            return this;
        }

        /**
         * @param sharedQueueCollectionName required
         * @return this builder
         */
        public Builder setSharedQueueCollectionName(String sharedQueueCollectionName) {
            this.sharedQueueCollectionName = sharedQueueCollectionName;
            return this;
        }

        /**
         * @param queuePollingOptimizerFactory required
         * @return this builder
         */
        public Builder setQueuePollingOptimizerFactory(Function<ConsumeFromQueue, QueuePollingOptimizer> queuePollingOptimizerFactory) {
            this.queuePollingOptimizerFactory = queuePollingOptimizerFactory;
            return this;
        }


        /**
         * @param messageHandlingTimeout the timeout
         *                               for messages that have been delivered but not yet acknowledged. After it
         *                               elapses the delivery is reset and the message becomes a candidate again.
         *                               Defaults to {@link #DEFAULT_MESSAGE_HANDLING_TIMEOUT}
         * @return this builder
         */
        public Builder setMessageHandlingTimeout(Duration messageHandlingTimeout) {
            this.messageHandlingTimeout = messageHandlingTimeout;
            return this;
        }

        /**
         * @param messageObserver the {@link DurableQueueMessageObserver} notified of how each delivery ended.
         *                        Use {@link DurableQueueMessageObserver#composite(java.util.List)} for several.
         *                        Defaults to {@link DurableQueueMessageObserver#none()}. The observer is wrapped
         *                        in {@link DurableQueueMessageObserver#safe(DurableQueueMessageObserver)}, so a
         *                        failure inside it can never break delivery
         * @return this builder
         */
        public Builder setMessageObserver(DurableQueueMessageObserver messageObserver) {
            this.messageObserver = messageObserver;
            return this;
        }

        /**
         * @param requireActiveUnitOfWorkForEnqueue should {@code queueMessage}/{@code queueMessages} fail when called outside
         *                                          a {@code UnitOfWork} or Spring transaction? Default {@code false}: such an
         *                                          enqueue commits on its own, and each call site's first one is logged at WARN. See
         *                                          {@link EnqueueOutsideUnitOfWorkGuard}
         * @return this builder
         */
        public Builder setRequireActiveUnitOfWorkForEnqueue(boolean requireActiveUnitOfWorkForEnqueue) {
            this.requireActiveUnitOfWorkForEnqueue = requireActiveUnitOfWorkForEnqueue;
            return this;
        }

        /**
         * How long a running handler's claim is kept alive - the claim heartbeat, <b>off by default</b>.<br>
         * The stuck-message reset takes back a claim whose {@code deliveryTimestamp} is older than the
         * {@link #setMessageHandlingTimeout(Duration) messageHandlingTimeout}, so without the heartbeat a handler that
         * runs longer than the timeout on a live instance gets its message delivered a second time beside it. With a
         * positive duration, the instance running a handler refreshes that timestamp (one bulk write every third of the
         * timeout, written only for handlers that have run that long, so fast handlers cost nothing). A handler that runs
         * longer than this duration is no longer refreshed and a WARN is logged, so the message of a hung handler is
         * still taken back and redelivered. A message claimed by an instance that dies is not refreshed and is taken back
         * after the timeout. A common choice is {@link #DEFAULT_MAX_CLAIM_REFRESH_TIMEOUT_MULTIPLIER} times the timeout (5
         * minutes with the default 30 second timeout). {@code null} or {@link Duration#ZERO}: no heartbeat (the
         * default). Same option and semantics as {@code PostgresqlDurableQueuesBuilder#setMaxClaimRefreshDuration}; the
         * MongoDB driver's connection pool is not shared with the handlers' work the way a JDBC pool is, so no dedicated
         * connection is needed.<br>
         * Timing margin: a claim is due for a refresh once it has gone a third of the timeout without a write, and the
         * heartbeat runs every third of the timeout, so the worst-case gap between two writes of a claim is about two
         * thirds of the timeout plus the duration of a refresh. The remaining third must absorb a slow or failed refresh
         * (a failure is logged at WARN), the heartbeat thread running late, and the clock skew between this instance,
         * which writes the {@code deliveryTimestamp} from its own clock, and the instance running the stuck-message
         * reset. Keep the instances' clocks synchronised well within a third of the timeout.
         *
         * @param maxClaimRefreshDuration the duration - positive to enable the heartbeat; {@code null} or {@link Duration#ZERO} for none
         * @return this builder
         */
        public Builder setMaxClaimRefreshDuration(Duration maxClaimRefreshDuration) {
            if (maxClaimRefreshDuration != null) {
                requireFalse(maxClaimRefreshDuration.isNegative(), "maxClaimRefreshDuration must not be negative");
            }
            this.maxClaimRefreshDuration = maxClaimRefreshDuration;
            return this;
        }

        /**
         * @return the new {@link MongoDurableQueues}
         */
        public MongoDurableQueues build() {
            var durableQueues = new MongoDurableQueues(                             mongoTemplate,
                                          unitOfWorkFactory,
                                          messageHandlingTimeout,
                                          jsonSerializer,
                                          sharedQueueCollectionName,
                                          queuePollingOptimizerFactory);
            durableQueues.setMessageObserver(messageObserver);
            durableQueues.setRequireActiveUnitOfWorkForEnqueue(requireActiveUnitOfWorkForEnqueue);
            if (maxClaimRefreshDuration != null) {
                durableQueues.configureClaimHeartbeat(maxClaimRefreshDuration);
            }
            return durableQueues;
        }
    }

}
