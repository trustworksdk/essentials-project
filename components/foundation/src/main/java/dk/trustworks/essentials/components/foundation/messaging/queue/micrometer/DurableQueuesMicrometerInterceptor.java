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

package dk.trustworks.essentials.components.foundation.messaging.queue.micrometer;

import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.shared.interceptor.InterceptorChain;
import io.micrometer.core.instrument.*;

import org.slf4j.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

public final class DurableQueuesMicrometerInterceptor implements DurableQueuesInterceptor {
    private static final String QUEUED_MESSAGES_GAUGE_NAME                     = "DurableQueues_QueuedMessages_Size";
    private static final String DEAD_LETTER_MESSAGES_GAUGE_NAME                = "DurableQueues_DeadLetterMessages_Size";
    public static final  String PROCESSED_QUEUED_MESSAGES_COUNTER_NAME         = "DurableQueues_QueuedMessages_Processed";
    public static final  String HANDLED_QUEUED_MESSAGES_COUNTER_NAME           = "DurableQueues_QueuedMessages_Handled";
    public static final  String PROCESSED_QUEUED_MESSAGES_RETRIES_COUNTER_NAME = "DurableQueues_QueuedMessages_Retries";
    public static final  String PROCESSED_DEAD_LETTER_MESSAGES_COUNTER_NAME    = "DurableQueues_DeadLetterMessages_Processed";
    public static final  String QUEUE_NAME_TAG_NAME                            = "QueueName";
    public static final  String MODULE_TAG_NAME                                = "Module";

    /**
     * How long one read of a queue's message counts serves its two gauges. A scrape reads both gauges of a queue
     * within this window, so it costs one count, not two; and a registry that polls gauges more often than it
     * publishes does not turn that into a count per poll.
     */
    public static final Duration DEFAULT_GAUGE_REFRESH_INTERVAL = Duration.ofSeconds(1);

    private static final Logger log = LoggerFactory.getLogger(DurableQueuesMicrometerInterceptor.class);

    private final MeterRegistry                                meterRegistry;
    private final long                                         gaugeRefreshIntervalNanos;
    private final ConcurrentHashMap<QueueName, QueueGaugeState> gauges     = new ConcurrentHashMap<>();
    private volatile DurableQueues                             durableQueues;
    private final List<Tag>                                    commonTags = new ArrayList<>();


    public DurableQueuesMicrometerInterceptor(MeterRegistry meterRegistry,
                                              String moduleTag) {
        this(meterRegistry, moduleTag, DEFAULT_GAUGE_REFRESH_INTERVAL);
    }

    /**
     * @param gaugeRefreshInterval how long one read of a queue's message counts serves its gauges; see
     *                             {@link #DEFAULT_GAUGE_REFRESH_INTERVAL}
     */
    public DurableQueuesMicrometerInterceptor(MeterRegistry meterRegistry,
                                              String moduleTag,
                                              Duration gaugeRefreshInterval) {
        this.meterRegistry = requireNonNull(meterRegistry, "No meterRegistry instance provided");
        this.gaugeRefreshIntervalNanos = requireNonNull(gaugeRefreshInterval, "No gaugeRefreshInterval provided").toNanos();
        Optional.ofNullable(moduleTag).map(t -> Tag.of(MODULE_TAG_NAME, t)).ifPresent(commonTags::add);
    }

    @Override
    public void setDurableQueues(DurableQueues durableQueues) {
        this.durableQueues = requireNonNull(durableQueues, "No durableQueues instance provided");
        durableQueues.getActiveQueueNames().forEach(this::registerQueueGauges);
    }

