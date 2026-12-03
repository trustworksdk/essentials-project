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

package dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward;

import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.reactive.EventHandler;
import org.slf4j.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.MessageConsumptionMode.SingleGlobalConsumer;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * The {@link Outbox} supports the transactional Store and Forward pattern from Enterprise Integration Patterns supporting At-Least-Once delivery guarantee.<br>
 * The {@link Outbox} pattern is used to handle outgoing messages, that are created as a side effect of adding/updating an entity in a database, but where the message infrastructure
 * (such as a Queue, Kafka, EventBus, etc.) that doesn't share the same underlying transactional resource as the database.<br>
 * Instead, you need to use an {@link Outbox} that can join in the same {@link UnitOfWork}/transactional-resource
 * that the database is using.<br>
 * IF the message is added to the {@link Outbox} in a transaction/{@link UnitOfWork} and the {@link UnitOfWork} is committed together (this is dependent on the underlying implementation - see {@link DurableQueueBasedOutboxes}).<br>
 * In case adding the message happens in a shared transaction/{@link UnitOfWork}, then if the transaction fails then both the entity and the message will be rolled back when then {@link UnitOfWork} rolls back.
 * <br>
 * After the {@link UnitOfWork} has been committed, the messages will be asynchronously delivered to the message consumer (typically in a new {@link UnitOfWork} dependent on the underlying implementation - see {@link DurableQueueBasedOutboxes}).<br>
 * The {@link Outbox} itself supports Message Redelivery in case the Message consumer experiences failures.<br>
 * This means that the Message consumer, registered with the {@link Outbox}, can and will receive Messages more than once and therefore its message handling has to be idempotent.
 * <p>
 * <b>Ordered Messages and Multi-Node Deployments</b><br>
 * If you're working with {@link OrderedMessage}'s (messages that must be processed in sequence based on their {@link OrderedMessage#getKey()} and {@link OrderedMessage#getOrder()}),
 * special configuration is required to guarantee ordering in multi-node deployments:
 * <ul>
 *   <li><b>Required Configuration:</b> The {@link Outbox} consumer MUST be configured with {@link OutboxConfig#getMessageConsumptionMode()} set to
 *       {@link MessageConsumptionMode#SingleGlobalConsumer}</li>
 *   <li><b>Why:</b> In a multi-node cluster where all {@link DurableQueues} instances act as competing consumers, messages with the same
 *       {@link OrderedMessage#getKey()} but different {@link OrderedMessage#getOrder()}'s can be processed out of order across nodes,
 *       since coordination only occurs within a single {@link DurableQueues} instance</li>
 *   <li><b>How it Works:</b> {@link MessageConsumptionMode#SingleGlobalConsumer} uses a {@link FencedLock} to ensure only ONE node
 *       in the cluster actively consumes from the {@link Outbox} at any time, with automatic failover to standby nodes</li>
 *   <li><b>Parallel Processing:</b> The active node can still utilize multiple parallel threads (configured via
 *       {@link OutboxConfig#numberOfParallelMessageConsumers}) to process messages with different keys concurrently</li>
 *   <li><b>Ordering Guarantee:</b> This configuration guarantees that {@link OrderedMessage}'s are delivered in
 *       {@link OrderedMessage#getOrder()} per {@link OrderedMessage#getKey()} across the entire cluster, regardless of how many
 *       parallel message consumers you configure</li>
 * </ul>
 * <p>
 * <b>Example Configuration for Ordered Messages:</b>
 * <pre>{@code
 * Outbox outbox = outboxes.getOrCreateOutbox(
 *     OutboxConfig.builder()
 *         .setOutboxName(OutboxName.of("NotificationsOutbox"))
 *         .setMessageConsumptionMode(MessageConsumptionMode.SingleGlobalConsumer)  // Required for OrderedMessages
 *         .setNumberOfParallelMessageConsumers(10)  // Can still use multiple threads on the active node
 *         .setRedeliveryPolicy(redeliveryPolicy)
 *         .build(),
 *     messageConsumer
 * );
 * }</pre>
 * <p>
 * <b>How Ordering is Maintained:</b>
 * <ol>
 *   <li><b>Lock Acquisition:</b> One node acquires the {@link FencedLock} and becomes the active consumer</li>
 *   <li><b>Other Nodes Standby:</b> All other nodes wait in standby mode, monitoring the lock</li>
 *   <li><b>Ordered Processing:</b> The active node ensures messages with the same key are processed sequentially
 *       (coordinated by the message fetcher), while different keys can be processed in parallel across worker threads</li>
 *   <li><b>Failover:</b> If the active node fails, another node automatically acquires the lock and continues processing</li>
 * </ol>
 * <p>
 * <b>Important Notes:</b>
 * <ul>
 *   <li><b>Single Node Deployments:</b> Ordering works automatically even without {@link MessageConsumptionMode#SingleGlobalConsumer},
 *       but using it doesn't hurt performance and makes your configuration consistent across environments</li>
 *   <li><b>Idempotency:</b> Always design message handlers to be idempotent, as {@link FencedLock} provides strong but not perfect
 *       guarantees (see {@link FencedLockManager} for limitations)</li>
 *   <li><b>Performance Trade-off:</b> {@link MessageConsumptionMode#SingleGlobalConsumer} limits consumption to one active node at a time,
 *       which may reduce overall throughput compared to {@link MessageConsumptionMode#GlobalCompetingConsumers} where all nodes actively consume.
 *       However, the active node can still use multiple parallel threads for processing messages with different keys.</li>
 * </ul>
 *
 * @see DurableQueueBasedOutboxes
 * @see OrderedMessage
 * @see MessageConsumptionMode
 * @see DurableQueues
 * @see FencedLock
 * @see FencedLockManager
 */
public interface Outboxes {
    /**
     * Get an existing {@link Outbox} instance or create a new instance. If an existing {@link Outbox} with a matching {@link OutboxName} is already
     * created then that instance is returned (irrespective of whether the redeliveryPolicy, etc. have the same values)
     *
     * @param outboxConfig    the outbox configuration
     * @param messageConsumer the asynchronous message consumer. See {@link PatternMatchingMessageHandler}
     * @return the {@link Outbox}
     */
    Outbox getOrCreateOutbox(OutboxConfig outboxConfig,
                             Consumer<Message> messageConsumer);

    /**
     * Get an existing {@link Outbox} instance or create a new instance. If an existing {@link Outbox} with a matching {@link OutboxName} is already
     * created then that instance is returned (irrespective of whether the redeliveryPolicy, etc. have the same values)<br>
     * Remember to call {@link Outbox#consume(Consumer)} to start consuming messages
     *
     * @param outboxConfig the outbox configuration
     * @return the {@link Outbox}
     */
    Outbox getOrCreateOutbox(OutboxConfig outboxConfig);

    /**
     * Get an existing {@link Outbox} instance or create a new instance that forwards to an {@link EventHandler}.<br>
     * If an existing {@link Outbox} with a matching {@link OutboxName} is already
     * created then that instance is returned (irrespective of whether the redeliveryPolicy, etc. have the same values)
     *
     * @param outboxConfig the outbox configuration
     * @param eventHandler the asynchronous event handler
     * @return the {@link Outbox}
     */
    default Outbox getOrCreateForwardingOutbox(OutboxConfig outboxConfig,
                                               EventHandler eventHandler) {
        requireNonNull(eventHandler, "No eventHandler provided");
        return getOrCreateOutbox(outboxConfig,
                                 message -> eventHandler.handle(message.getPayload()));
    }

    /**
     * Get all the {@link Outbox} instances managed by this {@link Outboxes} instance
     *
     * @return all the {@link Outbox} instances managed by this {@link Outboxes} instance
     */
    Collection<Outbox> getOutboxes();

    /**
     * Create an {@link Outboxes} instance that uses a {@link DurableQueues} as its storage and message delivery mechanism.
     *
     * @param durableQueues     The {@link DurableQueues} implementation used by the {@link Outboxes} instance returned
     * @param fencedLockManager the {@link FencedLockManager} used for {@link Outbox}'s that use {@link MessageConsumptionMode#SingleGlobalConsumer}
     * @return the {@link Outboxes} instance
     */
    static Outboxes durableQueueBasedOutboxes(DurableQueues durableQueues,
                                              FencedLockManager fencedLockManager) {
        return new DurableQueueBasedOutboxes(durableQueues,
                                             fencedLockManager);
    }

    /**
     * {@link Outboxes} variant that uses {@link DurableQueues} as the underlying implementation.<br>
     * ONLY in cases where the underlying {@link DurableQueues} is associated with a {@link UnitOfWorkFactory} will
     * the {@link Outbox} message consumption be performed within {@link UnitOfWork}, otherwise
     * message consumption isn't performed with a {@link UnitOfWork}
     */
    class DurableQueueBasedOutboxes implements Outboxes {
        private final DurableQueues                     durableQueues;
        private final FencedLockManager                 fencedLockManager;
        private       ConcurrentMap<OutboxName, Outbox> outboxes = new ConcurrentHashMap<>();

        public DurableQueueBasedOutboxes(DurableQueues durableQueues, FencedLockManager fencedLockManager) {
            this.durableQueues = requireNonNull(durableQueues, "No durableQueues instance provided");
            this.fencedLockManager = requireNonNull(fencedLockManager, "No fencedLockManager instance provided");
        }

        @SuppressWarnings("unchecked")
        @Override
        public Outbox getOrCreateOutbox(OutboxConfig outboxConfig) {
            requireNonNull(outboxConfig.getOutboxName(), "No outboxName provided");
            return outboxes.computeIfAbsent(outboxConfig.getOutboxName(), outboxName_ -> new DurableQueueBasedOutbox(outboxConfig));
        }

        @SuppressWarnings("unchecked")
        @Override
        public Outbox getOrCreateOutbox(OutboxConfig outboxConfig, Consumer<Message> messageConsumer) {
            requireNonNull(outboxConfig.getOutboxName(), "No outboxName provided");
            return outboxes.computeIfAbsent(outboxConfig.getOutboxName(), outboxName_ -> new DurableQueueBasedOutbox(outboxConfig,
                                                                                                                     messageConsumer));
        }

        @Override
        public Collection<Outbox> getOutboxes() {
            return outboxes.values();
        }

        public class DurableQueueBasedOutbox implements Outbox {
            private static final Logger            log = LoggerFactory.getLogger(DurableQueueBasedOutbox.class);
            private              Consumer<Message> messageConsumer;
            public final QueueName            outboxQueueName;
            public final OutboxConfig         config;
            private volatile DurableQueueConsumer durableQueueConsumer;
            /**
             * Taken by both {@link LockCallback} methods of the {@link MessageConsumptionMode#SingleGlobalConsumer} mode, so
             * a <code>lockReleased</code> that runs before a still-running <code>lockAcquired</code> (possible during a shutdown,
             * see {@link LockCallback}) is seen by it
             */
            private final    Object               lockCallbackMonitor = new Object();

            public DurableQueueBasedOutbox(OutboxConfig config,
                                           Consumer<Message> messageConsumer) {
                this(config);
                consume(messageConsumer);
            }

            public DurableQueueBasedOutbox(OutboxConfig config) {
                this.config = requireNonNull(config, "No outboxConfig provided");
                outboxQueueName = config.outboxName.asQueueName();
            }

            @Override
            public Outbox setMessageConsumer(Consumer<Message> messageConsumer) {
                this.messageConsumer = requireNonNull(messageConsumer, "No messageConsumer provided");
                verifyNonTransactionalMessageHandlersAreSupported();
                return this;
            }

            /**
             * An {@link Outbox} always owns the {@link UnitOfWork} boundary itself - see
             * {@link #handleMessage(QueuedMessage)} - so there is no {@link UnitOfWork}-free window to offer a handler
             * declared with {@link UnitOfWorkMode#NONE}. Reject it at wiring time rather than silently performing its
             * blocking call inside a database transaction.
             */
            private void verifyNonTransactionalMessageHandlersAreSupported() {
                // Resolved first, so that a consumer without UnitOfWorkMode.NONE handlers - the common case - causes no
                // interaction with the DurableQueues here at all
                if (!MessageHandlerMethods.hasNonTransactionalMessageHandlers(messageConsumer)) {
                    return;
                }
                // Without a UnitOfWorkFactory no UnitOfWork is opened around the delivery either, so the handler does
                // get the UnitOfWork-free window it asked for
                if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                    throw new IllegalStateException(msg("Outbox '{}' has a message consumer with one or more @MessageHandler methods declared with UnitOfWorkMode.NONE, " +
                                                        "which an Outbox doesn't support - it wraps every message delivery in a UnitOfWork of its own. " +
                                                        "Use an Inbox with a consumer that owns the UnitOfWork boundary, e.g. an EventProcessor, for handlers that need to perform blocking I/O",
                                                        config.outboxName));
                }
            }

            @Override
            public Outbox consume(Consumer<Message> messageConsumer) {
                if (this.messageConsumer != null) {
                    throw new IllegalStateException("Outbox already has a message consumer");
                }
                setMessageConsumer(messageConsumer);
                startConsuming();
                return this;
            }

            @Override
            public boolean hasAMessageConsumer() {
                return messageConsumer != null;
            }

            @Override
            public boolean isConsumingMessages() {
                return durableQueueConsumer != null;
            }


            @Override
            public Outbox startConsuming() {
                if (this.messageConsumer == null) {
                    throw new IllegalStateException("No message consumer specified. Please call #setMessageConsumer");
                }
                log.info("Starting Consuming from Outbox '{}'", config.outboxName);
                switch (config.messageConsumptionMode) {
                    case SingleGlobalConsumer:
                        var lockName = config.outboxName.asLockName();
                        log.info("Creating FencedLock '{}' for Consumer for Outbox '{}'", lockName, config.outboxName);

                        fencedLockManager.acquireLockAsync(config.outboxName.asLockName(),
                                                           LockCallback.builder()
                                                                       .onLockAcquired(lock -> {
                                                                           synchronized (lockCallbackMonitor) {
                                                                               // During a shutdown lockReleased can run before this callback (see
                                                                               // LockCallback): a consumer started now would run without the lock
                                                                               if (!lock.isLocked()) {
                                                                                   log.info("FencedLock '{}' for Outbox '{}' was released before lockAcquired ran - not starting the Exclusive DurableQueueConsumer", lockName, config.outboxName);
                                                                                   return;
                                                                               }
                                                                               log.info("FencedLock '{}' for Outbox '{}' was ACQUIRED - will start Exclusive DurableQueueConsumer", lockName, config.outboxName);
                                                                               durableQueueConsumer = consumeFromDurableQueue(lock);
                                                                               log.info("Exclusive DurableQueueConsumer for Outbox '{}': {}", config.outboxName, durableQueueConsumer);
                                                                           }
                                                                       })
                                                                       .onLockReleased(lock -> {
                                                                           synchronized (lockCallbackMonitor) {
                                                                               if (durableQueueConsumer != null) {
                                                                                   log.info("FencedLock '{}' for Outbox '{}' was RELEASED - will stop Exclusive DurableQueueConsumer: {}", lockName, config.outboxName, durableQueueConsumer);
                                                                                   durableQueueConsumer.cancel();
                                                                                   log.info("Stopped Exclusive DurableQueueConsumer for Outbox '{}': {}", config.outboxName, durableQueueConsumer);
                                                                                   // Cleared, so isConsumingMessages() reports false and a later lockReleased that overlaps a lockAcquired (shutdown) WARNs instead of cancelling this stale consumer again
                                                                                   durableQueueConsumer = null;
                                                                               } else {
                                                                                   log.warn("FencedLock '{}' for Outbox '{}' was RELEASED - didn't find an Exclusive DurableQueueConsumer!", lockName, config.outboxName);
                                                                               }
                                                                           }
                                                                       })
                                                                       .build());
                        break;
                    case GlobalCompetingConsumers:
                        log.info("Starting Non-Exclusive DurableQueueConsumer for Outbox '{}'", config.outboxName);
                        durableQueueConsumer = consumeFromDurableQueue(null);
                        log.info("Non-Exclusive DurableQueueConsumer for Outbox '{}': {}", config.outboxName, durableQueueConsumer);
                        break;
                    default:
                        throw new IllegalStateException("Unexpected messageConsumptionMode: " + config.messageConsumptionMode);
                }
                return this;
            }

            @Override
            public Outbox stopConsuming() {
                if (messageConsumer != null) {
                    log.info("Stop Consuming from Outbox '{}'", config.outboxName);
                    switch (config.messageConsumptionMode) {
                        case SingleGlobalConsumer:
                            var lockName = config.outboxName.asLockName();
                            log.info("CancelAsyncLockAcquiring FencedLock '{}' for Outbox '{}'", lockName, config.outboxName);
                            fencedLockManager.cancelAsyncLockAcquiring(lockName);
                            break;
                        case GlobalCompetingConsumers:
                            if (durableQueueConsumer != null) {
                                log.info("Stopping Non-Exclusive DurableQueueConsumer for Outbox '{}': {}", config.outboxName, durableQueueConsumer);
                                durableQueueConsumer.cancel();
                                durableQueueConsumer = null;
                            }
                            break;
                        default:
                            throw new IllegalStateException("Unexpected messageConsumptionMode: " + config.messageConsumptionMode);
                    }
                    messageConsumer = null;
                }
                return this;
            }

            @Override
            public OutboxName name() {
                return config.outboxName;
            }

            @Override
            public void deleteAllMessages() {
                durableQueues.purgeQueue(outboxQueueName);
            }

            @Override
            public Outbox sendMessages(List<Message> messages) {
                durableQueues.queueMessages(outboxQueueName, messages);
                return this;
            }

            @Override
            public Outbox sendMessages(List<Message> messages, Duration deliveryDelay) {
                durableQueues.queueMessages(outboxQueueName,
                                            messages,
                                            deliveryDelay);
                return this;
            }

            @Override
            public Outbox sendMessage(Message payload) {
                durableQueues.queueMessage(outboxQueueName,
                                           payload);
                return this;
            }

            @Override
            public Outbox sendMessage(Message payload, Duration deliveryDelay) {
                durableQueues.queueMessage(outboxQueueName,
                                           payload,
                                           deliveryDelay);
                return this;
            }

            private DurableQueueConsumer consumeFromDurableQueue(FencedLock lock) {
                return durableQueues.consumeFromQueue(outboxQueueName,
                                                      config.redeliveryPolicy,
                                                      config.numberOfParallelMessageConsumers,
                                                      queuedMessage -> {
                                                          if (config.messageConsumptionMode == SingleGlobalConsumer) {
                                                              queuedMessage.getMetaData().put(MessageMetaData.FENCED_LOCK_TOKEN,
                                                                                              lock.getCurrentToken().toString());
                                                          }
                                                          handleMessage(queuedMessage);
                                                      });
            }

            @SuppressWarnings("unchecked")
            private void handleMessage(QueuedMessage queuedMessage) {
                if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                    durableQueues.getUnitOfWorkFactory().get()
                                 .usingUnitOfWork(() -> messageConsumer.accept(queuedMessage.getMessage()));
                } else {
                    messageConsumer.accept(queuedMessage.getMessage());
                }
            }

            @Override
            public long getNumberOfOutgoingMessages() {
                return durableQueues.getTotalMessagesQueuedFor(outboxQueueName);
            }

            @Override
            public String toString() {
                return "DurableQueueBasedOutbox{" +
                        "config=" + config + ", " +
                        "outboxQueueName=" + outboxQueueName +
                        '}';
            }

        }
    }
}
