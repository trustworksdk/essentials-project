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

package dk.trustworks.essentials.components.foundation.messaging.queue;

import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.components.foundation.transaction.*;

import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The {@link DurableQueues} concept supports <b>intra-service</b> point-to-point messaging using durable Queues that guarantee At-Least-Once delivery of messages.<br>
 * The only requirement is that message producers and message consumers can access the same underlying durable Queue storage.
 * <p>
 * In a service oriented architecture it's common for all deployed instances of a given service (e.g. a Sales service) to share the same underlying
 * database(s). As long as the different deployed (Sales) services instances can share the same underlying database, then you use the {@link DurableQueues} concept for point to point messaging across all deployed (Sales service)
 * instances in the cluster. <br>
 * If you need cross-service point to point messaging support, e.g. across instances of different services (such as across Sales, Billing and Shipping services), then you need to use a dedicated distributed Queueing service such as RabbitMQ.
 * <p>
 * This library focuses on providing a Durable Queue supporting message redelivery and Dead Letter Message functionality
 * and comes in two flavours <code>PostgresqlDurableQueues</code> and <code>MongoDurableQueues</code> which both implement the {@link DurableQueues} interface.
 * <p>
 * Durable Queue concept that supports queuing a message on to a named Queue. Each message is associated with a unique {@link QueueEntryId}<br>
 * Each Queue is uniquely identified by its {@link QueueName}<br>
 * Queued messages can, per Queue, asynchronously be consumed by a {@link QueuedMessageHandler}, by registering it as a {@link DurableQueueConsumer} using
 * {@link #consumeFromQueue(QueueName, RedeliveryPolicy, int, QueuedMessageHandler)}<br>
 * The Durable Queue concept supports competing consumers guaranteeing that a message is only consumed by one message handler at a time<br>
 * <br>
 * The {@link DurableQueueConsumer} supports retrying failed messages, according to the specified {@link RedeliveryPolicy}, and ultimately marking a repeatedly failing message
 * as a Poison-Message/Dead-Letter-Message.
 * <br>
 * The {@link RedeliveryPolicy} supports fixed, linear and exponential backoff strategies.
 * The {@link DurableQueues} supports delayed message delivery as well as Poison-Message/Dead-Letter-Messages, which are messages that have repeatedly failed processing.<br>
 * Poison Messages/Dead-Letter-Messages won't be delivered to a {@link DurableQueueConsumer}, unless they're explicitly resurrected call {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
 * <p>
 * <b>Ordered Messages</b><br>
 * {@link OrderedMessage}'s are designed for scenarios where messages must be processed in a specific sequence based on their {@link OrderedMessage#getKey()} (typically an Aggregate ID)
 * and {@link OrderedMessage#getOrder()} (typically a per aggregate instance event sequence number). Common use cases include Event Sourcing, CQRS projections, and any scenario where maintaining
 * chronological order per entity is critical.
 * <p>
 * <b>Single-Node Deployment:</b><br>
 * When running {@link DurableQueues} on a single node (even with multiple parallel processing threads configured via {@code parallelConsumers}),
 * {@link OrderedMessage}'s ARE guaranteed to be processed in {@link OrderedMessage#getOrder()} per {@link OrderedMessage#getKey()}.
 * Both message fetching approaches support this:
 * <ul>
 *   <li><b>Centralized Message Fetcher</b> (PostgreSQL with {@code useCentralizedMessageFetcher=true}):<br>
 *       Uses a single polling thread to fetch messages from the database and tracks which {@link OrderedMessage#getKey()}'s
 *       are currently being processed via {@code inProcessOrderedKeys}. Before dispatching a message to a worker thread,
 *       it verifies no other message with the same key is being processed.</li>
 *   <li><b>Traditional Message Fetcher</b> (MongoDB, or PostgreSQL with {@code useCentralizedMessageFetcher=false}):<br>
 *       Each consumer thread in {@link DefaultDurableQueueConsumer} tracks in-process keys via {@code orderedMessageDeliveryThreads}.
 *       When fetching the next message, the query excludes keys that are currently being processed by other threads.</li>
 * </ul>
 * In both approaches, messages with different keys can be processed in parallel across all available worker threads,
 * while messages with the same key are processed sequentially.
 * <p>
 * <b>Multi-Node Deployment - Competing Consumers:</b><br>
 * When running {@link DurableQueues} across multiple nodes in a cluster (all sharing the same database), the situation changes fundamentally:
 * <ul>
 *   <li>Each node's {@link DurableQueues} instance acts as a <b>competing consumer</b>, independently polling the database</li>
 *   <li>The in-process key tracking (whether via {@code inProcessOrderedKeys} or {@code orderedMessageDeliveryThreads})
 *       only works within a single node, NOT across the cluster</li>
 *   <li>Database-level locking ({@code SELECT ... FOR UPDATE SKIP LOCKED}) prevents the <b>same message</b> from being consumed twice,
 *       but does NOT prevent <b>different messages with the same key</b> from being consumed by different nodes simultaneously</li>
 *   <li><b>Example of out-of-order processing:</b> Node 1 might fetch and process {@code Order-123:event-5} while Node 2 simultaneously
 *       fetches and processes {@code Order-123:event-3}, violating the ordering guarantee</li>
 *   <li><b>Result:</b> {@link OrderedMessage}'s related to the same {@link OrderedMessage#getKey()} can be processed out of sync
 *       across different nodes, as coordination only occurs within each individual {@link DurableQueues} instance</li>
 * </ul>
 * <p>
 * <b>Solution for Multi-Node Ordered Message Processing:</b><br>
 * To guarantee {@link OrderedMessage} ordering across a cluster, you MUST use either {@link Inbox} or {@link Outbox}
 * configured with {@link MessageConsumptionMode#SingleGlobalConsumer}:
 * <ul>
 *   <li>Uses a {@link FencedLock} to ensure only ONE node in the cluster actively consumes messages at a time</li>
 *   <li>The active node can still utilize multiple parallel worker threads (configured via {@code numberOfParallelMessageConsumers})</li>
 *   <li>Other nodes remain in standby mode, ready for automatic failover if the active node fails</li>
 *   <li>Since only one node consumes, all ordering coordination happens in a single place (via either message fetcher approach)</li>
 *   <li><b>Result:</b> {@link OrderedMessage}'s are guaranteed to be processed in {@link OrderedMessage#getOrder()} per
 *       {@link OrderedMessage#getKey()} across the entire cluster, while still allowing parallel processing of different keys</li>
 * </ul>
 * <p>
 * <b>Important Limitations:</b><br>
 * {@link FencedLock} provides strong consistency guarantees but is not 100% perfect due to distributed systems challenges:
 * <ul>
 *   <li>Network partitions can cause temporary split-brain scenarios</li>
 *   <li>Node crashes during processing may cause brief inconsistencies</li>
 *   <li>Always design message handlers to be idempotent to handle potential duplicates or redeliveries</li>
 * </ul>
 * See {@link FencedLockManager} for detailed information on lock guarantees and limitations.
 * <p>
 * <b>Summary:</b>
 * <table border="1">
 *   <tr>
 *     <th>Deployment</th>
 *     <th>Configuration</th>
 *     <th>Ordered Message Guarantee</th>
 *     <th>Notes</th>
 *   </tr>
 *   <tr>
 *     <td>Single Node</td>
 *     <td>Any</td>
 *     <td>✅ Yes (per key)</td>
 *     <td>Coordinated within node by message fetcher</td>
 *   </tr>
 *   <tr>
 *     <td>Multi-Node</td>
 *     <td>{@link DurableQueues} directly</td>
 *     <td>❌ No</td>
 *     <td>Competing consumers, no cross-node coordination</td>
 *   </tr>
 *   <tr>
 *     <td>Multi-Node</td>
 *     <td>{@link Inbox}/{@link Outbox} with {@link MessageConsumptionMode#SingleGlobalConsumer}</td>
 *     <td>✅ Yes (per key, cluster-wide)</td>
 *     <td>Uses {@link FencedLock} for single active consumer with failover</td>
 *   </tr>
 * </table>
 *
 * @see Inbox
 * @see Outbox
 * @see OrderedMessage
 * @see CentralizedMessageFetcher
 * @see DefaultDurableQueueConsumer
 * @see MessageConsumptionMode
 */
public interface DurableQueues extends Lifecycle {
    /**
     * The order {@link #getQueuedMessages(GetQueuedMessages)} and {@link #getDeadLetterMessages(GetDeadLetterMessages)}
     * return messages in.
     * <p>
     * {@code PostgresqlDurableQueues} and {@code MongoDurableQueues} order both by {@link QueuedMessage#getAddedTimestamp()},
     * and messages with the same timestamp by {@link QueuedMessage#getId()}.<br>
     * {@code ShardOwnedDurableQueues} orders queued messages by its message id (lane, shard, sequence), which is not the
     * order they were added in. It returns dead letters in the order they were dead-lettered, whichever order is asked for.
     */
    enum QueueingSortOrder {
        /**
         * Ascending order: the message added first comes first, where the implementation orders by added timestamp
         */
        ASC,
        /**
         * Descending order: the message added last comes first, where the implementation orders by added timestamp
         */
        DESC
    }

    /**
     * Get all the {@link QueueName}'s with messages queued, dead-letter-messages/poison-messages queued or
     * which has an active queue consumer
     *
     * @return all the {@link QueueName}'s with messages queued, dead-letter-messages/poison-messages queued or
     * which has an active queue consumer
     */
    Set<QueueName> getQueueNames();

    /**
     * Get all the {@link QueueName}'s which has an active queue consumer
     *
     * @return all the {@link QueueName}'s which has an active queue consumer
     */
    Set<QueueName> getActiveQueueNames();

    /**
     * Add a {@link DurableQueuesInterceptor} to this {@link DurableQueues} instance<br>
     * The {@link DurableQueuesInterceptor} allows you to intercept all high level operations
     *
     * @param interceptor the interceptor to add
     * @return this {@link DurableQueues} instance
     */
    DurableQueues addInterceptor(DurableQueuesInterceptor interceptor);

    /**
     * Add {@link DurableQueuesInterceptor}'s to this {@link DurableQueues} instance<br>
     * The {@link DurableQueuesInterceptor} allows you to intercept all high level operations
     *
     * @param interceptors the interceptors to add
     * @return this {@link DurableQueues} instance
     */
    default DurableQueues addInterceptors(List<DurableQueuesInterceptor> interceptors) {
        requireNonNull(interceptors, "No interceptors list provided");
        interceptors.forEach(this::addInterceptor);
        return this;
    }

    /**
     * Remove a {@link DurableQueuesInterceptor} from this {@link DurableQueues} instance<br>
     *
     * @param interceptor the interceptor to remove
     * @return this {@link DurableQueues} instance
     */
    DurableQueues removeInterceptor(DurableQueuesInterceptor interceptor);

    /**
     * Get the name of the Queue where the message with <code>queueEntryId</code> is queued
     * (either as a normal queued messages or a dead-letter/poison-message)
     *
     * @param queueEntryId the queue entry id of the message we want to know the {@link QueueName} for
     * @return The {@link QueueName} wrapped in an {@link Optional}
     * if {@link DurableQueues} contains a normal queued messages or a dead-letter/poison-message;
     * otherwise an {@link Optional#empty()}
     */
    Optional<QueueName> getQueueNameFor(QueueEntryId queueEntryId);

    /**
     * Get a queued message that's marked as a {@link QueuedMessage#isDeadLetterMessage}
     *
     * @param queueEntryId the messages unique queue entry id
     * @return the message wrapped in an {@link Optional} if the message exists and {@link QueuedMessage#isDeadLetterMessage}, otherwise {@link Optional#empty()}
     */
    default Optional<QueuedMessage> getDeadLetterMessage(QueueEntryId queueEntryId) {
        return getDeadLetterMessage(new GetDeadLetterMessage(queueEntryId));
    }

    /**
     * Get a queued message that's marked as a {@link QueuedMessage#isDeadLetterMessage}
     *
     * @param operation the {@link GetDeadLetterMessage} operation
     * @return the message wrapped in an {@link Optional} if the message exists and {@link QueuedMessage#isDeadLetterMessage}, otherwise {@link Optional#empty()}
     */
    Optional<QueuedMessage> getDeadLetterMessage(GetDeadLetterMessage operation);

    /**
     * Get a queued message that is NOT marked as a {@link QueuedMessage#isDeadLetterMessage}
     *
     * @param queueEntryId the messages unique queue entry id
     * @return the message wrapped in an {@link Optional} if the message exists and NOT a {@link QueuedMessage#isDeadLetterMessage}, otherwise {@link Optional#empty()}
     */
    default Optional<QueuedMessage> getQueuedMessage(QueueEntryId queueEntryId) {
        return getQueuedMessage(new GetQueuedMessage(queueEntryId));
    }

    /**
     * Get a queued message that is NOT marked as a {@link QueuedMessage#isDeadLetterMessage}
     *
     * @param operation the {@link GetQueuedMessage} operation
     * @return the message wrapped in an {@link Optional} if the message exists and NOT a {@link QueuedMessage#isDeadLetterMessage}, otherwise {@link Optional#empty()}
     */
    Optional<QueuedMessage> getQueuedMessage(GetQueuedMessage operation);

    /**
     * The {@link UnitOfWorkFactory} this instance performs its operations with, when it has one.
     *
     * @return the {@link UnitOfWorkFactory} wrapped in an {@link Optional}, or {@link Optional#empty()} when this
     * implementation has none
     */
    Optional<UnitOfWorkFactory<? extends UnitOfWork>> getUnitOfWorkFactory();

    /**
     * The {@link DurableQueueMessageObserver} notified of how each delivery ended — handled, retried,
     * dead-lettered or redelivery-requested.
     * <p>
     * A {@code default} method returning {@link DurableQueueMessageObserver#none()}, so no implementation has to
     * grow a constructor parameter and one that does not care inherits the no-op.
     *
     * @return the observer; never {@code null}
     */
    default DurableQueueMessageObserver getMessageObserver() {
        return DurableQueueMessageObserver.none();
    }

    /**
     * Whether this implementation delivers one {@link OrderedMessage#getKey()}'s messages in
     * {@link OrderedMessage#getOrder()} even when several instances (processes) consume the same queue as competing
     * consumers.
     * <p>
     * Most implementations coordinate ordered delivery within one {@link DurableQueues} instance only, so in a cluster an
     * ordered queue needs a single consumer ({@link MessageConsumptionMode#SingleGlobalConsumer} for an {@link Inbox}).
     * An implementation that gives each key a single owner across instances - and fences a former owner out - can
     * answer {@code true}, letting every instance consume the queue without reordering a key. Callers use it to decide
     * whether competing consumers are safe for ordered messages ({@code EventProcessor}'s opt-in to competing inbox
     * consumers).
     * <p>
     * Answer {@code true} only for a guarantee, never for a likelihood: a caller acting on it gives up the single consumer.
     *
     * @return {@code true} if a key's ordered messages stay in order across competing consumers on several instances;
     * {@code false} by default
     */
    default boolean keepsKeyOrderAcrossInstances() {
        return false;
    }

    /**
     * The longest a message being handled by an instance that dies stays unserved before another instance can deliver
     * it again: the time until delivery can actually resume after the instance is lost. That is the time until the
     * implementation gives up on the dead consumer (a message-handling timeout, a lease) <b>plus</b> the implementation's
     * own detection interval - how long it can take before a surviving instance acts on that (a heartbeat tick, a
     * stuck-message reset that runs on a cadence). Callers size retries that must outlast a failover by it - a handler
     * that waits for another processor's work, for example, must keep retrying until that work has failed over.
     * <p>
     * An implementation may leave out a latency that does not depend on the window it reports - a consumer's poll
     * interval, the query that claims the message - and says in its own documentation what it leaves out and why.
     * <p>
     * This is not how long a handler may run before its message can be delivered a second time beside it: that is
     * {@link #messageHandlingTimeout()}.
     *
     * @return the window, or {@link Optional#empty()} (the default) for an implementation that does not say
     */
    default Optional<Duration> maxUnservedAfterInstanceLoss() {
        return Optional.empty();
    }

    /**
     * The default for {@link #consumerStopTimeout()}
     */
    Duration DEFAULT_CONSUMER_STOP_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long a {@link DurableQueueConsumer} that is stopping waits for the message handlers it is running to finish
     * before it interrupts them. A stopping consumer takes no new message; a handler that finishes in time commits and
     * its message is acknowledged, one still running after the timeout is interrupted, its unit of work rolls back and its
     * message is redelivered. {@link Duration#ZERO} interrupts at once (the behaviour before 0.62).
     *
     * @return the stop timeout - {@link #DEFAULT_CONSUMER_STOP_TIMEOUT} unless the implementation is configured otherwise
     */
    default Duration consumerStopTimeout() {
        return DEFAULT_CONSUMER_STOP_TIMEOUT;
    }

    /**
     * How long a delivery may run before the implementation may take its message back as stuck and deliver it again,
     * while the first handler may still be running: the message-handling timeout of an implementation that resets
     * stuck deliveries by age - or, for one that keeps a running handler's claim alive (the opt-in claim heartbeat of
     * {@code PostgresqlDurableQueues} and {@code MongoDurableQueues}, when enabled), how long it does so. The consumers WARN about a handler that ran longer
     * ({@code HandlerTimeoutOverrun}).
     * <p>
     * No ordering between this value and {@link #maxUnservedAfterInstanceLoss()} is implied. For an implementation that
     * only resets stuck deliveries by age on a cadence, this is typically the shorter of the two: a delivery can be taken
     * back as soon as it is this old, but may stay unserved for longer. An implementation that keeps a running handler's
     * claim alive may report a value <em>longer</em> than {@link #maxUnservedAfterInstanceLoss()} (for
     * {@code PostgresqlDurableQueues} and {@code MongoDurableQueues} with the claim heartbeat enabled, its max claim
     * refresh duration, for example ten times the message-handling timeout): a live handler
     * keeps refreshing its claim, while the loss of its instance stops the refresh, so the message is recovered after
     * the plain message-handling timeout.
     *
     * @return the timeout, or {@link Optional#empty()} (the default) for an implementation that does not take a delivery
     * back on a timeout, or does not say
     */
    default Optional<Duration> messageHandlingTimeout() {
        return Optional.empty();
    }

    /**
     * Who may be handling the queue's messages right now, cluster-wide, by the implementation's own record of its
     * consumers - see {@link QueueConsumers}. A caller that must know nothing handles the queue anywhere - a partitioned
     * processor's reset, which truncates a view a handler still running elsewhere would write an old row into - asks this.
     * Answer only from a cluster-wide record, never from this instance's consumers alone.
     *
     * @param queueName the queue
     * @return the queue's consumers; {@link Optional#empty()} (the default) for an implementation that cannot tell
     */
    default Optional<QueueConsumers> getQueueConsumers(QueueName queueName) {
        return Optional.empty();
    }

    /**
     * Start an asynchronous message consumer.<br>
     * Note: There can only be one {@link DurableQueueConsumer} per {@link QueueName} per {@link DurableQueues} instance<br>
     * Log levels of interest:
     * <pre>{@code
     * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer
     * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures
     * }</pre>
     *
     * @param consumerName        the name of the consumer (for logging purposes)
     * @param queueName           the name of the queue that the consumer will be listening for queued messages ready to be delivered to the {@link QueuedMessageHandler} provided
     * @param redeliveryPolicy    the redelivery policy in case the handling of a message fails
     * @param parallelConsumers   the number of parallel consumers (if number > 1 then you will effectively have competing consumers on the current node)
     * @param queueMessageHandler the message handler that will receive {@link QueuedMessage}'s. See {@link PatternMatchingQueuedMessageHandler}
     * @return the queue consumer
     */
    default DurableQueueConsumer consumeFromQueue(String consumerName,
                                                  QueueName queueName,
                                                  RedeliveryPolicy redeliveryPolicy,
                                                  int parallelConsumers,
                                                  QueuedMessageHandler queueMessageHandler) {
        return consumeFromQueue(ConsumeFromQueue.builder()
                                                .setConsumerName(consumerName)
                                                .setQueueName(queueName)
                                                .setRedeliveryPolicy(redeliveryPolicy)
                                                .setParallelConsumers(parallelConsumers)
                                                .setQueueMessageHandler(queueMessageHandler)
                                                .build());
    }

    /**
     * Start an asynchronous message consumer.<br>
     * Note: There can only be one {@link DurableQueueConsumer} per {@link QueueName} per {@link DurableQueues} instance<br>
     * Log levels of interest:
     * <pre>{@code
     * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer
     * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures
     * }</pre>
     *
     * @param queueName           the name of the queue that the consumer will be listening for queued messages ready to be delivered to the {@link QueuedMessageHandler} provided
     * @param redeliveryPolicy    the redelivery policy in case the handling of a message fails
     * @param parallelConsumers   the number of parallel consumers (if number > 1 then you will effectively have competing consumers on the current node)
     * @param queueMessageHandler the message handler that will receive {@link QueuedMessage}'s. See {@link PatternMatchingQueuedMessageHandler}
     * @return the queue consumer
     */
    default DurableQueueConsumer consumeFromQueue(QueueName queueName,
                                                  RedeliveryPolicy redeliveryPolicy,
                                                  int parallelConsumers,
                                                  QueuedMessageHandler queueMessageHandler) {
        return consumeFromQueue(ConsumeFromQueue.builder()
                                                .setQueueName(queueName)
                                                .setRedeliveryPolicy(redeliveryPolicy)
                                                .setParallelConsumers(parallelConsumers)
                                                .setQueueMessageHandler(queueMessageHandler)
                                                .build());
    }

    /**
     * Start an asynchronous message consumer.<br>
     * Note: There can only be one {@link DurableQueueConsumer} per {@link QueueName} per {@link DurableQueues} instance<br>
     * Log levels of interest:
     * <pre>{@code
     * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer
     * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures
     * }</pre>
     *
     * @param operation The {@link ConsumeFromQueue} operation
     * @return the queue consumer
     */
    DurableQueueConsumer consumeFromQueue(ConsumeFromQueue operation);

    /**
     * Queue a message for asynchronous delivery without delay to a {@link DurableQueueConsumer}<br>
     *
     * @param queueName the name of the Queue the message is added to
     * @param message   the message
     * @return the unique entry id for the message queued
     */
    default QueueEntryId queueMessage(QueueName queueName, Message message) {
        return queueMessage(queueName,
                            message,
                            Optional.empty(),
                            Optional.empty());
    }

    /**
     * Queue a message for asynchronous delivery without delay to a {@link DurableQueueConsumer}<br>
     *
     * @param operation the {@link QueueMessage} operation
     * @return the unique entry id for the message queued
     */
    QueueEntryId queueMessage(QueueMessage operation);

    /**
     * Queue a message for asynchronous delivery optional delay to a {@link DurableQueueConsumer}<br>
     *
     * @param queueName     the name of the Queue the message is added to
     * @param message       the message  ({@link Message}/{@link OrderedMessage})
     * @param deliveryDelay Optional delay for the first delivery of the message to the {@link DurableQueueConsumer}
     * @return the unique entry id for the message queued
     * @see OrderedMessage
     */
    default QueueEntryId queueMessage(QueueName queueName, Message message, Optional<Duration> deliveryDelay) {
        return queueMessage(queueName,
                            message,
                            Optional.empty(),
                            deliveryDelay);
    }

    /**
     * Queue a message for asynchronous delivery optional delay to a {@link DurableQueueConsumer}<br>
     *
     * @param queueName     the name of the Queue the message is added to
     * @param message       the message  ({@link Message}/{@link OrderedMessage})
     * @param deliveryDelay Optional delay for the first delivery of the message to the {@link DurableQueueConsumer}
     * @return the unique entry id for the message queued
     * @see OrderedMessage
     */
    default QueueEntryId queueMessage(QueueName queueName, Message message, Duration deliveryDelay) {
        return queueMessage(queueName,
                            message,
                            Optional.empty(),
                            Optional.ofNullable(deliveryDelay));
    }

    /**
     * Queue a message for asynchronous delivery optional delay to a {@link DurableQueueConsumer}<br>
     *
     * @param queueName        the name of the Queue the message is added to
     * @param message          the message  ({@link Message}/{@link OrderedMessage})
     * @param causeOfEnqueuing the optional reason for the message being queued
     * @param deliveryDelay    Optional delay for the first delivery of the message to the {@link DurableQueueConsumer}
     * @return the unique entry id for the message queued
     * @see OrderedMessage
     */
    default QueueEntryId queueMessage(QueueName queueName, Message message, Optional<Exception> causeOfEnqueuing, Optional<Duration> deliveryDelay) {
        return queueMessage(QueueMessage.builder()
                                        .setQueueName(queueName)
                                        .setMessage(message)
                                        .setCauseOfEnqueuing(causeOfEnqueuing)
                                        .setDeliveryDelay(deliveryDelay)
                                        .build());
    }

    /**
     * Queue a message for asynchronous delivery optional delay to a {@link DurableQueueConsumer}<br>
     *
     * @param queueName        the name of the Queue the message is added to
     * @param message          the message payload  ({@link Message}/{@link OrderedMessage})
     * @param causeOfEnqueuing the optional reason for the message being queued
     * @param deliveryDelay    Optional delay for the first delivery of the message to the {@link DurableQueueConsumer}
     * @return the unique entry id for the message queued
     * @see OrderedMessage
     */
    default QueueEntryId queueMessage(QueueName queueName, Message message, Exception causeOfEnqueuing, Duration deliveryDelay) {
        return queueMessage(queueName,
                            message,
                            Optional.ofNullable(causeOfEnqueuing),
                            Optional.ofNullable(deliveryDelay));
    }

    /**
     * Queue the message directly as a Dead Letter Message. Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer}<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}
     *
     * @param queueName    the name of the Queue the message is added to
     * @param message      the message  ({@link Message}/{@link OrderedMessage})
     * @param causeOfError the reason for the message being queued directly as a Dead Letter Message
     * @return the unique entry id for the message queued
     * @see OrderedMessage
     */
    default QueueEntryId queueMessageAsDeadLetterMessage(QueueName queueName, Message message, Exception causeOfError) {
        return queueMessageAsDeadLetterMessage(new QueueMessageAsDeadLetterMessage(queueName,
                                                                                   message,
                                                                                   causeOfError));
    }

    /**
     * Queue the message directly as a Dead Letter Message. Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer}<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}
     *
     * @param operation the {@link QueueMessageAsDeadLetterMessage} operation
     * @return the unique entry id for the message queued
     */
    QueueEntryId queueMessageAsDeadLetterMessage(QueueMessageAsDeadLetterMessage operation);

    /**
     * Queue multiple messages to the same queue. All the messages will receive the same {@link QueuedMessage#getNextDeliveryTimestamp()}<br>
     *
     * @param queueName     the name of the Queue the messages will be added to
     * @param messages      the message to enqueue  ({@link Message}/{@link OrderedMessage})
     * @param deliveryDelay optional: how long will the queue wait until it delivers the messages to the {@link DurableQueueConsumer}
     * @return the unique entry id's for the messages queued ordered in the same order as the payloads that were queued
     */
    default List<QueueEntryId> queueMessages(QueueName queueName, List<? extends Message> messages, Optional<Duration> deliveryDelay) {
        return queueMessages(QueueMessages.builder()
                                          .setQueueName(queueName)
                                          .setMessages(messages)
                                          .setDeliveryDelay(deliveryDelay)
                                          .build());
    }

    /**
     * Queue multiple messages to the same queue. All the messages will receive the same {@link QueuedMessage#getNextDeliveryTimestamp()}<br>
     *
     * @param queueName     the name of the Queue the messages will be added to
     * @param messages      the messages to enqueue  ({@link Message}/{@link OrderedMessage})
     * @param deliveryDelay optional: how long will the queue wait until it delivers the messages to the {@link DurableQueueConsumer}
     * @return the unique entry id's for the messages queued ordered in the same order as the payloads that were queued
     */
    default List<QueueEntryId> queueMessages(QueueName queueName, List<? extends Message> messages, Duration deliveryDelay) {
        return queueMessages(queueName,
                             messages,
                             Optional.ofNullable(deliveryDelay));
    }


    /**
     * Queue multiple messages to the same queue. All the messages will receive the same {@link QueuedMessage#getNextDeliveryTimestamp()}<br>
     *
     * @param queueName the name of the Queue the messages will be added to
     * @param messages  the message to enqueue  ({@link Message}/{@link OrderedMessage})
     * @return the unique entry id's for the messages queued, ordered in the same order as the payloads that were queued
     */
    default List<QueueEntryId> queueMessages(QueueName queueName, List<? extends Message> messages) {
        return queueMessages(queueName, messages, Optional.empty());
    }


    /**
     * Queue multiple messages to the same queue. All the messages will receive the same {@link QueuedMessage#getNextDeliveryTimestamp()}<br>
     *
     * @param operation The {@link QueueMessages} operation
     * @return the unique entry id's for the messages queued ordered in the same order as the payloads that were queued
     */
    List<QueueEntryId> queueMessages(QueueMessages operation);


    /**
     * Schedule the message for redelivery after the specified <code>deliveryDelay</code> (called by the {@link DurableQueueConsumer})<br>
     *
     * @param queueEntryId  the unique id of the message that must we will retry the delivery of
     * @param causeForRetry the reason why the message delivery has to be retried (optional)
     * @param deliveryDelay how long will the queue wait until it delivers the message to the {@link DurableQueueConsumer}
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    default Optional<QueuedMessage> retryMessage(QueueEntryId queueEntryId,
                                                 Throwable causeForRetry,
                                                 Duration deliveryDelay) {
        return retryMessage(new RetryMessage(queueEntryId,
                                             causeForRetry,
                                             deliveryDelay));
    }

    /**
     * Schedule the message for redelivery after the specified <code>deliveryDelay</code> (called by the {@link DurableQueueConsumer})<br>
     *
     * @param operation the {@link RetryMessage} operation
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    Optional<QueuedMessage> retryMessage(RetryMessage operation);

    /**
     * Release a message that was claimed for delivery but never reached a message handler, so it can be delivered again
     * after the specified <code>deliveryDelay</code> (called by the {@link DurableQueueConsumer} machinery, e.g. when a consumer
     * began stopping between claiming a message and handing it to a worker).<br>
     * Unlike {@link #retryMessage(QueueEntryId, Throwable, Duration)} the release is not a delivery attempt:
     * {@link QueuedMessage#getRedeliveryAttempts()} and {@link QueuedMessage#getLastDeliveryError()} are left untouched.
     *
     * @param queueEntryId  the unique id of the message to release
     * @param deliveryDelay how long the queue will wait until it delivers the message again
     * @return the released {@link QueuedMessage} wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     * (e.g. if the message is no longer marked as being delivered)
     */
    default Optional<QueuedMessage> releaseUndeliveredMessage(QueueEntryId queueEntryId,
                                                              Duration deliveryDelay) {
        return releaseUndeliveredMessage(new ReleaseUndeliveredMessage(queueEntryId,
                                                                       deliveryDelay));
    }

    /**
     * Release a message that was claimed for delivery but never reached a message handler - see
     * {@link #releaseUndeliveredMessage(QueueEntryId, Duration)}.<br>
     * The default implementation exists so that {@link DurableQueues} implementations written before this operation was added
     * keep compiling: it falls back to {@link #retryMessage(QueueEntryId, Throwable, Duration)}, which counts the release
     * as a redelivery attempt. Implementations should override it to release the message without charging an attempt.
     * <p>
     * The fallback has two further side effects: because it passes no cause, the message's last delivery error is overwritten with
     * {@link RetryMessage#MANUALLY_REQUESTED_REDELIVERY} (as for any {@code retryMessage} call without a cause), and the operation reaches
     * {@link DurableQueuesInterceptor}s as a {@link RetryMessage}, never as a {@link ReleaseUndeliveredMessage}.
     *
     * @param operation the {@link ReleaseUndeliveredMessage} operation
     * @return the released {@link QueuedMessage} wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    default Optional<QueuedMessage> releaseUndeliveredMessage(ReleaseUndeliveredMessage operation) {
        requireNonNull(operation, "You must provide a ReleaseUndeliveredMessage instance");
        operation.validate();
        return retryMessage(operation.getQueueEntryId(), null, operation.getDeliveryDelay());
    }

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message).<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param queueEntryId                    the unique id of the message that must be marked as a Dead Letter Message
     * @param causeForBeingMarkedAsDeadLetter the optional reason for the message being marked as a Dead Letter Message
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    default Optional<QueuedMessage> markAsDeadLetterMessage(QueueEntryId queueEntryId,
                                                            Throwable causeForBeingMarkedAsDeadLetter) {
        return markAsDeadLetterMessage(new MarkAsDeadLetterMessage(queueEntryId,
                                                                   causeForBeingMarkedAsDeadLetter));
    }

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message).<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param queueEntryId                    the unique id of the message that must be marked as a Dead Letter Message
     * @param causeForBeingMarkedAsDeadLetter the optional reason for the message being marked as a Dead Letter Message
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    default Optional<QueuedMessage> markAsDeadLetterMessage(QueueEntryId queueEntryId,
                                                            String causeForBeingMarkedAsDeadLetter) {
        return markAsDeadLetterMessage(new MarkAsDeadLetterMessage(queueEntryId,
                                                                   causeForBeingMarkedAsDeadLetter));
    }

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message).<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param queueEntryId the unique id of the message that must be marked as a Dead Letter Message
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    default Optional<QueuedMessage> markAsDeadLetterMessage(QueueEntryId queueEntryId) {
        return markAsDeadLetterMessage(new MarkAsDeadLetterMessage(queueEntryId));
    }

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message).<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param operation the {@link MarkAsDeadLetterMessage} operation
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    Optional<QueuedMessage> markAsDeadLetterMessage(MarkAsDeadLetterMessage operation);

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message) <b>without returning the updated message</b>.<br>
     * This is useful when the message payload cannot be deserialized (e.g., due to a missing class) and returning the
     * message would trigger another deserialization failure.<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param queueEntryId                    the unique id of the message that must be marked as a Dead Letter Message
     * @param causeForBeingMarkedAsDeadLetter the optional reason for the message being marked as a Dead Letter Message
     * @return true if the operation was successful (message was marked as dead letter), false otherwise
     * @see #markAsDeadLetterMessage(MarkAsDeadLetterMessage)
     */
    default boolean markAsDeadLetterMessageDirect(QueueEntryId queueEntryId,
                                                  Throwable causeForBeingMarkedAsDeadLetter) {
        return markAsDeadLetterMessageDirect(new MarkAsDeadLetterMessageDirect(queueEntryId,
                                                                               causeForBeingMarkedAsDeadLetter));
    }

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message) <b>without returning the updated message</b>.<br>
     * This is useful when the message payload cannot be deserialized (e.g., due to a missing class) and returning the
     * message would trigger another deserialization failure.<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param queueEntryId                    the unique id of the message that must be marked as a Dead Letter Message
     * @param causeForBeingMarkedAsDeadLetter the optional reason for the message being marked as a Dead Letter Message
     * @return true if the operation was successful (message was marked as dead letter), false otherwise
     * @see #markAsDeadLetterMessage(MarkAsDeadLetterMessage)
     */
    default boolean markAsDeadLetterMessageDirect(QueueEntryId queueEntryId,
                                                  String causeForBeingMarkedAsDeadLetter) {
        return markAsDeadLetterMessageDirect(new MarkAsDeadLetterMessageDirect(queueEntryId,
                                                                               causeForBeingMarkedAsDeadLetter));
    }

    /**
     * Mark an already Queued Message as a Dead Letter Message (or Poison Message) <b>without returning the updated message</b>.<br>
     * This is useful when the message payload cannot be deserialized (e.g., due to a missing class) and returning the
     * message would trigger another deserialization failure.<br>
     * Dead Letter Messages won't be delivered to any {@link DurableQueueConsumer} (called by the {@link DurableQueueConsumer})<br>
     * To deliver a Dead Letter Message you must first resurrect the message using {@link #resurrectDeadLetterMessage(QueueEntryId, Duration)}<br>
     *
     * @param operation the {@link MarkAsDeadLetterMessageDirect} operation
     * @return true if the operation was successful (message was marked as dead letter), false otherwise
     * @see #markAsDeadLetterMessage(MarkAsDeadLetterMessage)
     */
    boolean markAsDeadLetterMessageDirect(MarkAsDeadLetterMessageDirect operation);

    /**
     * Resurrect a Dead Letter Message for redelivery after the specified <code>deliveryDelay</code><br>
     *
     * @param queueEntryId  the unique id of the Dead Letter Message that must we will retry the delivery of
     * @param deliveryDelay how long will the queue wait until it delivers the message to the {@link DurableQueueConsumer}
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    default Optional<QueuedMessage> resurrectDeadLetterMessage(QueueEntryId queueEntryId,
                                                               Duration deliveryDelay) {
        return resurrectDeadLetterMessage(new ResurrectDeadLetterMessage(queueEntryId,
                                                                         deliveryDelay));
    }

    /**
     * Resurrect a Dead Letter Message for redelivery after the specified <code>deliveryDelay</code><br>
     *
     * @param operation the {@link ResurrectDeadLetterMessage} operation
     * @return the {@link QueuedMessage} message wrapped in an {@link Optional} if the operation was successful, otherwise it returns an {@link Optional#empty()}
     */
    Optional<QueuedMessage> resurrectDeadLetterMessage(ResurrectDeadLetterMessage operation);

    /**
     * Mark the message as acknowledged - this operation deletes the messages from the Queue<br>
     *
     * @param queueEntryId the unique id of the Message to acknowledge
     * @return true if the operation went well, otherwise false
     */
    default boolean acknowledgeMessageAsHandled(QueueEntryId queueEntryId) {
        return acknowledgeMessageAsHandled(new AcknowledgeMessageAsHandled(queueEntryId));
    }

    /**
     * Mark the message as acknowledged - this operation also deletes the messages from the Queue<br>
     *
     * @param operation the {@link AcknowledgeMessageAsHandled} operation
     * @return true if the operation went well, otherwise false
     */
    boolean acknowledgeMessageAsHandled(AcknowledgeMessageAsHandled operation);

    /**
     * Delete a message (Queued or Dead Letter Message)<br>
     *
     * @param queueEntryId the unique id of the Message to delete
     * @return true if the operation went well, otherwise false
     */
    default boolean deleteMessage(QueueEntryId queueEntryId) {
        return deleteMessage(new DeleteMessage(queueEntryId));
    }

    /**
     * Delete a message (Queued or Dead Letter Message)<br>
     *
     * @param operation the {@link DeleteMessage} operation
     * @return true if the operation went well, otherwise false
     */
    boolean deleteMessage(DeleteMessage operation);

    /**
     * Query the next Queued Message (i.e. not including Dead Letter Messages) that's ready to be delivered to a {@link DurableQueueConsumer}<br>
     *
     * @param queueName the name of the Queue where we will query for the next message ready for delivery
     * @return the next message ready to be delivered (wrapped in an {@link Optional}) or {@link Optional#empty()} if no message is ready for delivery
     */
    default Optional<QueuedMessage> getNextMessageReadyForDelivery(QueueName queueName) {
        return getNextMessageReadyForDelivery(new GetNextMessageReadyForDelivery(queueName));
    }

    /**
     * Query the next Queued Message (i.e. not including Dead Letter Messages) that's ready to be delivered to a {@link DurableQueueConsumer}<br>
     * <p>
     * The normal message processing flow looks like this:
     * <pre>{@code
     * durableQueues.queueMessage(queueName, message);
     * var msgUnderDelivery = durableQueues.getNextMessageReadyForDelivery(queueName);
     * if (msgUnderDelivery.isPresent()) {
     *    try {
     *       handleMessage(msgUnderDelivery.get());
     *       durableQueues.acknowledgeMessageAsHandled(msgUnderDelivery.get().getId());
     *    } catch (Exception e) {
     *       durableQueues.retryMessage(msgUnderDelivery.get().getId(),
     *                                  e,
     *                                  Duration.ofMillis(500));
     *    }
     * }
     * }</pre>
     * <p>
     * Each queue operation is performed in its own transaction, so depending on the type of errors that can occur
     * this MAY leave a dequeued message marked as "being delivered" forever.<br>
     * This is why a {@link DurableQueues} implementation must periodically discover messages that have been under
     * delivery for a long time (aka. stuck messages or timed-out messages) and reset them in order for them to be
     * redelivered.<br>
     *
     * @param operation the {@link GetNextMessageReadyForDelivery} operation
     * @return the next message ready to be delivered (wrapped in an {@link Optional}) or {@link Optional#empty()} if no message is ready for delivery
     */
    Optional<QueuedMessage> getNextMessageReadyForDelivery(GetNextMessageReadyForDelivery operation);

    /**
     * Check if there are any messages queued  (i.e. not including Dead Letter Messages) for the given queue
     *
     * @param queueName the name of the Queue where we will query for queued messages
     * @return true if there are messages queued on the given queue, otherwise false
     */
    boolean hasMessagesQueuedFor(QueueName queueName);


    /**
     * Check if there are any ordered messages queued (ignoring the dead letter message flag) with the specified key in the given queue
     *
     * @param queueName the name of the queue to check
     * @param key       the key to check for
     * @return true if there are ordered messages queued with the specified key in the given queue, otherwise false
     */
    boolean hasOrderedMessageQueuedForKey(QueueName queueName, String key);

    /**
     * Which of the given keys have ordered messages queued (ignoring the dead letter message flag) in the given queue -
     * {@link #hasOrderedMessageQueuedForKey(QueueName, String)} asked once for many keys. A
     * {@code ViewEventProcessor} asks it once per event for the keys the event's aggregate can be queued under, and a
     * batched one once per batch.
     * <p>
     * The default asks {@link #hasOrderedMessageQueuedForKey(QueueName, String)} for each key; an implementation
     * answers it in one query where it can. Called inside a {@link UnitOfWork}, an implementation should answer it on
     * that unit of work's connection rather than take a second one from the pool while the first is held.
     *
     * @param queueName the name of the queue to check
     * @param keys      the keys to check for
     * @return the keys among {@code keys} that have ordered messages queued in the given queue
     */
    default Set<String> getKeysWithOrderedMessagesQueued(QueueName queueName, Collection<String> keys) {
        requireNonNull(queueName, "No queueName provided");
        requireNonNull(keys, "No keys provided");
        var queued = new HashSet<String>();
        for (var key : keys) {
            if (hasOrderedMessageQueuedForKey(queueName, key)) {
                queued.add(key);
            }
        }
        return queued;
    }

    /**
     * Get the total number of messages queued (i.e. not including Dead Letter Messages) for the given queue
     *
     * @param queueName the name of the Queue where we will query for the number of queued messages
     * @return the number of queued messages for the given queue
     */
    default long getTotalMessagesQueuedFor(QueueName queueName) {
        return getTotalMessagesQueuedFor(new GetTotalMessagesQueuedFor(queueName));
    }

    /**
     * Get the total number of messages queued (i.e. not including Dead Letter Messages) for the given queue
     *
     * @param operation the {@link GetTotalMessagesQueuedFor} operation
     * @return the number of queued messages for the given queue
     */
    long getTotalMessagesQueuedFor(GetTotalMessagesQueuedFor operation);

    /**
     * Get the total number of (non-dead-letter) messages queued and number of queued dead-letter Messages for the given queue
     *
     * @param queueName the name of the Queue where we will query for the number of queued messages
     * @return the total number of (non-dead-letter) messages queued and number of queued dead-letter Messages for the given queue
     */
    default QueuedMessageCounts getQueuedMessageCountsFor(QueueName queueName) {
        return getQueuedMessageCountsFor(new GetQueuedMessageCountsFor(queueName));
    }

    /**
     * Get the total number of (non-dead-letter) messages queued and number of queued dead-letter Messages for the given queue
     *
     * @param operation the {@link GetQueuedMessageCountsFor} operation
     * @return the total number of (non-dead-letter) messages queued and number of queued dead-letter Messages for the given queue
     */
    QueuedMessageCounts getQueuedMessageCountsFor(GetQueuedMessageCountsFor operation);

    /**
     * Get the total number of dead-letter-messages/poison-messages queued for the given queue
     *
     * @param queueName the name of the Queue where we will query for the number of dead-letter-messages/poison-messages
     * @return the number of queued messages for the given queue
     */
    default long getTotalDeadLetterMessagesQueuedFor(QueueName queueName) {
        return getTotalDeadLetterMessagesQueuedFor(new GetTotalDeadLetterMessagesQueuedFor(queueName));
    }

    /**
     * Get the total number of dead-letter-messages/poison-messages queued for the given queue
     *
     * @param operation the {@link GetTotalDeadLetterMessagesQueuedFor} operation
     * @return the number of queued messages for the given queue
     */
    long getTotalDeadLetterMessagesQueuedFor(GetTotalDeadLetterMessagesQueuedFor operation);

    /**
     * Query Queued Messages (i.e. not including any Dead Letter Messages) for the given Queue
     *
     * @param queueName         the name of the Queue where we will query for queued messages
     * @param queueingSortOrder the order to return the messages in, see {@link QueueingSortOrder}
     * @param startIndex        the index of the first message to include in the result (used for pagination)
     * @param pageSize          how many messages to include in the result (used for pagination)
     * @return the messages matching the criteria
     */
    default List<QueuedMessage> getQueuedMessages(QueueName queueName,
                                                  QueueingSortOrder queueingSortOrder,
                                                  long startIndex,
                                                  long pageSize) {
        return getQueuedMessages(GetQueuedMessages.builder()
                                                  .setQueueName(queueName)
                                                  .setQueueingSortOrder(queueingSortOrder)
                                                  .setStartIndex(startIndex)
                                                  .setPageSize(pageSize)
                                                  .build());
    }

    /**
     * Query Queued Messages (i.e. not including any Dead Letter Messages) for the given Queue
     *
     * @param operation the {@link GetQueuedMessages} operation
     * @return the messages matching the criteria
     */
    List<QueuedMessage> getQueuedMessages(GetQueuedMessages operation);

    /**
     * Query Dead Letter Messages (i.e. not normal Queued Messages) for the given Queue
     *
     * @param queueName         the name of the Queue where we will query for Dead letter messages
     * @param queueingSortOrder the order to return the messages in, see {@link QueueingSortOrder}
     * @param startIndex        the index of the first message to include in the result (used for pagination)
     * @param pageSize          how many messages to include in the result (used for pagination)
     * @return the dead letter messages matching the criteria
     */
    default List<QueuedMessage> getDeadLetterMessages(QueueName queueName,
                                                      QueueingSortOrder queueingSortOrder,
                                                      long startIndex,
                                                      long pageSize) {
        return getDeadLetterMessages(GetDeadLetterMessages.builder()
                                                          .setQueueName(queueName)
                                                          .setQueueingSortOrder(queueingSortOrder)
                                                          .setStartIndex(startIndex)
                                                          .setPageSize(pageSize)
                                                          .build());
    }

    /**
     * Query Dead Letter Messages (i.e. not normal Queued Messages) for the given Queue
     *
     * @param operation the {@link GetDeadLetterMessages} operation
     * @return the dead letter messages matching the criteria
     */
    List<QueuedMessage> getDeadLetterMessages(GetDeadLetterMessages operation);

    /**
     * Delete all messages (Queued or Dead letter Messages) in the given queue
     *
     * @param queueName the name of the Queue where all the messages will be deleted
     * @return the number of deleted messages
     */
    default int purgeQueue(QueueName queueName) {
        return purgeQueue(new PurgeQueue(queueName));
    }

    /**
     * Delete all messages (Queued or Dead letter Messages) in the given queue.
     * <p>
     * Contract every implementation meets:
     * <ul>
     *     <li>Inside an active unit of work (or a transaction the implementation joins) the purge is part of it and is
     *     atomic with it: committed or rolled back together with the caller's work.</li>
     *     <li>Outside one, an implementation may purge non-atomically - for example in chunks, each in its own short
     *     transaction, or one statement per table. A failure part-way can then leave the queue <em>partly</em> purged:
     *     what was deleted before the failure stays deleted. A caller that needs the queue empty retries the purge;
     *     a repeated purge is safe.</li>
     *     <li>Messages queued while the purge runs may survive it. Only what was in the queue when the purge started is
     *     guaranteed to be considered.</li>
     * </ul>
     * Where the implementations differ:
     * <ul>
     *     <li>{@code PostgresqlDurableQueues}: inside a unit of work one {@code DELETE}; outside one, chunks of at most
     *     1000 rows, each in its own transaction, deleting only messages whose {@code added_ts} is no later than the
     *     purging JVM's clock at the start of the purge. {@code added_ts} is stamped from the <em>enqueuing</em> JVM's
     *     clock, so with clock skew between instances a message queued by an instance whose clock runs ahead may be
     *     kept.</li>
     *     <li>{@code MongoDurableQueues}: one multi-document delete. Inside a MongoDB transaction it joins, it is atomic
     *     with it; outside one MongoDB applies it document by document, so a failure can leave the queue partly purged,
     *     and documents inserted while it runs may or may not be deleted.</li>
     *     <li>{@code ShardOwnedDurableQueues}: never joins the caller's unit of work. It deletes the queue's ordered,
     *     unordered and dead-letter rows with one statement per table on a connection of its own, so it is not atomic
     *     with the caller's work, and a failure between the statements leaves the queue partly purged.</li>
     * </ul>
     *
     * @param operation the {@link PurgeQueue} operation
     * @return the number of deleted messages
     */
    int purgeQueue(PurgeQueue operation);

    /**
     * Query for the next <code>maxNumberOfMessagesToReturn</code> queued messages
     * that are soon ready to be delivered using {@link Instant#now()} as <code>withNextDeliveryTimestampAfter</code><br>
     * This is a useful method for a custom queue consumer to know if it's necessary to
     * call {@link #getNextMessageReadyForDelivery(GetNextMessageReadyForDelivery)}
     *
     * @param queueName                   the name of the queue being queried
     * @param maxNumberOfMessagesToReturn the maximum number of messages to return
     * @return the messages soon ready to be delivered
     */
    default List<NextQueuedMessage> queryForMessagesSoonReadyForDelivery(QueueName queueName,
                                                                         int maxNumberOfMessagesToReturn) {
        return queryForMessagesSoonReadyForDelivery(queueName,
                                                    Instant.now(),
                                                    maxNumberOfMessagesToReturn);
    }

    /**
     * Query for the next <code>maxNumberOfMessagesToReturn</code> queued messages
     * that are soon ready to be delivered<br>
     * This is a useful method for a custom queue consumer to know if it's necessary to
     * call {@link #getNextMessageReadyForDelivery(GetNextMessageReadyForDelivery)}
     *
     * @param queueName                      the name of the queue being queried
     * @param withNextDeliveryTimestampAfter return {@link NextQueuedMessage} with a {@link NextQueuedMessage#nextDeliveryTimestamp} > than this timestamp
     * @param maxNumberOfMessagesToReturn    the maximum number of messages to return
     * @return the messages soon ready to be delivered
     */
    List<NextQueuedMessage> queryForMessagesSoonReadyForDelivery(QueueName queueName,
                                                                 Instant withNextDeliveryTimestampAfter,
                                                                 int maxNumberOfMessagesToReturn);
}