    /**
     * Registers the queue's two gauges the first time the queue is seen while it is active (consumed) on this node,
     * as before: a node that only enqueues to a queue does not report gauges for it. Reads nothing: the gauges read
     * the counts when the registry asks for their values.
     * <p>
     * Until 0.61.1 every enqueue, dead-lettering, retry, acknowledgement and delete re-counted the queue here, to keep
     * the gauges current. Counting a queue reads every message it holds - delayed ones included - so each enqueue cost
     * time in proportion to the queue's size: 31 ms per enqueue with 200 000 delayed messages on the shard-owned
     * queues, which was most of the database's work.
     */
    private void registerQueueGauges(QueueName queueName) {
        if (gauges.containsKey(queueName)) {
            return;
        }
        var queues = durableQueues;
        if (queues == null || !queues.getActiveQueueNames().contains(queueName)) {
            return;
        }
        gauges.computeIfAbsent(queueName, name -> {
            var state = new QueueGaugeState(name);
            Gauge.builder(QUEUED_MESSAGES_GAUGE_NAME, state, QueueGaugeState::queuedMessages)
                 .tags(buildTagList(QUEUE_NAME_TAG_NAME, name.toString()))
                 .strongReference(true)
                 .register(meterRegistry);
            Gauge.builder(DEAD_LETTER_MESSAGES_GAUGE_NAME, state, QueueGaugeState::deadLetterMessages)
                 .tags(buildTagList(QUEUE_NAME_TAG_NAME, name.toString()))
                 .strongReference(true)
                 .register(meterRegistry);
            return state;
        });
    }

    @Override
    public QueueEntryId intercept(QueueMessage operation, InterceptorChain<QueueMessage, QueueEntryId, DurableQueuesInterceptor> interceptorChain) {
        var queueEntryId = interceptorChain.proceed();
        registerQueueGauges(operation.queueName);
        incProcessedQueuedMessagesCount(operation.queueName);
        return queueEntryId;
    }


    @Override
    public List<QueueEntryId> intercept(QueueMessages operation, InterceptorChain<QueueMessages, List<QueueEntryId>, DurableQueuesInterceptor> interceptorChain) {
        var queueEntryIds = interceptorChain.proceed();
        registerQueueGauges(operation.queueName);
        incProcessedQueuedMessagesCount(operation.queueName, queueEntryIds.size());
        return queueEntryIds;
    }

    @Override
    public QueueEntryId intercept(QueueMessageAsDeadLetterMessage operation, InterceptorChain<QueueMessageAsDeadLetterMessage, QueueEntryId, DurableQueuesInterceptor> interceptorChain) {
        var queueEntryId = interceptorChain.proceed();
        registerQueueGauges(operation.queueName);
        incProcessedQueuedDeadLetterMessagesCount(operation.queueName);
        return queueEntryId;
    }

    @Override
    public Optional<QueuedMessage> intercept(MarkAsDeadLetterMessage operation, InterceptorChain<MarkAsDeadLetterMessage, Optional<QueuedMessage>, DurableQueuesInterceptor> interceptorChain) {
        var optionalQueuedMessage = interceptorChain.proceed();
        optionalQueuedMessage.ifPresent(queuedMessage -> {
            registerQueueGauges(queuedMessage.getQueueName());
            incProcessedQueuedDeadLetterMessagesCount(queuedMessage.getQueueName());
        });
        return optionalQueuedMessage;
    }

    @Override
    public Optional<QueuedMessage> intercept(ResurrectDeadLetterMessage operation, InterceptorChain<ResurrectDeadLetterMessage, Optional<QueuedMessage>, DurableQueuesInterceptor> interceptorChain) {
        var optionalQueuedMessage = interceptorChain.proceed();
        optionalQueuedMessage.ifPresent(queuedMessage -> registerQueueGauges(queuedMessage.getQueueName()));
        return optionalQueuedMessage;
    }

    @Override
    public Optional<QueuedMessage> intercept(RetryMessage operation, InterceptorChain<RetryMessage, Optional<QueuedMessage>, DurableQueuesInterceptor> interceptorChain) {
        var optionalQueuedMessage = interceptorChain.proceed();
        optionalQueuedMessage.ifPresent(queuedMessage -> registerQueueGauges(queuedMessage.getQueueName()));
        return optionalQueuedMessage;
    }

