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
import dk.trustworks.essentials.reactive.command.CommandBus;
import org.slf4j.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.MessageConsumptionMode.SingleGlobalConsumer;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * The {@link Inbox} supports the transactional Store and Forward pattern from Enterprise Integration Patterns supporting At-Least-Once delivery guarantee.<br>
 * The {@link Inbox} pattern is used to handle incoming messages from a message infrastructure (such as a Queue, Kafka, EventBus, etc.). <br>
 * The message is added to the {@link Inbox} in a transaction/{@link UnitOfWork} and afterward the message is Acknowledged (ACK) with the message infrastructure and the {@link UnitOfWork} is committed.<br>
 * If the ACK fails then the message infrastructure will attempt to redeliver the message to the {@link Inbox}, since the message infrastructure and the {@link Inbox}
 * don't share the same transactional resource. This means that messages received from the message infrastructure
 * can be added more than once to the {@link Inbox}.<br>
 * <br>
 * After the {@link UnitOfWork} has been committed, the messages will be asynchronously delivered to the message consumer (typically in a new {@link UnitOfWork} dependent on the underlying implementation - see {@link DurableQueueBasedInboxes}).<br>
 * The {@link Inbox} itself supports Message Redelivery in case the Message consumer experiences failures.<br>
 * This means that the Message consumer, registered with the {@link Inbox}, can and will receive Messages more than once and therefore its message handling has to be idempotent.
 * <p>
 * <b>Ordered Messages and Multi-Node Deployments</b><br>
 * If you're working with {@link OrderedMessage}'s (messages that must be processed in sequence based on their {@link OrderedMessage#getKey()} and {@link OrderedMessage#getOrder()}),
 * special configuration is required to guarantee ordering in multi-node deployments:
 * <ul>
 *   <li><b>Required Configuration:</b> The {@link Inbox} consumer MUST be configured with {@link InboxConfig#getMessageConsumptionMode()} set to
 *       {@link MessageConsumptionMode#SingleGlobalConsumer}</li>
 *   <li><b>Why:</b> In a multi-node cluster where all {@link DurableQueues} instances act as competing consumers, messages with the same
 *       {@link OrderedMessage#getKey()} but different {@link OrderedMessage#getOrder()}'s can be processed out of order across nodes,
 *       since coordination only occurs within a single {@link DurableQueues} instance</li>
 *   <li><b>How it Works:</b> {@link MessageConsumptionMode#SingleGlobalConsumer} uses a {@link FencedLock} to ensure only ONE node
 *       in the cluster actively consumes from the {@link Inbox} at any time, with automatic failover to standby nodes</li>
 *   <li><b>Parallel Processing:</b> The active node can still utilize multiple parallel threads (configured via
 *       {@link InboxConfig#numberOfParallelMessageConsumers}) to process messages with different keys concurrently</li>
 *   <li><b>Ordering Guarantee:</b> This configuration guarantees that {@link OrderedMessage}'s are delivered in
 *       {@link OrderedMessage#getOrder()} per {@link OrderedMessage#getKey()} across the entire cluster, regardless of how many
 *       parallel message consumers you configure</li>
 * </ul>
 * <p>
 * <b>Example Configuration for Ordered Messages:</b>
 * <pre>{@code
 * Inbox inbox = inboxes.getOrCreateInbox(
 *     InboxConfig.builder()
 *         .setInboxName(InboxName.of("OrderEventsInbox"))
 *         .setMessageConsumptionMode(MessageConsumptionMode.SingleGlobalConsumer)  // Required for OrderedMessages
 *         .setNumberOfParallelMessageConsumers(10)  // Can still use multiple threads on the active node
 *         .setRedeliveryPolicy(redeliveryPolicy)
 *         .build(),
 *     messageHandler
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
 * @see DurableQueueBasedInboxes
 * @see OrderedMessage
 * @see MessageConsumptionMode
 * @see DurableQueues
 * @see FencedLock
 * @see FencedLockManager
 */
public interface Inboxes {
    /**
     * Get an existing {@link Inbox} instance or create a new instance. If an existing {@link Inbox} with a matching {@link InboxName} is already
     * created then that instance is returned (irrespective of whether the redeliveryPolicy, etc. have the same values)<br>
     * Remember to call {@link Outbox#consume(Consumer)} to start consuming messages
     *
     * @param inboxConfig the inbox configuration
     * @return the {@link Inbox}
     */
    Inbox getOrCreateInbox(InboxConfig inboxConfig);

    /**
     * Get an existing {@link Inbox} instance or create a new instance. If an existing {@link Inbox} with a matching {@link InboxName} is already
     * created then that instance is returned (irrespective of whether the redeliveryPolicy, etc. have the same values)
     *
     * @param inboxConfig     the inbox configuration
     * @param messageConsumer the asynchronous message consumer. See {@link PatternMatchingMessageHandler}
     * @return the {@link Inbox}
     */
    Inbox getOrCreateInbox(InboxConfig inboxConfig,
                           Consumer<Message> messageConsumer);

    /**
     * Get an existing {@link Inbox} instance or create a new instance. If an existing {@link Inbox} with a matching {@link InboxName} is already
     * created then that instance is returned (irrespective of whether the redeliveryPolicy, etc. have the same values)
     *
     * @param inboxConfig the inbox configuration
     * @param forwardTo   forward messages to this command bus using {@link CommandBus#send(Object)}
     * @return the {@link Inbox}
     */
    default Inbox getOrCreateInbox(InboxConfig inboxConfig,
                                   CommandBus forwardTo) {
        requireNonNull(forwardTo, "No forwardTo command bus provided");
        return getOrCreateInbox(inboxConfig,
                                message -> forwardTo.send(message.getPayload()));
    }

    /**
     * Get all the {@link Inbox} instances managed by this {@link Inboxes} instance
     *
     * @return all the {@link Inbox} instances managed by this {@link Inboxes} instance
     */
    Collection<Inbox> getInboxes();

    /**
     * Whether the {@link Inbox}es created here deliver one {@link OrderedMessage#getKey()}'s messages in order even when
     * consumed with {@link MessageConsumptionMode#GlobalCompetingConsumers} on several instances - so that
     * {@link MessageConsumptionMode#SingleGlobalConsumer} is not needed for {@link OrderedMessage}s.
     * <p>
     * {@code false} by default. The {@link Inboxes} created by {@link #durableQueueBasedInboxes(DurableQueues, FencedLockManager)}
     * answer what their {@link DurableQueues#keepsKeyOrderAcrossInstances()} answers.
     *
     * @return {@code true} if competing consumers on several instances keep a key's ordered messages in order
     */
    default boolean keepsKeyOrderAcrossInstances() {
        return false;
    }

    /**
     * The longest a message of these {@link Inbox}es can stay unserved after the instance handling it dies; see
     * {@link DurableQueues#maxUnservedAfterInstanceLoss()}. {@link Optional#empty()} by default; the {@link Inboxes} created
     * by {@link #durableQueueBasedInboxes(DurableQueues, FencedLockManager)} answer what their {@link DurableQueues} answer.
     *
     * @return the window, or {@link Optional#empty()} if unknown
     */
    default Optional<Duration> maxUnservedAfterInstanceLoss() {
        return Optional.empty();
    }

    /**
     * Who may be handling the {@link Inbox}'s messages right now, cluster-wide - see
     * {@link DurableQueues#getQueueConsumers(QueueName)}. {@link Optional#empty()} by default; the {@link Inboxes} created by
     * {@link #durableQueueBasedInboxes(DurableQueues, FencedLockManager)} answer what their {@link DurableQueues} answer for
     * the inbox's queue.
     *
     * @param inboxName the inbox
     * @return the inbox's consumers, or {@link Optional#empty()} if unknown
     */
    default Optional<QueueConsumers> getQueueConsumers(InboxName inboxName) {
        return Optional.empty();
    }

    /**
     * Create an {@link Inboxes} instance that uses a {@link DurableQueues} as its storage and message delivery mechanism.
     *
     * @param durableQueues     The {@link DurableQueues} implementation used by the {@link Inboxes} instance returned
     * @param fencedLockManager the {@link FencedLockManager} used for {@link Inbox}'s that use {@link MessageConsumptionMode#SingleGlobalConsumer}
     * @return the {@link Inboxes} instance
     */
    static Inboxes durableQueueBasedInboxes(DurableQueues durableQueues,
                                            FencedLockManager fencedLockManager) {
        return new DurableQueueBasedInboxes(durableQueues,
                                            fencedLockManager);
    }

    /**
     * {@link Inboxes} variant that uses {@link DurableQueues} as the underlying implementation.<br>
     * ONLY in cases where the underlying {@link DurableQueues} is associated with a {@link UnitOfWorkFactory} will
     * the {@link Inbox} message consumption be performed within {@link UnitOfWork}, otherwise
     * message consumption isn't performed with a {@link UnitOfWork}
     */
    class DurableQueueBasedInboxes implements Inboxes {
        private final DurableQueues                   durableQueues;
        private final FencedLockManager               fencedLockManager;
        private       ConcurrentMap<InboxName, Inbox> inboxes = new ConcurrentHashMap<>();

        public DurableQueueBasedInboxes(DurableQueues durableQueues, FencedLockManager fencedLockManager) {
            this.durableQueues = requireNonNull(durableQueues, "No durableQueues instance provided");
            this.fencedLockManager = requireNonNull(fencedLockManager, "No fencedLockManager instance provided");
        }

        @SuppressWarnings("unchecked")
        @Override
        public Inbox getOrCreateInbox(InboxConfig inboxConfig,
                                      Consumer<Message> messageConsumer) {
            requireNonNull(inboxConfig, "No inboxConfig provided");
            return inboxes.computeIfAbsent(inboxConfig.getInboxName(),
                                           inboxName_ -> new DurableQueueBasedInbox(inboxConfig,
                                                                                    messageConsumer));
        }

        @SuppressWarnings("unchecked")
        @Override
        public Inbox getOrCreateInbox(InboxConfig inboxConfig) {
            requireNonNull(inboxConfig, "No inboxConfig provided");
            return inboxes.computeIfAbsent(inboxConfig.getInboxName(),
                                           inboxName_ -> new DurableQueueBasedInbox(inboxConfig));
        }

        @Override
        public Collection<Inbox> getInboxes() {
            return inboxes.values();
        }

        @Override
        public boolean keepsKeyOrderAcrossInstances() {
            return durableQueues.keepsKeyOrderAcrossInstances();
        }

        @Override
        public Optional<Duration> maxUnservedAfterInstanceLoss() {
            return durableQueues.maxUnservedAfterInstanceLoss();
        }

        @Override
        public Optional<QueueConsumers> getQueueConsumers(InboxName inboxName) {
            requireNonNull(inboxName, "No inboxName provided");
            return durableQueues.getQueueConsumers(inboxName.asQueueName());
        }

        public class DurableQueueBasedInbox implements Inbox {
            private static final Logger log = LoggerFactory.getLogger(DurableQueueBasedInbox.class);
            private      Consumer<Message>    messageConsumer;
            public final QueueName            inboxQueueName;
            public final InboxConfig          config;
            private volatile DurableQueueConsumer durableQueueConsumer;
            /**
             * Taken by both {@link LockCallback} methods of the {@link MessageConsumptionMode#SingleGlobalConsumer} mode, so
             * a <code>lockReleased</code> that runs before a still-running <code>lockAcquired</code> (possible during a shutdown,
             * see {@link LockCallback}) is seen by it
             */
            private final    Object               lockCallbackMonitor = new Object();

            public DurableQueueBasedInbox(InboxConfig config,
                                          Consumer<Message> messageConsumer) {
                this(config);
                consume(messageConsumer);
            }

            public DurableQueueBasedInbox(InboxConfig config) {
                this.config = requireNonNull(config, "No inbox config provided");
                inboxQueueName = config.inboxName.asQueueName();
            }

            @Override
            public Inbox consume(Consumer<Message> messageConsumer) {
                if (this.messageConsumer != null) {
                    throw new IllegalStateException("Inbox already has a message consumer");
                }
                setMessageConsumer(messageConsumer);
                startConsuming();
                return this;
            }

            @Override
            public Inbox setMessageConsumer(Consumer<Message> messageConsumer) {
                this.messageConsumer = requireNonNull(messageConsumer, "No messageConsumer provided");
                verifyNonTransactionalMessageHandlersAreSupported();
                return this;
            }

            /**
             * Handlers declared with {@link UnitOfWorkMode#NONE} need a window where no {@link UnitOfWork} is active.
             * This {@link Inbox} can only offer one when the consumer owns the {@link UnitOfWork} boundary, i.e. it is a
             * {@link UnitOfWorkBoundaryOwningMessageConsumer}. Otherwise {@link #handleMessage(QueuedMessage)} wraps every
             * delivery in a {@link UnitOfWork} of its own and {@link UnitOfWorkMode#NONE} can never take effect, so the
             * consumer is rejected at wiring time rather than silently performing its blocking call inside a database
             * transaction.
             */
            private void verifyNonTransactionalMessageHandlersAreSupported() {
                // Resolved first, so that a consumer without UnitOfWorkMode.NONE handlers - the common case - causes no
                // interaction with the DurableQueues here at all
                if (!MessageHandlerMethods.hasNonTransactionalMessageHandlers(messageConsumer)) {
                    return;
                }
                if (!ownsItsOwnUnitOfWorkBoundary()) {
                    // Without a UnitOfWorkFactory the Inbox doesn't open a UnitOfWork around the delivery either, so
                    // the handler does get the UnitOfWork-free window it asked for - see #handleMessage
                    if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                        throw new IllegalStateException(msg("Inbox '{}' has a message consumer with one or more @MessageHandler methods declared with UnitOfWorkMode.NONE, " +
                                                            "but the consumer doesn't own the UnitOfWork boundary, so the Inbox wraps every message delivery in a UnitOfWork of its own and the mode cannot take effect. " +
                                                            "Let the consumer implement {} and open its own UnitOfWork(s) per message - an EventProcessor does this for you",
                                                            config.inboxName,
                                                            UnitOfWorkBoundaryOwningMessageConsumer.class.getSimpleName()));
                    }
                }
            }

            @Override
            public Inbox startConsuming() {
                if (this.messageConsumer == null) {
                    throw new IllegalStateException("No message consumer specified. Please call #setMessageConsumer");
                }
                log.info("Starting Consuming from Inbox '{}'", config.inboxName);
                switch (config.messageConsumptionMode) {
                    case SingleGlobalConsumer:
                        var lockName = config.inboxName.asLockName();
                        log.info("Creating FencedLock '{}' for Consumer for Inbox '{}'", lockName, config.inboxName);
                        fencedLockManager.acquireLockAsync(lockName,
                                                           LockCallback.builder()
                                                                       .onLockAcquired(lock -> {
                                                                           synchronized (lockCallbackMonitor) {
                                                                               // During a shutdown lockReleased can run before this callback (see
                                                                               // LockCallback): a consumer started now would run without the lock
                                                                               if (!lock.isLocked()) {
                                                                                   log.info("FencedLock '{}' for Inbox '{}' was released before lockAcquired ran - not starting the Exclusive DurableQueueConsumer", lockName, config.inboxName);
                                                                                   return;
                                                                               }
                                                                               log.info("FencedLock '{}' for Inbox '{}' was ACQUIRED - will start Exclusive DurableQueueConsumer", lockName, config.inboxName);
                                                                               durableQueueConsumer = consumeFromDurableQueue(lock);
                                                                               log.info("Exclusive DurableQueueConsumer for Inbox '{}': {}", config.inboxName, durableQueueConsumer);
                                                                           }
                                                                       })
                                                                       .onLockReleased(lock -> {
                                                                           synchronized (lockCallbackMonitor) {
                                                                               if (durableQueueConsumer != null) {
                                                                                   log.info("FencedLock '{}' for Inbox '{}' was RELEASED - will stop Exclusive DurableQueueConsumer: {}", lockName, config.inboxName, durableQueueConsumer);
                                                                                   durableQueueConsumer.cancel();
                                                                                   log.info("Stopped Exclusive DurableQueueConsumer for Inbox '{}': {}", config.inboxName, durableQueueConsumer);
                                                                                   // Cleared, so isConsumingMessages() reports false and a later lockReleased that overlaps a lockAcquired (shutdown) WARNs instead of cancelling this stale consumer again
                                                                                   durableQueueConsumer = null;
                                                                               } else {
                                                                                   log.warn("FencedLock '{}' for Inbox '{}' was RELEASED - didn't find an Exclusive DurableQueueConsumer!", lockName, config.inboxName);
                                                                               }
                                                                           }
                                                                       })
                                                                       .build());
                        break;
                    case GlobalCompetingConsumers:
                        log.info("Starting Non-Exclusive DurableQueueConsumer for Inbox '{}'", config.inboxName);
                        durableQueueConsumer = consumeFromDurableQueue(null);
                        log.info("Non-Exclusive DurableQueueConsumer for Inbox '{}': {}", config.inboxName, durableQueueConsumer);
                        break;
                    default:
                        throw new IllegalStateException("Unexpected messageConsumptionMode: " + config.messageConsumptionMode);
                }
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
            public Inbox stopConsuming() {
                if (messageConsumer != null) {
                    log.info("Stop Consuming from Inbox '{}'", config.inboxName);
                    switch (config.messageConsumptionMode) {
                        case SingleGlobalConsumer:
                            var lockName = config.inboxName.asLockName();
                            log.info("CancelAsyncLockAcquiring FencedLock '{}' for Inbox '{}'", lockName, config.inboxName);
                            fencedLockManager.cancelAsyncLockAcquiring(lockName);
                            break;
                        case GlobalCompetingConsumers:
                            if (durableQueueConsumer != null) {
                                log.info("Stopping Non-Exclusive DurableQueueConsumer for Inbox '{}': {}", config.inboxName, durableQueueConsumer);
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
            public InboxName name() {
                return config.inboxName;
            }

            @Override
            public void deleteAllMessages() {
                durableQueues.purgeQueue(inboxQueueName);
            }

            @Override
            public Inbox addMessageReceived(Message message) {
                // An Inbox is usually used to bridge receiving messages from a Messaging system
                // In these cases we rarely have other business logic that's already started a Transaction/UnitOfWork.
                // So to simplify using the Inbox we allow adding a message to start a UnitOfWork if none exists

                if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                    // Allow addMessageReceived to automatically start a new or join in an existing UnitOfWork
                    durableQueues.getUnitOfWorkFactory().get().usingUnitOfWork(() -> {
                        durableQueues.queueMessage(inboxQueueName,
                                                   message);
                    });
                } else {
                    durableQueues.queueMessage(inboxQueueName,
                                               message);
                }
                return this;
            }

            @Override
            public Inbox addMessageReceived(Message message, Duration deliveryDelay) {
                // An Inbox is usually used to bridge receiving messages from a Messaging system
                // In these cases we rarely have other business logic that's already started a Transaction/UnitOfWork.
                // So to simplify using the Inbox we allow adding a message to start a UnitOfWork if none exists

                if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                    // Allow addMessageReceived to automatically start a new or join in an existing UnitOfWork
                    durableQueues.getUnitOfWorkFactory().get().usingUnitOfWork(() -> {
                        durableQueues.queueMessage(inboxQueueName,
                                                   message,
                                                   deliveryDelay);
                    });
                } else {
                    durableQueues.queueMessage(inboxQueueName,
                                               message,
                                               deliveryDelay);
                }
                return this;
            }

            @Override
            public Inbox addMessagesReceived(List<Message> messages) {
                if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                    // Allow addMessagesReceived to automatically start a new or join in an existing UnitOfWork
                    durableQueues.getUnitOfWorkFactory().get().usingUnitOfWork(() -> {
                        durableQueues.queueMessages(inboxQueueName, messages);
                    });
                } else {
                    durableQueues.queueMessages(inboxQueueName, messages);
                }
                return this;
            }

            @Override
            public Inbox addMessagesReceived(List<Message> messages, Duration deliveryDelay) {
                if (durableQueues.getUnitOfWorkFactory().isPresent()) {
                    // Allow addMessagesReceived to automatically start a new or join in an existing UnitOfWork
                    durableQueues.getUnitOfWorkFactory().get().usingUnitOfWork(() -> {
                        durableQueues.queueMessages(inboxQueueName,
                                                    messages,
                                                    deliveryDelay);
                    });
                } else {
                    durableQueues.queueMessages(inboxQueueName,
                                                messages,
                                                deliveryDelay);
                }
                return this;
            }

            private DurableQueueConsumer consumeFromDurableQueue(FencedLock lock) {
                return durableQueues.consumeFromQueue(inboxQueueName,
                                                      config.redeliveryPolicy,
                                                      config.numberOfParallelMessageConsumers,
                                                      createQueuedMessageHandler(lock));
            }

            /**
             * Create the {@link QueuedMessageHandler} that forwards queued messages to the {@link #messageConsumer}.<br>
             * When the consumer owns the {@link UnitOfWork} boundary the handler is marked as a
             * {@link UnitOfWorkBoundaryOwningQueuedMessageHandler}, so that the {@link DurableQueues} implementation
             * doesn't wrap the handler invocation in a {@link UnitOfWork} of its own - which is what leaves a
             * {@link UnitOfWork}-free window for handlers performing blocking I/O.
             *
             * @param lock the {@link FencedLock} held when {@link MessageConsumptionMode#SingleGlobalConsumer} is used, otherwise null
             * @return the {@link QueuedMessageHandler} to consume the {@link Inbox}'s durable queue with
             */
            private QueuedMessageHandler createQueuedMessageHandler(FencedLock lock) {
                if (ownsItsOwnUnitOfWorkBoundary()) {
                    return (UnitOfWorkBoundaryOwningQueuedMessageHandler) queuedMessage -> forwardToMessageConsumer(queuedMessage, lock);
                }
                return queuedMessage -> forwardToMessageConsumer(queuedMessage, lock);
            }

            private void forwardToMessageConsumer(QueuedMessage queuedMessage, FencedLock lock) {
                if (config.messageConsumptionMode == SingleGlobalConsumer) {
                    queuedMessage.getMetaData().put(MessageMetaData.FENCED_LOCK_TOKEN,
                                                    lock.getCurrentToken().toString());
                }
                handleMessage(queuedMessage);
            }

            @SuppressWarnings("unchecked")
            private void handleMessage(QueuedMessage queuedMessage) {
                if (durableQueues.getUnitOfWorkFactory().isPresent() && !ownsItsOwnUnitOfWorkBoundary()) {
                    durableQueues.getUnitOfWorkFactory().get()
                                 .usingUnitOfWork(() -> messageConsumer.accept(queuedMessage.getMessage()));
                } else {
                    // Either there's no UnitOfWorkFactory at all, or the consumer has taken over the
                    // UnitOfWork boundary and opens/commits its own UnitOfWork(s) per message
                    messageConsumer.accept(queuedMessage.getMessage());
                }
            }

            /**
             * Has the {@link #messageConsumer} taken over responsibility for the {@link UnitOfWork} boundary?
             *
             * @return true if the consumer is a {@link UnitOfWorkBoundaryOwningMessageConsumer}
             * @see UnitOfWorkBoundaryOwningMessageConsumer
             */
            private boolean ownsItsOwnUnitOfWorkBoundary() {
                return messageConsumer instanceof UnitOfWorkBoundaryOwningMessageConsumer;
            }

            @Override
            public long getNumberOfUndeliveredMessages() {
                return durableQueues.getTotalMessagesQueuedFor(inboxQueueName);
            }

            @Override
            public boolean hasOrderedMessageQueuedForKey(String key) {
                requireNonNull(key, "No key provided");
                return durableQueues.hasOrderedMessageQueuedForKey(inboxQueueName, key);
            }

            @Override
            public long getNumberOfDeadLetterMessages() {
                return durableQueues.getTotalDeadLetterMessagesQueuedFor(inboxQueueName);
            }

            @Override
            public String toString() {
                return "DurableQueueBasedInbox{" +
                        "config=" + config + ", " +
                        "inboxQueueName=" + inboxQueueName +
                        '}';
            }
        }
    }
}
