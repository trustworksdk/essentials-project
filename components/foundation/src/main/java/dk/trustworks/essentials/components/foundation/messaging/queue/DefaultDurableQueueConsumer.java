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

import dk.trustworks.essentials.components.foundation.IOExceptionUtil;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.QueuedMessage.DeliveryMode;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.shared.concurrent.ThreadFactoryBuilder;
import org.slf4j.*;
import reactor.core.publisher.Mono;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static dk.trustworks.essentials.shared.Exceptions.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;
import static dk.trustworks.essentials.shared.interceptor.InterceptorChain.newInterceptorChainForOperation;

/**
 * The default {@link DurableQueueConsumer} which provides basic implementation (including retrying messages
 * in case of failure, polling interval optimization, etc.)<br>
 * Log levels of interest:
 * <pre>{@code
 * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer
 * dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures
 * }</pre>
 *
 * @param <DURABLE_QUEUES> the concrete type of {@link DurableQueues} implementation
 * @param <UOW>            the {@link UnitOfWork} type
 * @param <UOW_FACTORY>    the {@link UnitOfWorkFactory} type
 */
public abstract class DefaultDurableQueueConsumer<DURABLE_QUEUES extends DurableQueues, UOW extends UnitOfWork, UOW_FACTORY extends UnitOfWorkFactory<UOW>>
        implements DurableQueueConsumer, DurableQueueConsumerNotifications {
    public static final Logger   LOG                                          = LoggerFactory.getLogger(DurableQueueConsumer.class);
    public static final Logger   MESSAGE_HANDLING_FAILURE_LOG                 = LoggerFactory.getLogger(DurableQueueConsumer.class.getName() + ".MessageHandlingFailures");
    public static final Runnable NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE = () -> {
    };

    public final     QueueName                             queueName;
    private final    ConsumeFromQueue                      consumeFromQueue;
    private final    List<DurableQueuesInterceptor>        interceptors;
    private volatile boolean                               started;
    private final    ScheduledExecutorService              scheduler;
    private final    DURABLE_QUEUES                        durableQueues;
    private final    HandlerTimeoutOverrun                 handlerTimeoutOverrun = new HandlerTimeoutOverrun();
    private final    Consumer<DurableQueueConsumer>        removeDurableQueueConsumer;
    private final    UOW_FACTORY                           unitOfWorkFactory;
    private final    QueuePollingOptimizer                 queuePollingOptimizer;
    private final    long                                  pollingIntervalMs;
    /**
     * Only used for {@link DeliveryMode#IN_ORDER} - it is used to ensure that two (or more) threads aren't handling messages
     * belonging to the same {@link OrderedMessage#getKey()}
     * <p>
     * Key: The thread instance processing a given {@link OrderedMessage}<br>
     * Value: The {@link OrderedMessage} currently being handled by the Thread
     */
    private final    ConcurrentMap<Thread, OrderedMessage> orderedMessageDeliveryThreads = new ConcurrentHashMap<>();

    /**
     * @param consumeFromQueue what to consume — the queue, consumer name, parallelism and redelivery policy
     * @param dependencies     what to consume it with — see {@link DurableQueueConsumerDependencies#builder()}
     */
    protected DefaultDurableQueueConsumer(ConsumeFromQueue consumeFromQueue,
                                          DurableQueueConsumerDependencies<DURABLE_QUEUES, UOW, UOW_FACTORY> dependencies) {
        requireNonNull(dependencies, "dependencies is missing - see DurableQueueConsumerDependencies.builder()");
        var unitOfWorkFactory          = dependencies.unitOfWorkFactory();
        var durableQueues              = dependencies.durableQueues();
        var removeDurableQueueConsumer = dependencies.removeDurableQueueConsumer();
        var pollingIntervalMs          = dependencies.pollingIntervalMs();
        var queuePollingOptimizer      = dependencies.queuePollingOptimizer();
        var interceptors               = dependencies.interceptors();

        this.consumeFromQueue = requireNonNull(consumeFromQueue, "consumeFromQueue is missing");
        this.interceptors = new CopyOnWriteArrayList<>(requireNonNull(interceptors, "interceptors is missing"));
        consumeFromQueue.validate();

        this.durableQueues = requireNonNull(durableQueues, "durableQueues is missing");
        // Retained for subclasses that need it; the consumer itself performs each queue operation in its own
        // transaction and never wraps a poll in one.
        this.unitOfWorkFactory = unitOfWorkFactory;
        this.removeDurableQueueConsumer = requireNonNull(removeDurableQueueConsumer, "removeDurableQueueConsumer is missing");
        this.queueName = consumeFromQueue.queueName;


        this.pollingIntervalMs = pollingIntervalMs;
        if (queuePollingOptimizer != null) {
            this.queuePollingOptimizer = queuePollingOptimizer;
        } else {
            this.queuePollingOptimizer = QueuePollingOptimizer.None();
        }

        this.scheduler = consumeFromQueue.getConsumerExecutorService()
                                         .orElseGet(() -> {
                                             LOG.debug("[{}] {} - Creating new ScheduledThreadPool as no ConsumerExecutorService was provided",
                                                       queueName,
                                                       consumeFromQueue.consumerName);
                                             return Executors.newScheduledThreadPool(consumeFromQueue.getParallelConsumers(),
                                                                                     new ThreadFactoryBuilder()
                                                                                             .nameFormat("Queue-" + queueName + "-Polling-%d")
                                                                                             .daemon(true)
                                                                                             .uncaughtExceptionHandler((thread, throwable) -> {
                                                                                                 LOG.error(msg("[{}] {} - Unexpected error",
                                                                                                               queueName,
                                                                                                               consumeFromQueue.consumerName), throwable);
                                                                                             })
                                                                                             .build());
                                         });

        LOG.info("[{}] '{}' - Created '{}' with '{}', {} thread(s) and polling interval {} ms",
                 queueName,
                 consumeFromQueue.consumerName,
                 this.getClass().getSimpleName(),
                 this.queuePollingOptimizer,
                 consumeFromQueue.getParallelConsumers(),
                 pollingIntervalMs);

    }

    /**
     * Synchronized with {@link #stop()}: the queues start a consumer both from their own {@code start()} and from
     * {@code consumeFromQueue} once started, without coordinating, and two starts at once must schedule the pollers once
     */
    @Override
    public synchronized void start() {
        if (!started) {

            LOG.info("[{}] {} - Starting {} DurableQueueConsumer threads with polling interval {} ms",
                     queueName,
                     consumeFromQueue.consumerName,
                     consumeFromQueue.getParallelConsumers(),
                     pollingIntervalMs);
            for (var i = 0; i < consumeFromQueue.getParallelConsumers(); i++) {
                if (i > 0) {
                    try {
                        // As there are multiple parallel consumers, ensure they don't trigger at the exact same time
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        // Ignore
                        Thread.currentThread().interrupt();
                    }
                }
                scheduler.scheduleAtFixedRate(this::pollQueue,
                                              pollingIntervalMs,
                                              pollingIntervalMs,
                                              TimeUnit.MILLISECONDS);
            }
            started = true;
        }
    }

    @Override
    public synchronized void stop() {
        if (started) {
            LOG.info("[{}] {} - Stopping DurableQueueConsumer",
                     queueName,
                     consumeFromQueue.consumerName);
            started = false;
            try {
                // No new poll starts; a poll delivering a message finishes it, up to the stop timeout - see GracefulConsumerStop
                GracefulConsumerStop.drain(scheduler, GracefulConsumerStop.stopTimeoutOf(durableQueues), this, LOG);
            } finally {
                removeDurableQueueConsumer.accept(this);
                LOG.info("[{}] {} - DurableQueueConsumer stopped",
                         queueName,
                         consumeFromQueue.consumerName);
            }
        }
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    @Override
    public QueueName queueName() {
        return queueName;
    }

    @Override
    public String consumerName() {
        return consumeFromQueue.consumerName;
    }


    @Override
    public void cancel() {
        stop();
    }

    @Override
    public RedeliveryPolicy getRedeliveryPolicy() {
        return consumeFromQueue.getRedeliveryPolicy();
    }

    private void pollQueue() {
        if (!started) {
            LOG.trace("[{}] {} - Skipping Polling Queue as the consumer is not started",
                      queueName,
                      consumeFromQueue.consumerName);
            return;
        }
        GracefulConsumerStop.deliveringFor(this, this::pollQueueOnce);
    }

    private void pollQueueOnce() {
        try {
            LOG.trace("[{}] {} - Entered pollQueue",
                      queueName,
                      consumeFromQueue.consumerName);

            if (queuePollingOptimizer.shouldSkipPolling()) {
                LOG.trace("[{}] {} - Skipping queue polling",
                          queueName,
                          consumeFromQueue.consumerName);
                return;
            }

            LOG.trace("[{}] {} - Polling Queue for the next message ready for delivery",
                      queueName,
                      consumeFromQueue.consumerName);
            Runnable postTransactionalSideEffect = null;
            try {
                postTransactionalSideEffect = processNextMessageReadyForDelivery();
            } catch (Exception e) {
                handleProcessNextMessageReadyForDeliveryException(e);
            }

            if (postTransactionalSideEffect != null) {
                postTransactionalSideEffect.run();
            }
            LOG.trace("[{}] {} - Completed pollQueue",
                      queueName,
                      consumeFromQueue.consumerName);
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            if (IOExceptionUtil.isIOException(e)) {
                LOG.debug(msg("[{}] {} - Experienced a Connection issue while polling queue",
                              queueName,
                              consumeFromQueue.consumerName), e);
            } else {
                LOG.error(msg("[{}] {} - Failed to poll queue",
                              queueName,
                              consumeFromQueue.consumerName), e);
            }
        }
    }

    private void handleProcessNextMessageReadyForDeliveryException(Exception e) {
        if (IOExceptionUtil.isIOException(e)) {
            LOG.debug(msg("[{}] {} - Experienced a Connection issue, will retry later",
                          queueName,
                          consumeFromQueue.consumerName), e);
        } else {
            LOG.error(msg("[{}] {} - Experienced an error, will retry later",
                          queueName,
                          consumeFromQueue.consumerName), e);
        }
    }

    private Runnable processNextMessageReadyForDelivery() {
        try {
            if (started) {
                LOG.trace("[{}] {} - Entered {}.processNextMessageReadyForDelivery",
                          queueName,
                          consumeFromQueue.consumerName,
                          DefaultDurableQueueConsumer.class.getSimpleName());
                List<String> excludeOrderedMessagesWithTheseKeys = resolveMessageKeysToExclude();

                // Define a placeholder for the Runnable that will be assigned appropriately later
                Runnable[] resultRunnable = new Runnable[1];
                // Read before the claim reads its own now, so a message due by this time was looked for - see
                // QueuePollingOptimizer#queuePollingReturnedNoMessages(Instant)
                var claimedNoLaterThan = Instant.now();

                // Execute the Mono immediately for getting the message
                Mono<Optional<QueuedMessage>> messageMono = Mono.fromCallable(() -> {
                                                                                  LOG.debug("[{}] {} - Calling {}.getNextMessageReadyForDelivery",
                                                                                            queueName,
                                                                                            consumeFromQueue.consumerName,
                                                                                            durableQueues.getClass().getSimpleName());

                                                                                  var nextMessageReadyForDelivery = durableQueues.getNextMessageReadyForDelivery(
                                                                                          new GetNextMessageReadyForDelivery(queueName, excludeOrderedMessagesWithTheseKeys));
                                                                                  LOG.debug("[{}] {} - {}.getNextMessageReadyForDelivery returned {}",
                                                                                            queueName,
                                                                                            consumeFromQueue.consumerName,
                                                                                            durableQueues.getClass().getSimpleName(),
                                                                                            nextMessageReadyForDelivery);

                                                                                  return nextMessageReadyForDelivery;
                                                                              }
                                                                             )
                                                                // No timeout here: a fetch on a stalled (half-open) connection is bounded only when the
                                                                // application configures a driver socket timeout (pgjdbc socketTimeout, MongoDB
                                                                // socketTimeoutMS), which then covers every other statement too. Both default to 0 =
                                                                // no timeout, so with the defaults nothing bounds the fetch and this consumer's polling
                                                                // can hang until the OS drops the connection. An optional per-consumer fetch timeout is
                                                                // on the roadmap (RW-6)
                                                                .onErrorResume(throwable -> {
                                                                    if (isCriticalError(throwable)) {
                                                                        return Mono.error(throwable);
                                                                    }
                                                                    if (IOExceptionUtil.isIOException(throwable)) {
                                                                        LOG.debug(msg("[{}] {} - Error occurred during {}.getNextMessageReadyForDelivery queue processing",
                                                                                      queueName,
                                                                                      consumeFromQueue.consumerName,
                                                                                      durableQueues.getClass().getSimpleName()), throwable);
                                                                    } else {
                                                                        LOG.error(msg("[{}] {} - Error occurred during {}.getNextMessageReadyForDelivery queue processing",
                                                                                      queueName,
                                                                                      consumeFromQueue.consumerName,
                                                                                      durableQueues.getClass().getSimpleName()), throwable);
                                                                    }
                                                                    return Mono.just(Optional.empty());
                                                                });

                // Subscribe and handle the message
                messageMono.subscribe(optionalQueuedMessage -> {
                    if (optionalQueuedMessage.isPresent()) {
                        LOG.debug("[{}] {} - {}.getNextMessageReadyForDelivery return a Message",
                                  queueName,
                                  consumeFromQueue.consumerName,
                                  durableQueues.getClass().getSimpleName());
                        QueuedMessage queuedMessage = optionalQueuedMessage.get();
                        LOG.trace("[{}] {} - Handling Next Message ReadyForDelivery with id '{}'",
                                  queueName,
                                  consumeFromQueue.consumerName,
                                  queuedMessage.getId());
                        // Assign the Runnable returned by handleMessage
                        if (!started) {
                            LOG.debug("[{}] {} - Consumer was stopped right before Handle Next Message ReadyForDelivery with id '{}'; releasing the message",
                                      queueName,
                                      consumeFromQueue.consumerName,
                                      queuedMessage.getId());
                            releaseUndeliveredMessage(queuedMessage);
                        } else {
                            resultRunnable[0] = handleMessage(queuedMessage);
                        }
                    } else {
                        LOG.debug("[{}] {} - {}.getNextMessageReadyForDelivery did NOT return a Message",
                                  queueName,
                                  consumeFromQueue.consumerName,
                                  durableQueues.getClass().getSimpleName());
                        queuePollingOptimizer.queuePollingReturnedNoMessages(claimedNoLaterThan);
                    }
                });

                // Return the assigned Runnable (it will be set by the subscription)
                return resultRunnable[0] != null ? resultRunnable[0] : NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE;
            } else {
                return NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE;
            }
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            if (IOExceptionUtil.isIOException(e)) {
                LOG.debug(msg("[{}] {} Can't Poll Queue - Connection seems to be broken or closed, this can happen during JVM or application shutdown",
                              queueName,
                              consumeFromQueue.consumerName));
            } else {
                LOG.error(msg("[{}] {} Error Polling Queue",
                              queueName,
                              consumeFromQueue.consumerName), e);
            }
            return NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE;
        } finally {
            LOG.trace("[{}] {} - Completed {}.getNextMessageReadyForDelivery",
                      queueName,
                      consumeFromQueue.consumerName,
                      DefaultDurableQueueConsumer.class.getSimpleName());
        }
    }


    private List<String> resolveMessageKeysToExclude() {
        var orderedMessageLastHandled = orderedMessageDeliveryThreads.get(Thread.currentThread());
        var allOrderedMessages        = new HashSet<>(orderedMessageDeliveryThreads.values());
        allOrderedMessages.remove(orderedMessageLastHandled);
        var excludeOrderedMessagesWithTheseKeys = allOrderedMessages.stream()
                                                                    .map(OrderedMessage::getKey)
                                                                    .collect(Collectors.toList());
        return excludeOrderedMessagesWithTheseKeys;
    }

    private Runnable handleMessage(QueuedMessage queuedMessage) {
        var isOrderedMessage = queuedMessage.getMessage() instanceof OrderedMessage;
        LOG.debug("[{}:{}] {} - Delivering {}message{}. Total attempts: {}, Redelivery Attempts: {}",
                  queueName,
                  queuedMessage.getId(),
                  consumeFromQueue.consumerName,
                  isOrderedMessage ? "Ordered " : "",
                  isOrderedMessage ? msg(" {}:{}", ((OrderedMessage) queuedMessage.getMessage()).getKey(), ((OrderedMessage) queuedMessage.getMessage()).getOrder()) : "",
                  queuedMessage.getTotalDeliveryAttempts(),
                  queuedMessage.getRedeliveryAttempts());
        if (isOrderedMessage) {
            // Keep track of the ordered message being handled, to ensure other threads on this node doesn't start processing messages related to the OrderedMessage#getKey
            orderedMessageDeliveryThreads.put(Thread.currentThread(), (OrderedMessage) queuedMessage.getMessage());
        }
        var handlerStartedAtNanos = System.nanoTime();
        try {
            var operation = HandleQueuedMessage.builder()
                                               .setMessage(queuedMessage)
                                               .setMessageHandler(consumeFromQueue.queueMessageHandler)
                                               .setConsumerStarted(this::isStarted)
                                               .build();
            newInterceptorChainForOperation(operation,
                                            interceptors,
                                            (interceptor, interceptorChain) -> interceptor.intercept(operation, interceptorChain),
                                            () -> {
                                                // The handler gets what the interceptors left on the operation - possibly a
                                                // replacement (e.g. decrypted) - while every queue write below keeps using
                                                // queuedMessage, the entry selected for delivery (setMessage keeps the id)
                                                var deliveredMessage = operation.getMessage();
                                                consumeFromQueue.queueMessageHandler.handle(deliveredMessage);
                                                carryRedeliveryRequestToSelectedMessage(deliveredMessage, queuedMessage);
                                                return (Void) null;
                                            })
                    .proceed();

            if (queuedMessage.isManuallyMarkedForRedelivery()) {
                LOG.debug("[{}:{}] {} - Message handler manually requested redelivery of the message",
                          queueName,
                          queuedMessage.getId(),
                          consumeFromQueue.consumerName);
                durableQueues.getMessageObserver().messageRedeliveryRequested(queuedMessage);
                return retryMessage(queuedMessage, null, queuedMessage.getRedeliveryDelay());
            } else {
                LOG.debug("[{}:{}] {} - Message handled successfully. Deleting the message in the Queue Store message. Total attempts: {}, Redelivery Attempts: {}",
                          queueName,
                          queuedMessage.getId(),
                          consumeFromQueue.consumerName,
                          queuedMessage.getTotalDeliveryAttempts(),
                          queuedMessage.getRedeliveryAttempts());
                if (operation.getAcknowledgedWithHandler() == null) {
                    // Not already acknowledged by an interceptor inside the handler's transaction
                    if (ConsumerQueueWrites.returnedInterruptedByStop(started)) {
                        // A handler that returned while stop() had interrupted it may not have finished its work:
                        // hand the message back rather than delete it unprocessed - see ConsumerQueueWrites
                        LOG.info("[{}:{}] {} - Handler returned while interrupted by the consumer stopping; returning the message for redelivery instead of acknowledging it",
                                 queueName,
                                 queuedMessage.getId(),
                                 consumeFromQueue.consumerName);
                        return retryMessage(queuedMessage, ConsumerQueueWrites.returnedInterruptedByStopCause(), Duration.ZERO);
                    }
                    ConsumerQueueWrites.withInterruptFlagCleared(() -> durableQueues.acknowledgeMessageAsHandled(queuedMessage.getId()));
                }
                // After the acknowledgement, so the count means "delivered and removed", not "the handler returned"
                durableQueues.getMessageObserver()
                             .messageHandled(queuedMessage, Duration.ofNanos(System.nanoTime() - handlerStartedAtNanos));
                orderedMessageDeliveryThreads.remove(Thread.currentThread());
                return () -> queuePollingOptimizer.queuePollingReturnedMessage(queuedMessage);
            }
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            if (!started) {
                // stop() interrupts the delivery threads, so this failure may be that interrupt rather than anything the
                // message did. Classifying it could dead-letter a message that never had a fair attempt: hand it back, and
                // let whichever consumer takes it next classify its next failure. Same rule as CentralizedMessageFetcher.
                // retryMessage writes with the interrupt flag cleared, as every queue write here does - see ConsumerQueueWrites.
                LOG.info("[{}:{}] {} - Handler failed after the consumer began stopping; returning the message for redelivery. Error: {}",
                         queueName,
                         queuedMessage.getId(),
                         consumeFromQueue.consumerName,
                         e.getMessage());
                return retryMessage(queuedMessage, e, Duration.ZERO);
            }
            var decision         = MessageDeliveryClassifier.classify(queuedMessage, e, consumeFromQueue.getRedeliveryPolicy());
            var isPermanentError = decision.outcome() == MessageDeliveryOutcome.PERMANENT_ERROR;
            if (decision.isDeadLetter()) {
                // Dead letter message
                if (isPermanentError) {
                    MESSAGE_HANDLING_FAILURE_LOG.error(msg("[{}:{}] {} - Marking Message as Dead Letter. {}. Message: {}",
                                                           queueName,
                                                           queuedMessage.getId(),
                                                           consumeFromQueue.consumerName,
                                                           decision.describe(),
                                                           queuedMessage),
                                                       e);
                } else {
                    MESSAGE_HANDLING_FAILURE_LOG.warn(msg("[{}:{}] {} - Too many deliveries, marking Message as Dead Letter. {}. Message: {}",
                                                          queueName,
                                                          queuedMessage.getId(),
                                                          consumeFromQueue.consumerName,
                                                          decision.describe(),
                                                          queuedMessage),
                                                      e);
                }

                try {
                    ConsumerQueueWrites.withInterruptFlagCleared(() -> durableQueues.markAsDeadLetterMessage(queuedMessage.getId(), e));
                    durableQueues.getMessageObserver().messageDeadLettered(queuedMessage, e, decision.outcome());
                    orderedMessageDeliveryThreads.remove(Thread.currentThread());
                    return () -> queuePollingOptimizer.queuePollingReturnedMessage(queuedMessage);
                } catch (Throwable ex) {
                    rethrowIfCriticalError(e);
                    var msg = msg("[{}:{}] {} - Failed to mark the Message as a Dead Letter Message. Details: {}. Message: {}",
                                  queueName,
                                  queuedMessage.getId(),
                                  consumeFromQueue.consumerName,
                                  decision.describe(),
                                  queuedMessage);
                    MESSAGE_HANDLING_FAILURE_LOG.error(msg, ex);
                    // Note: Don't clean up orderedMessageDeliveryThreads yet
                    return NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE;
                }
            } else {
                if (MESSAGE_HANDLING_FAILURE_LOG.isTraceEnabled()) {
                    MESSAGE_HANDLING_FAILURE_LOG.trace(msg("[{}:{}] {} - QueueMessageHandler for failed to handle message: {}",
                                                           queueName,
                                                           queuedMessage.getId(),
                                                           consumeFromQueue.consumerName,
                                                           queuedMessage),
                                                       e);
                }
                // Redeliver later
                var redeliveryDelay = consumeFromQueue.getRedeliveryPolicy().calculateNextRedeliveryDelay(queuedMessage.getRedeliveryAttempts());
                return retryMessage(queuedMessage, e, redeliveryDelay);
            }
        } finally {
            handlerTimeoutOverrun.check(queueName, handlerStartedAtNanos, durableQueues.messageHandlingTimeout());
        }
    }

    /**
     * A handler asks for redelivery on the message it was handed. A replacement made with
     * {@link QueuedMessage#withMessage(Message)} forwards that request to the selected message itself, but a replacement
     * built some other way (any {@link QueuedMessage} with the same id) keeps it to itself - so copy it over, because the
     * consumer decides between acknowledging and retrying on the selected message.
     *
     * @param deliveredMessage the message the handler was given
     * @param selectedMessage  the message the consumer selected for delivery
     */
    static void carryRedeliveryRequestToSelectedMessage(QueuedMessage deliveredMessage, QueuedMessage selectedMessage) {
        if (deliveredMessage != selectedMessage
                && deliveredMessage.isManuallyMarkedForRedelivery()
                && !selectedMessage.isManuallyMarkedForRedelivery()) {
            selectedMessage.markForRedeliveryIn(deliveredMessage.getRedeliveryDelay());
        }
    }

    /**
     * Return a message the poll claimed after this consumer began stopping, so no handler ever ran it. Without this it
     * stayed marked as being delivered until the stuck-message reset, a whole {@code messageHandlingTimeout} later.
     * It is released without charging a redelivery attempt - the same rule as {@code CentralizedMessageFetcher}.
     * The write runs with the interrupt flag cleared, because {@link #stop()} interrupts the polling thread and the
     * MongoDB driver refuses a connection on an interrupted thread. A failure is only logged: the stuck-message reset
     * still returns the message.
     */
    private void releaseUndeliveredMessage(QueuedMessage queuedMessage) {
        try {
            ConsumerQueueWrites.withInterruptFlagCleared(() -> durableQueues.releaseUndeliveredMessage(queuedMessage.getId(), Duration.ZERO));
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            LOG.warn(msg("[{}:{}] {} - Failed to release the undelivered message; it is redelivered after the messageHandlingTimeout",
                         queueName,
                         queuedMessage.getId(),
                         consumeFromQueue.consumerName),
                     e);
        }
    }

    private Runnable retryMessage(QueuedMessage queuedMessage, Throwable e, Duration redeliveryDelay) {
        if (MESSAGE_HANDLING_FAILURE_LOG.isDebugEnabled()) {
            MESSAGE_HANDLING_FAILURE_LOG.debug(msg("[{}:{}] {} - Will redeliver {} message with redeliveryDelay '{}'. Number of Redelivery-Attempts so far: {}",
                                                   queueName,
                                                   queuedMessage.getId(),
                                                   consumeFromQueue.consumerName,
                                                   e != null ? "Failed" : "",
                                                   redeliveryDelay,
                                                   queuedMessage.getRedeliveryAttempts()
                                                  ),
                                               e);
        }
        try {
            // Don't update the polling optimizer as the message stays in the queue
            ConsumerQueueWrites.withInterruptFlagCleared(() -> durableQueues.retryMessage(queuedMessage.getId(),
                                                                                          e,
                                                                                          redeliveryDelay));
            if (e != null) {
                // A null cause means the handler asked for redelivery, which messageRedeliveryRequested already reported
                durableQueues.getMessageObserver().messageRetried(queuedMessage, e, redeliveryDelay);
            }
            orderedMessageDeliveryThreads.remove(Thread.currentThread());
            return NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE;
        } catch (Throwable ex) {
            rethrowIfCriticalError(e);
            if (ex.getMessage().contains("Interrupted waiting for lock")) {
                // Usually happening when SpringBoot is performing an unclean shutdown
                MESSAGE_HANDLING_FAILURE_LOG.debug(msg("[{}:{}] {} - Failed to register the message for delayed retry. This can typically happen during JVM or Application shutdown",
                                                       queueName,
                                                       queuedMessage.getId(),
                                                       consumeFromQueue.consumerName), ex);

            } else {
                var msg = msg("[{}:{}] {} - Failed to register the message for delayed retry.",
                              queueName,
                              queuedMessage.getId(),
                              consumeFromQueue.consumerName);
                MESSAGE_HANDLING_FAILURE_LOG.error(msg, ex);
            }
            // Note: Don't clean up orderedMessageDeliveryThreads yet
            return NO_POSTPROCESSING_AFTER_PROCESS_NEXT_MESSAGE;
        }
    }

    @Override
    public void messageAdded(QueuedMessage queuedMessage) {
        queuePollingOptimizer.messageAdded(queuedMessage);
    }

    /**
     * @return the {@link QueuePollingOptimizer} deciding when this consumer polls - e.g. to tell it, through
     * {@link QueuePollingOptimizer#messageScheduledFor(Instant)}, when a message on its queue becomes deliverable
     */
    public QueuePollingOptimizer getQueuePollingOptimizer() {
        return queuePollingOptimizer;
    }

    @Override
    public String toString() {
        return this.getClass().getSimpleName() + "{" +
                ", started=" + started +
                consumeFromQueue.toString() +
                '}';
    }


}