    // AcknowledgeMessageAsHandled and DeleteMessage are not intercepted: they only refreshed the gauges, and they had
    // to look the queue name up to do it. A node that only consumes a queue registers its gauges when it handles
    // a message, below.

    @Override
    public Void intercept(HandleQueuedMessage operation, InterceptorChain<HandleQueuedMessage, Void, DurableQueuesInterceptor> interceptorChain) {
        interceptorChain.proceed();
        var queueName = operation.getMessage().getQueueName();
        registerQueueGauges(queueName);
        meterRegistry.counter(HANDLED_QUEUED_MESSAGES_COUNTER_NAME, buildTagList(QUEUE_NAME_TAG_NAME, queueName.toString()))
                     .increment();
        return null;
    }

    private void incProcessedQueuedMessagesCount(QueueName queueName) {
        requireNonNull(queueName, "No queueName provided");
        meterRegistry.counter(PROCESSED_QUEUED_MESSAGES_COUNTER_NAME, buildTagList(QUEUE_NAME_TAG_NAME, queueName.toString()))
                     .increment();
    }


    private void incProcessedQueuedMessagesCount(QueueName queueName, int countIncrease) {
        requireNonNull(queueName, "No queueName provided");
        meterRegistry.counter(PROCESSED_QUEUED_MESSAGES_COUNTER_NAME, buildTagList(QUEUE_NAME_TAG_NAME, queueName.toString()))
                     .increment(countIncrease);
    }


    private void incProcessedQueuedDeadLetterMessagesCount(QueueName queueName) {
        requireNonNull(queueName, "No queueName provided");
        meterRegistry.counter(PROCESSED_DEAD_LETTER_MESSAGES_COUNTER_NAME, buildTagList(QUEUE_NAME_TAG_NAME, queueName.toString()))
                     .increment();
    }

    private void incQueuedMessagesRetriesCount(QueueName queueName) {
        requireNonNull(queueName, "No queueName provided");
        meterRegistry.counter(PROCESSED_QUEUED_MESSAGES_RETRIES_COUNTER_NAME, buildTagList(QUEUE_NAME_TAG_NAME, queueName.toString()))
                     .increment();
    }

    private List<Tag> buildTagList(String key, String value) {
        ArrayList<Tag> tagList = new ArrayList<>(this.commonTags);
        tagList.add(Tag.of(key, value));
        return tagList;
    }

    /**
     * A queue's two gauge values, read together, at most once per refresh interval, and only when the registry asks
     * for them. A failed read keeps the previous values: a gauge function that throws fails the whole scrape.
     */
    private final class QueueGaugeState {
        private final QueueName queueName;
        private       long      readAtNanos;
        private       boolean   read;
        private       long      queuedMessages;
        private       long      deadLetterMessages;

        private QueueGaugeState(QueueName queueName) {
            this.queueName = queueName;
        }

        private synchronized double queuedMessages() {
            refreshIfStale();
            return queuedMessages;
        }

        private synchronized double deadLetterMessages() {
            refreshIfStale();
            return deadLetterMessages;
        }

        private void refreshIfStale() {
            var now = System.nanoTime();
            if (read && now - readAtNanos < gaugeRefreshIntervalNanos) {
                return;
            }
            var queues = durableQueues;
            if (queues == null || !queues.getActiveQueueNames().contains(queueName)) {
                return;
            }
            try {
                var counts = queues.getQueuedMessageCountsFor(queueName);
                queuedMessages = counts.numberOfQueuedMessages();
                deadLetterMessages = counts.numberOfQueuedDeadLetterMessages();
            } catch (RuntimeException e) {
                log.debug("Could not read the message counts of queue '{}' for its gauges; keeping the previous values", queueName, e);
            }
            // Also after a failure: a database that is down is not asked again on every gauge read
            read = true;
            readAtNanos = now;
        }
    }

}
