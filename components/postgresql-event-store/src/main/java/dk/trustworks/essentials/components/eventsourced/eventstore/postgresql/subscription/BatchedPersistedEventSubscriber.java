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
package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.GlobalEventOrder;
import dk.trustworks.essentials.components.foundation.IOExceptionUtil;
import dk.trustworks.essentials.shared.Exceptions;
import dk.trustworks.essentials.shared.collections.Lists;
import org.reactivestreams.Subscription;
import org.slf4j.*;
import reactor.core.publisher.*;
import reactor.core.scheduler.*;
import reactor.util.retry.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import java.util.function.BiConsumer;

import static dk.trustworks.essentials.shared.FailFast.*;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * Batching alternative to the {@link PersistedEventSubscriber} that processes events in batches
 * to improve throughput and reduce database load. This is a specialized subscriber
 * that should be used when high throughput is needed and the event handlers can
 * efficiently process batches of events.
 * <p>
 * Key features:
 * <ul>
 *   <li>Processes events in batches for improved throughput</li>
 *   <li>Uses the same retry mechanism as PersistedEventSubscriber</li>
 *   <li>Tracks batch progress and updates resume points only after entire batch completes</li>
 *   <li>Only requests more events after batch processing completes, and then only up to
 *       <code>max(eventStorePollingBatchSize, 2 * maxBatchSize)</code> events requested and not yet handled.
 *       With an {@link EventStoreSubscription} implementation of your own, this limits each request only</li>
 *   <li>Supports max latency for processing partial batches, counted from the first event collected for the batch. While
 *       another batch is being handled a partial batch keeps collecting events; if max latency has passed when that one
 *       ends, it is handled then</li>
 * </ul>
 * Batches are handled on a single thread owned by this subscriber (not a JVM-wide scheduler), so a batch whose
 * {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP} retries are backing off holds up only this subscription.
 * A batch is started only once the handling of the batch before it has ended, I/O retries included, so a later batch never
 * moves the resume point past a batch still waiting for its retry (see {@code startNextBatchIfIdle}).
 * <p>
 * A failure that surfaces after this subscriber was disposed (stop, {@code resetFrom}, unsubscribe) is not a verdict on
 * the batch: neither the <code>onErrorHandler</code> nor the observer is told, and the resume point stays at the batch,
 * so the restarted subscription handles it again (see {@link SubscriptionStoppedDuringRetryException}).
 * <p>
 * Before the {@link SubscriptionErrorPolicy} skips or stops a batch, the event handler may take the failed batch over
 * instead - see {@link BatchedPersistedEventHandler#handOffFailedBatch(List, Throwable)}.
 * <p>
 * Acknowledgement: the subscriber acknowledges a batch through its {@link SubscriberAcknowledgement} (see
 * {@link BatchedPersistedEventSubscriberBuilder#setSubscriberAcknowledgement(SubscriberAcknowledgement)}) inside the unit of
 * work that handled it, after {@link BatchedPersistedEventHandler#handleBatch(List)} returned - so an event store that
 * honours the acknowledgement resolves the transient gaps of the gap fills in it atomically with the batch - and a batch
 * the {@link SubscriptionErrorPolicy} skips once that is decided. Events still collected for a batch, a batch it stops at
 * or was stopped while handling, and events it ignores because it has stopped are not acknowledged: they are owed to the
 * restarted subscription, and a gap fill among them keeps its gap. Only while the event store does not honour the
 * acknowledgement ({@link SubscriberAcknowledgement#isHonoured()} is false - it resolves a gap fill's gap once it handed the
 * event on) does the subscriber protect such a gap fill by holding its resume point at it instead.
 */
public class BatchedPersistedEventSubscriber extends BaseSubscriber<PersistedEvent> {
    private static final Logger log = LoggerFactory.getLogger(BatchedPersistedEventSubscriber.class);

    private final BatchedPersistedEventHandler          eventHandler;
    private final EventStoreSubscription                eventStoreSubscription;
    private final BiConsumer<PersistedEvent, Throwable> onErrorHandler;
    private final RetryBackoffSpec                      forwardToEventHandlerRetryBackoffSpec;
    private final long                                  eventStorePollingBatchSize;
    private final EventStore                            eventStore;
    private final int                                   maxBatchSize;
    private final Duration                              maxLatency;
    private final SubscriptionErrorPolicy               subscriptionErrorPolicy;
    /**
     * Reports every batch this subscriber is done with - see the class javadoc
     */
    private final SubscriberAcknowledgement             acknowledgement;
    /**
     * The resume point of the subscription incarnation this subscriber serves - captured once, so a batch of this
     * (by then disposed) subscriber that completes or fails late cannot move the resume point of a restarted
     * subscription. See {@code PersistedEventSubscriber#resumePoint}
     */
    private final SubscriptionResumePoint               resumePoint;
    /**
     * Guards the resume point against a batch completing concurrently with {@link #holdResumePointAt(PersistedEvent)}
     */
    private final Object                                resumePointLock = new Object();
    private volatile boolean                            stoppedByErrorPolicy;
    /**
     * Resumes the subscription after a stop, and decides when a stopping policy skips a batch instead - set by the
     * builder before the subscriber is subscribed. Null for a subscriber built outside an {@link EventStoreSubscriptionManager}'s
     * subscription: it then stays stopped until resumed by hand
     */
    SubscriptionAutoResumer                             autoResumer;
    /**
     * Set once the resume point must stay where {@link #holdResumePointAt(PersistedEvent)} left it: by a
     * {@link SubscriptionErrorPolicy.Mode#STOP}, or by a stop that interrupted the handling of a batch
     */
    private volatile boolean                            resumePointHeld;
    /**
     * Set when the upstream completed, which also marks this subscriber disposed - see {@link #isStopped()}
     */
    private volatile boolean                            completed;

    // Thread-safe priority queue of events being collected for a batch, sorted by global event order
    private final ConcurrentLinkedQueue<PersistedEvent> eventQueue;
    private final AtomicInteger                         queueSize;
    private final Lock                                  processingLock;
    private final ScheduledExecutorService              scheduler;
    /**
     * Runs {@link BatchedPersistedEventHandler#handleBatch(List)}, including the synchronous {@link SubscriptionErrorPolicy} retries.
     * Owned by this subscriber: the retries sleep on it, so it must not be a thread other subscriptions depend on
     */
    private final Scheduler                             batchHandlerScheduler;
    private final AtomicReference<ScheduledFuture<?>>   scheduledProcessing;
    /**
     * {@link #firstEventCollectedAt} when no event has been collected since the last batch was taken
     */
    private static final long                           NO_EVENT_COLLECTED    = 0;
    /**
     * {@link System#nanoTime()} when the first event of the batch being collected arrived, or {@link #NO_EVENT_COLLECTED}.
     * Set after the event was added to {@link #eventQueue} and cleared before a batch is taken from it, so an event left
     * in the queue always has a time. That time can be an earlier event's, which only makes a batch partial sooner
     */
    private final AtomicLong                            firstEventCollectedAt = new AtomicLong(NO_EVENT_COLLECTED);
    private final long                                  maxLatencyNanos;
    /**
     * Batches collected but not yet started: a batch is started only once the handling of the batch before it has ended,
     * I/O retries included (see {@link #startNextBatchIfIdle()})
     */
    private final ConcurrentLinkedQueue<PendingBatch>   pendingBatches     = new ConcurrentLinkedQueue<>();
    /**
     * Events requested and not yet done with: still to arrive, collected for a batch, in a pending batch or being handled
     */
    private final AtomicLong                            outstandingEvents  = new AtomicLong();
    /**
     * What a request after a batch brings {@link #outstandingEvents} up to at most. It bounds how many events are held in
     * memory while a batch waits for its I/O retry, and leaves room to collect a full batch while another is handled
     */
    private final long                                  maxOutstandingEvents;
    /**
     * True from the start of a batch's handling until it has ended - handled, given up on, or abandoned by a stop
     */
    private final AtomicBoolean                         batchInFlight      = new AtomicBoolean();
    /**
     * Set on completion: the {@link #batchHandlerScheduler} is disposed once the batches still owed have been handled
     */
    private volatile boolean                            disposeHandlerSchedulerWhenIdle;
    private final AtomicBoolean                         handlerSchedulerDisposed = new AtomicBoolean();

    /**
     * A batch waiting for the batch before it, and what starts its handling
     */
    private record PendingBatch(List<PersistedEvent> events, Runnable start) {
    }

    /**
     * Create a {@link BatchedPersistedEventSubscriberBuilder} that names every argument.
     *
     * @return the builder
     */
    public static BatchedPersistedEventSubscriberBuilder builder() {
        return new BatchedPersistedEventSubscriberBuilder();
    }

    /**
     * Subscribe with indefinite retries in relation to Exceptions where {@link IOExceptionUtil#isIOException(Throwable)} return true
     *
     * @param eventHandler               The event handler that batches of {@link PersistedEvent}'s are forwarded to
     * @param eventStoreSubscription     the {@link EventStoreSubscription} (as created by {@link EventStoreSubscriptionManager})
     * @param onErrorHandler             The error handler called for any non-retryable Exceptions (as specified by the {@link RetryBackoffSpec})
     *                                   Similar to the {@link PersistedEventSubscriber} error handler
     * @param eventStorePollingBatchSize The batch size used when polling events from the {@link EventStore}
     * @param eventStore                 The {@link EventStore} to use
     * @param maxBatchSize               The maximum number of events to include in a batch before processing
     * @param maxLatency                 The maximum time to wait before processing a partial batch, counted from its first event
     */
    BatchedPersistedEventSubscriber(BatchedPersistedEventHandler eventHandler,
                             EventStoreSubscription eventStoreSubscription,
                             BiConsumer<PersistedEvent, Throwable> onErrorHandler,
                             long eventStorePollingBatchSize,
                             EventStore eventStore,
                             int maxBatchSize,
                             Duration maxLatency) {
        this(eventHandler,
             eventStoreSubscription,
             onErrorHandler,
             Retry.backoff(Long.MAX_VALUE, Duration.ofMillis(100)) // Initial delay of 100ms
                  .maxBackoff(Duration.ofSeconds(1)) // Maximum backoff of 1 second
                  .jitter(0.5)
                  .filter(IOExceptionUtil::isIOException),
             eventStorePollingBatchSize,
             eventStore,
             maxBatchSize,
             maxLatency);
    }

    /**
     * Subscribe with custom {@link RetryBackoffSpec}
     *
     * @param eventHandler                          The event handler that batches of {@link PersistedEvent}'s are forwarded to
     * @param eventStoreSubscription                the {@link EventStoreSubscription} (as created by {@link EventStoreSubscriptionManager})
     * @param onErrorHandler                        The error handler called for any non-retryable Exceptions (as specified by the {@link RetryBackoffSpec})
     * @param forwardToEventHandlerRetryBackoffSpec The {@link RetryBackoffSpec} used
     * @param eventStorePollingBatchSize            The batch size used when polling events from the {@link EventStore}
     * @param eventStore                            The {@link EventStore} to use
     * @param maxBatchSize                          The maximum number of events to include in a batch before processing
     * @param maxLatency                            The maximum time to wait before processing a partial batch, counted from its first event
     */
    BatchedPersistedEventSubscriber(BatchedPersistedEventHandler eventHandler,
                                           EventStoreSubscription eventStoreSubscription,
                                           BiConsumer<PersistedEvent, Throwable> onErrorHandler,
                                           RetryBackoffSpec forwardToEventHandlerRetryBackoffSpec,
                                           long eventStorePollingBatchSize,
                                           EventStore eventStore,
                                           int maxBatchSize,
                                           Duration maxLatency) {
        this(eventHandler,
             eventStoreSubscription,
             onErrorHandler,
             forwardToEventHandlerRetryBackoffSpec,
             eventStorePollingBatchSize,
             eventStore,
             maxBatchSize,
             maxLatency,
             SubscriptionErrorPolicy.skip());
    }

    /**
     * Target of {@link BatchedPersistedEventSubscriberBuilder#build()}. The other parameters are described on
     * {@link #BatchedPersistedEventSubscriber(BatchedPersistedEventHandler, EventStoreSubscription, BiConsumer, RetryBackoffSpec, long, EventStore, int, Duration)}
     *
     * @param subscriptionErrorPolicy what to do when handling a batch fails with an error the <code>forwardToEventHandlerRetryBackoffSpec</code>
     *                                doesn't retry. The policy applies to the batch as a whole: {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}
     *                                retries the whole batch, {@link SubscriptionErrorPolicy.Mode#STOP} stops at the first event of the batch
     */
    BatchedPersistedEventSubscriber(BatchedPersistedEventHandler eventHandler,
                                    EventStoreSubscription eventStoreSubscription,
                                    BiConsumer<PersistedEvent, Throwable> onErrorHandler,
                                    RetryBackoffSpec forwardToEventHandlerRetryBackoffSpec,
                                    long eventStorePollingBatchSize,
                                    EventStore eventStore,
                                    int maxBatchSize,
                                    Duration maxLatency,
                                    SubscriptionErrorPolicy subscriptionErrorPolicy) {
        this(eventHandler,
             eventStoreSubscription,
             onErrorHandler,
             forwardToEventHandlerRetryBackoffSpec,
             eventStorePollingBatchSize,
             eventStore,
             maxBatchSize,
             maxLatency,
             subscriptionErrorPolicy,
             SubscriberAcknowledgement.create());
    }

    /**
     * Target of {@link BatchedPersistedEventSubscriberBuilder#build()}. The other parameters are described on
     * {@link #BatchedPersistedEventSubscriber(BatchedPersistedEventHandler, EventStoreSubscription, BiConsumer, RetryBackoffSpec, long, EventStore, int, Duration, SubscriptionErrorPolicy)}
     *
     * @param acknowledgement reports every batch this subscriber is done with - pass the same one to the event store's
     *                        poll this subscriber subscribes to
     */
    BatchedPersistedEventSubscriber(BatchedPersistedEventHandler eventHandler,
                                    EventStoreSubscription eventStoreSubscription,
                                    BiConsumer<PersistedEvent, Throwable> onErrorHandler,
                                    RetryBackoffSpec forwardToEventHandlerRetryBackoffSpec,
                                    long eventStorePollingBatchSize,
                                    EventStore eventStore,
                                    int maxBatchSize,
                                    Duration maxLatency,
                                    SubscriptionErrorPolicy subscriptionErrorPolicy,
                                    SubscriberAcknowledgement acknowledgement) {
        this.subscriptionErrorPolicy = requireNonNull(subscriptionErrorPolicy, "No subscriptionErrorPolicy provided");
        this.acknowledgement = requireNonNull(acknowledgement, "No acknowledgement provided");
        this.eventHandler = requireNonNull(eventHandler, "No eventHandler provided");
        this.eventStoreSubscription = requireNonNull(eventStoreSubscription, "No eventStoreSubscription provided");
        this.onErrorHandler = requireNonNull(onErrorHandler, "No errorHandler provided");
        this.forwardToEventHandlerRetryBackoffSpec = SubscriptionErrorPolicyRetries.neverRetryingAStop(requireNonNull(forwardToEventHandlerRetryBackoffSpec, "No retryBackoffSpec provided"));
        this.eventStorePollingBatchSize = eventStorePollingBatchSize;
        this.eventStore = requireNonNull(eventStore, "No eventStore provided");
        this.maxBatchSize = maxBatchSize;
        this.maxLatency = requireNonNull(maxLatency, "No maxLatency provided");
        this.maxLatencyNanos = TimeUnit.NANOSECONDS.convert(maxLatency);
        this.maxOutstandingEvents = Math.max(eventStorePollingBatchSize, 2L * maxBatchSize);

        requireTrue(eventStorePollingBatchSize > 0, "eventStorePollingBatchSize must be > 0");
        requireTrue(maxBatchSize > 0, "maxBatchSize must be > 0");

        // Verify that the provided eventStoreSubscription supports resume-points
        this.resumePoint = eventStoreSubscription.currentResumePoint().orElseThrow(() ->
                                                                        new IllegalArgumentException(msg("The provided {} doesn't support resume-points",
                                                                                                         eventStoreSubscription.getClass().getName())));

        // Initialize thread-safe collections and scheduler
        this.eventQueue = new ConcurrentLinkedQueue<>();
        this.queueSize = new AtomicInteger(0);
        this.processingLock = new ReentrantLock();

        // Create a daemon scheduler for the latency-based batch processing
        var executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r);
            thread.setName("BatchedEventSubscriber-" + eventStoreSubscription.subscriberId() + "-Timer");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        this.scheduler = executor;
        this.batchHandlerScheduler = Schedulers.newSingle("BatchedEventSubscriber-" + eventStoreSubscription.subscriberId() + "-" + eventStoreSubscription.aggregateType() + "-Handler", true);
        this.scheduledProcessing = new AtomicReference<>();

        // Schedule the first check for partial batches
        schedulePartialBatchProcessing(maxLatencyNanos);
    }

    @Override
    protected void hookOnSubscribe(Subscription subscription) {
        log.debug("[{}-{}] On Subscribe with eventStorePollingBatchSize {}, maxBatchSize {}, maxLatency {}",
                  eventStoreSubscription.subscriberId(),
                  eventStoreSubscription.aggregateType(),
                  eventStorePollingBatchSize,
                  maxBatchSize,
                  maxLatency
                 );
        eventStoreSubscription.request(eventStorePollingBatchSize);
    }

    /**
     * {@link #request(long)} that also counts the events as outstanding. The batched subscriptions in this package request
     * through it, so every request that reaches the event store is counted whoever made it: this subscriber, the
     * <code>onErrorHandler</code> or a caller of {@link EventStoreSubscription#request(long)}
     *
     * @param numberOfEvents the number of events to request
     */
    void requestEvents(long numberOfEvents) {
        // request(long) refuses 0 and negative numbers, so those are not outstanding
        if (numberOfEvents > 0) {
            // Capped at Long.MAX_VALUE, which a caller may request to mean "unbounded"
            outstandingEvents.accumulateAndGet(numberOfEvents, Operators::addCap);
        }
        request(numberOfEvents);
    }

    /**
     * This subscriber is done with a batch: its events are no longer outstanding. Never below 0 - an
     * {@link EventStoreSubscription} that does not request through {@link #requestEvents(long)} leaves the events uncounted
     */
    private void noLongerOutstanding(List<PersistedEvent> batch) {
        outstandingEvents.updateAndGet(outstanding -> Math.max(0, outstanding - batch.size()));
    }

    /**
     * Request more events after a batch: <code>wanted</code> (at least 1), but no more than what brings the outstanding events
     * up to {@link #maxOutstandingEvents}. Requests nothing only when that many are outstanding already, so the
     * subscription never runs out of demand
     */
    private void requestUpToMaxOutstanding(int wanted, PersistedEvent lastEvent) {
        var requestSize = Math.min(Math.max(1, wanted), maxOutstandingEvents - outstandingEvents.get());
        if (log.isTraceEnabled()) {
            log.trace("[{}-{}] (#{}) Requesting {} events from the EventStore",
                      eventStoreSubscription.subscriberId(),
                      eventStoreSubscription.aggregateType(),
                      lastEvent.globalEventOrder(),
                      Math.max(0, requestSize));
        }
        if (requestSize > 0) {
            eventStoreSubscription.request(requestSize);
        }
    }

    @Override
    protected void hookOnNext(PersistedEvent event) {
        if (resumePointHeld) {
            // Events already requested before the stop still arrive - they are left for the restarted subscription, and not
            // acknowledged. Only if the event store does not honour the acknowledgement does the hold move down to a gap
            // fill below it (see holdResumePointBelow)
            var resumeFrom = acknowledgement.isHonoured() ? currentResumePoint() : holdResumePointAt(event);
            log.debug("[{}-{}] Ignoring event #{} - the subscriber has stopped (stopped by the {} SubscriptionErrorPolicy: {}). The resume point stays at #{}",
                      eventStoreSubscription.subscriberId(),
                      eventStoreSubscription.aggregateType(),
                      event.globalEventOrder(),
                      subscriptionErrorPolicy.mode(),
                      stoppedByErrorPolicy,
                      resumeFrom);
            return;
        }
        // Add the event to our queue
        eventQueue.add(event);
        int currentSize = queueSize.incrementAndGet();
        if (firstEventCollectedAt.get() == NO_EVENT_COLLECTED) {
            // | 1: never NO_EVENT_COLLECTED
            firstEventCollectedAt.set(System.nanoTime() | 1);
        }

        log.trace("[{}-{}] Added event #{} to batch (batch size: {}/{})",
                  eventStoreSubscription.subscriberId(),
                  eventStoreSubscription.aggregateType(),
                  event.globalEventOrder(),
                  currentSize,
                  maxBatchSize);

        // Process the batch if we've reached max batch size
        if (currentSize >= maxBatchSize) {
            processBatchIfNotAlreadyProcessing();
        }
    }

    @Override
    protected void hookOnComplete() {
        // Before the final batch below: it is handled under the SubscriptionErrorPolicy, not as a stop (see isStopped())
        completed = true;
        // Process any remaining events in the batch when the stream completes
        if (!eventQueue.isEmpty()) {
            processBatchIfNotAlreadyProcessing();
        }

        // Clean up the scheduler
        cancelScheduledProcessing();
        scheduler.shutdown();
        // Gracefully, and only once idle: the batches still owed (the final one above included) must still be handled
        disposeHandlerSchedulerWhenIdle = true;
        disposeHandlerSchedulerIfIdle();

        super.hookOnComplete();
    }

    @Override
    protected void hookOnCancel() {
        // What is still collected for a batch, or waits for the batch before it, is never handled by this subscriber - nor acknowledged
        holdResumePointBelow(unstartedEvents());
        // Clean up the scheduler
        cancelScheduledProcessing();
        scheduler.shutdown();
        // Interrupts a batch in its retry backoff, which then leaves the resume point at the batch (see SubscriptionStoppedDuringRetryException)
        batchHandlerScheduler.dispose();

        super.hookOnCancel();
    }

    @Override
    protected void hookOnError(Throwable throwable) {
        // As on cancel: what is still collected for a batch, or waits for the batch before it, is never handled by this subscriber
        holdResumePointBelow(unstartedEvents());
        // Clean up the scheduler
        cancelScheduledProcessing();
        scheduler.shutdown();
        batchHandlerScheduler.dispose();

        super.hookOnError(throwable);
    }

    /**
     * @return true once this subscriber has been stopped: disposed (stop, {@code resetFrom}, unsubscribe) or terminated by
     * an upstream error. Not {@link #isDisposed()} on its own - that is also true while {@link #hookOnComplete()} handles
     * the final batch, which must get the {@link SubscriptionErrorPolicy} like any other. Once true it stays true, and it
     * turns true before {@link #hookOnCancel()} disposes the {@link #batchHandlerScheduler}, i.e. before a batch in its
     * retry backoff is interrupted
     */
    private boolean isStopped() {
        return isDisposed() && !completed;
    }

    /**
     * Schedule a check for partial batch processing based on max latency. The check schedules the next one: when the batch
     * being collected is due, or after max latency when none is
     */
    private void schedulePartialBatchProcessing(long delayNanos) {
        // Cancel any existing scheduled task
        cancelScheduledProcessing();

        // Schedule a new check
        var future = scheduler.schedule(() -> {
            var nextCheckNanos = maxLatencyNanos;
            try {
                var remainingNanos = nanosUntilPartialBatchIsDue();
                if (remainingNanos > 0) {
                    nextCheckNanos = remainingNanos;
                } else {
                    processPartialBatchIfDue();
                }
            } catch (Throwable t) {
                log.error("[{}-{}] Error in scheduled partial batch processing",
                          eventStoreSubscription.subscriberId(),
                          eventStoreSubscription.aggregateType(),
                          t);
            } finally {
                // Reschedule for next check if not disposed
                if (!isDisposed()) {
                    schedulePartialBatchProcessing(nextCheckNanos);
                }
            }
        }, delayNanos, TimeUnit.NANOSECONDS);

        scheduledProcessing.set(future);
    }

    /**
     * @return how long until the batch being collected has waited max latency - 0 or less once it has, and max latency
     * when no event has been collected
     */
    private long nanosUntilPartialBatchIsDue() {
        var collectedAt = firstEventCollectedAt.get();
        return collectedAt == NO_EVENT_COLLECTED ? maxLatencyNanos : maxLatencyNanos - (System.nanoTime() - collectedAt);
    }

    /**
     * Process the batch being collected if it has waited max latency and no batch is being handled. While one is, a partial
     * batch could only wait behind it, so it keeps collecting events instead - otherwise a handler slower than max latency
     * would be handed ever more small batches. {@link #startNextBatchIfIdle()} calls this again once no batch is left
     */
    private void processPartialBatchIfDue() {
        if (nanosUntilPartialBatchIsDue() > 0 || batchInFlight.get() || resumePointHeld || isStopped()) {
            return;
        }
        log.debug("[{}-{}] Processing partial batch of {} events due to max latency ({})",
                  eventStoreSubscription.subscriberId(),
                  eventStoreSubscription.aggregateType(),
                  queueSize,
                  maxLatency);
        processBatchIfNotAlreadyProcessing();
    }

    /**
     * Cancel any scheduled batch processing
     */
    private void cancelScheduledProcessing() {
        ScheduledFuture<?> future = scheduledProcessing.getAndSet(null);
        if (future != null && !future.isDone()) {
            future.cancel(false);
        }
    }

    /**
     * Process the current batch of events if not already processing
     */
    private void processBatchIfNotAlreadyProcessing() {
        // Only process if we can acquire the lock
        if (processingLock.tryLock()) {
            try {
                processBatch();
            } finally {
                processingLock.unlock();
            }
        } else {
            log.trace("[{}-{}] Batch processing already in progress, skipping",
                      eventStoreSubscription.subscriberId(),
                      eventStoreSubscription.aggregateType());
        }
    }

    /**
     * A lock to ensure that batch processing occurs sequentially
     */
    private final Lock batchProcessingSequenceLock = new ReentrantLock();

    /**
     * Process the current batch of events
     */
    private void processBatch() {
        // Before the events are taken: one added from here on sets it again, see firstEventCollectedAt
        firstEventCollectedAt.set(NO_EVENT_COLLECTED);

        // Return early if queue is empty
        if (eventQueue.isEmpty()) {
            return;
        }

        var currentBatch = takeCollectedEvents();
        // Not set(0): an event added since they were taken is still in the queue, and may already be counted
        queueSize.addAndGet(-currentBatch.size());

        // Safety check
        if (currentBatch.isEmpty()) {
            return;
        }

        // Sort the batch by global event order to ensure in-order processing within the batch
        currentBatch.sort(Comparator.comparing(PersistedEvent::globalEventOrder));

        var firstEvent     = Lists.first(currentBatch).get();
        var lastEvent      = Lists.last(currentBatch).get();
        var immutableBatch = Collections.unmodifiableList(currentBatch);

        log.debug("[{}-{}] Processing batch of {} events (global event order: [#{} - #{}])",
                  eventStoreSubscription.subscriberId(),
                  eventStoreSubscription.aggregateType(),
                  currentBatch.size(),
                  firstEvent.globalEventOrder(),
                  lastEvent.globalEventOrder());

        // Outside the callable, so an I/O retry (which re-subscribes the callable) doesn't reset the policy's retry budget
        var policyRetriesPerformed = new AtomicInteger();
        var attemptsStarted        = new AtomicInteger();
        // Started only once the batch before it has ended, I/O retries included - see startNextBatchIfIdle
        pendingBatches.add(new PendingBatch(immutableBatch, () -> handle(immutableBatch, firstEvent, lastEvent, policyRetriesPerformed, attemptsStarted)));
        startNextBatchIfIdle();
    }

    /**
     * Take every event out of {@link #eventQueue}. The caller subtracts them from {@link #queueSize}
     *
     * @return the events taken, in the order they were collected
     */
    // Package-private for BatchedPersistedEventSubscriberDemandTest, which adds an event right after this
    List<PersistedEvent> takeCollectedEvents() {
        // The count is below 0 for a moment when an event is taken before hookOnNext has counted it
        var events = new ArrayList<PersistedEvent>(Math.max(0, queueSize.get()));
        for (var event = eventQueue.poll(); event != null; event = eventQueue.poll()) {
            events.add(event);
        }
        return events;
    }

    private void handle(List<PersistedEvent> immutableBatch,
                        PersistedEvent firstEvent,
                        PersistedEvent lastEvent,
                        AtomicInteger policyRetriesPerformed,
                        AtomicInteger attemptsStarted) {
        // Process the batch in a unit of work
        Mono.fromCallable(() -> {
                if (attemptsStarted.getAndIncrement() > 0 && isStopped()) {
                    // An I/O retry must not outlive the subscriber - it would handle the batch after the stop
                    throw new SubscriptionStoppedDuringRetryException(null);
                }
                // Acquire the sequential processing lock to ensure batches are processed in order
                batchProcessingSequenceLock.lock();
                try {
                    if (resumePointHeld) {
                        // A batch collected before an earlier batch stopped the subscriber - left for the restarted subscription,
                        // and not acknowledged. Only if the event store does not honour the acknowledgement does the hold move
                        // down to a gap fill in it (see holdResumePointBelow)
                        if (!acknowledgement.isHonoured()) {
                            holdResumePointAt(firstEvent);
                        }
                        log.debug("[{}-{}] Ignoring batch of {} events (global event order: [#{} - #{}]) - the subscriber has stopped (stopped by the {} SubscriptionErrorPolicy: {})",
                                  eventStoreSubscription.subscriberId(),
                                  eventStoreSubscription.aggregateType(),
                                  immutableBatch.size(),
                                  firstEvent.globalEventOrder(),
                                  lastEvent.globalEventOrder(),
                                  subscriptionErrorPolicy.mode(),
                                  stoppedByErrorPolicy);
                        return 0;
                    }
                    log.trace("[{}-{}] Forwarding batch of {} events (global event order: [#{} - #{}]) to EventHandler",
                              eventStoreSubscription.subscriberId(),
                              eventStoreSubscription.aggregateType(),
                              immutableBatch.size(),
                              firstEvent.globalEventOrder(),
                              lastEvent.globalEventOrder());

                    return SubscriptionErrorPolicyRetries.callRetryingPerPolicy(
                            () -> eventStore.getUnitOfWorkFactory()
                                            .withUnitOfWork(unitOfWork -> {
                                                var requestSize = eventHandler.handleBatch(immutableBatch);
                                                // In the unit of work that handled it: the gaps of the gap fills in the batch are
                                                // resolved atomically with it, and stay open if this unit of work rolls back
                                                acknowledgement.acknowledge(immutableBatch);
                                                return requestSize;
                                            }),
                            subscriptionErrorPolicy,
                            forwardToEventHandlerRetryBackoffSpec,
                            policyRetriesPerformed,
                            this::isStopped,
                            (retryNumber, backoff, failure) -> log.warn("[{}-{}] Handling batch of {} events (global event order: [#{} - #{}]) failed - performing retry {} of {} in {} ms ({} SubscriptionErrorPolicy): {}",
                                                                        eventStoreSubscription.subscriberId(),
                                                                        eventStoreSubscription.aggregateType(),
                                                                        immutableBatch.size(),
                                                                        firstEvent.globalEventOrder(),
                                                                        lastEvent.globalEventOrder(),
                                                                        retryNumber,
                                                                        subscriptionErrorPolicy.maxRetries(),
                                                                        backoff.toMillis(),
                                                                        subscriptionErrorPolicy.mode(),
                                                                        Exceptions.getRootCause(failure).toString()));
                } finally {
                    batchProcessingSequenceLock.unlock();
                }
            })
            .subscribeOn(batchHandlerScheduler)
            .retryWhen(forwardToEventHandlerRetryBackoffSpec
                               .doBeforeRetry(retrySignal -> {
                                   log.trace("[{}-{}] Ready to perform {} attempt retry of batch processing (last event: #{})",
                                             eventStoreSubscription.subscriberId(),
                                             eventStoreSubscription.aggregateType(),
                                             retrySignal.totalRetries() + 1,
                                             lastEvent.globalEventOrder());
                               })
                               .doAfterRetry(retrySignal -> {
                                   log.debug("[{}-{}] {} {} retry of batch processing (last event: #{})",
                                             eventStoreSubscription.subscriberId(),
                                             eventStoreSubscription.aggregateType(),
                                             retrySignal.failure() != null ? "Failed" : "Succeeded",
                                             retrySignal.totalRetries(),
                                             lastEvent.globalEventOrder());
                               }))
            .doFinally(signalType -> {
                // Runs after the error consumer below, so a STOP (or a stop mid-retry) has already been recorded when the batch fails
                try {
                    synchronized (resumePointLock) {
                        if (resumePointHeld) {
                            return;
                        }
                        // Update the resume point to after the last event in the batch - advance (not set),
                        // since gap-filled batches can complete out of order and must not rewind it
                        resumePoint.advanceResumeFromAndIncluding(lastEvent.globalEventOrder().increment());
                    }
                } finally {
                    batchHandlingEnded();
                }
            })
            .subscribe(requestSize -> {
                           if (resumePointHeld) {
                               // The subscriber has stopped: it handles no further events, so it requests none
                               return;
                           }
                           noLongerOutstanding(immutableBatch);
                           movedPast(lastEvent);
                           requestUpToMaxOutstanding(requestSize, lastEvent);
                       },
                       error -> {
                           // Handle errors for the entire batch
                           var failure = SubscriptionErrorPolicyRetries.unwrapRetryExhausted(error);
                           if (isStopped() || failure instanceof RejectedExecutionException) {
                               // Not a verdict on the batch - the subscriber was stopped under it (see SubscriptionStoppedDuringRetryException,
                               // which is only ever thrown once isStopped() is true), or its batchHandlerScheduler was shut down and rejected
                               // the batch (an I/O retry of the final batch after completion). Either way it is left for the restarted subscription
                               stoppedWhileHandling(firstEvent, lastEvent, failure);
                               return;
                           }
                           boolean handedOff;
                           try {
                               handedOff = handedOffToEventHandler(immutableBatch, failure);
                           } catch (RuntimeException handOffIOFailure) {
                               // The hand-off failed with an I/O error: whatever the policy, the batch is not skipped -
                               // stop at it, resumed as by a stopping policy, and hand the whole batch on again
                               eventStore.getEventStoreSubscriptionObserver().handleEventBatchFailed(immutableBatch,
                                                                                                     eventHandler,
                                                                                                     failure,
                                                                                                     eventStoreSubscription);
                               stopAt(firstEvent, handOffIOFailure, SubscriptionErrorPolicy.stop().withAutoResume(subscriptionErrorPolicy.autoResume()));
                               return;
                           }
                           if (handedOff) {
                               // Taken over by the event handler - done with here
                               acknowledgeGivenUp(immutableBatch);
                               noLongerOutstanding(immutableBatch);
                               movedPast(lastEvent);
                               requestUpToMaxOutstanding(immutableBatch.size(), lastEvent);
                               return;
                           }
                           eventStore.getEventStoreSubscriptionObserver().handleEventBatchFailed(immutableBatch,
                                                                                                 eventHandler,
                                                                                                 failure,
                                                                                                 eventStoreSubscription);
                           var cause = failure.getCause() != null ? failure.getCause() : failure;
                           if (subscriptionErrorPolicy.stopsOnError() && !skippingAfterAutoResumes(firstEvent, lastEvent, cause)) {
                               // Not acknowledged: the restarted subscription resumes at the batch
                               stopAt(firstEvent, cause, subscriptionErrorPolicy);
                           } else {
                               // Skipped - done with
                               acknowledgeGivenUp(immutableBatch);
                               noLongerOutstanding(immutableBatch);
                               movedPast(lastEvent);
                               // Requests 1 event itself, unless it is a custom one that requests another number
                               onErrorHandler.accept(lastEvent, failure.getCause());
                               // The rest of what the batch held: an event handler that returns the size of the batch it was
                               // given never wins lost demand back. Nothing if the error handler stopped the subscriber
                               if (immutableBatch.size() > 1 && !isStopped()) {
                                   requestUpToMaxOutstanding(immutableBatch.size() - 1, lastEvent);
                               }
                           }
                       });
    }

    /**
     * Start the next pending batch unless a batch is being handled - one batch at a time, in the order collected.<br>
     * The I/O retry ({@code forwardToEventHandlerRetryBackoffSpec}) waits out its backoff on a timer and frees the
     * {@link #batchHandlerScheduler} meanwhile, so batches handed to that scheduler straight away were handled while an
     * earlier one waited for its retry: out of order, and each advanced the resume point past the batch still owed - a
     * resume point saved then (the manager's periodic save, a fenced-lock release) skipped that batch for whoever resumed
     * from it. Nothing waits here: the batch's {@code doFinally} starts the next one ({@link #batchHandlingEnded()}), and
     * the scheduler thread is never blocked - it is the thread the retry itself needs
     */
    private void startNextBatchIfIdle() {
        while (batchInFlight.compareAndSet(false, true)) {
            var next = pendingBatches.poll();
            if (next != null) {
                next.start().run();
                return;
            }
            batchInFlight.set(false);
            // Re-checked after releasing: a batch added meanwhile by a thread that found batchInFlight set is started by the loop
            if (pendingBatches.isEmpty()) {
                // A partial batch that became due while a batch was being handled was left for now
                processPartialBatchIfDue();
                disposeHandlerSchedulerIfIdle();
                return;
            }
        }
    }

    private void batchHandlingEnded() {
        batchInFlight.set(false);
        startNextBatchIfIdle();
    }

    /**
     * After completion: dispose the {@link #batchHandlerScheduler} once no batch is pending or being handled. Pending is
     * checked before in-flight - a batch is marked in flight before it is taken from the pending ones
     */
    private void disposeHandlerSchedulerIfIdle() {
        if (disposeHandlerSchedulerWhenIdle && pendingBatches.isEmpty() && !batchInFlight.get() && handlerSchedulerDisposed.compareAndSet(false, true)) {
            batchHandlerScheduler.disposeGracefully().subscribe();
        }
    }

    /**
     * @return the events still collected for a batch plus those of the batches waiting for the batch before them - taken
     * out of the pending ones, so they are never started
     */
    private List<PersistedEvent> unstartedEvents() {
        var events = new ArrayList<>(eventQueue);
        PendingBatch pending;
        while ((pending = pendingBatches.poll()) != null) {
            events.addAll(pending.events());
        }
        return events;
    }

    /**
     * Offer the failed batch to {@link BatchedPersistedEventHandler#handOffFailedBatch(List, Throwable, SubscriptionErrorPolicy)},
     * with this subscriber's policy, before the
     * {@link SubscriptionErrorPolicy} gives up on it. Runs before the {@code doFinally} that advances the resume point, so
     * the resume point only moves past the batch once the handler has taken it over
     *
     * @return true if the handler took the batch over
     * @throws RuntimeException the hand-off's failure, when it is an I/O failure ({@link IOExceptionUtil#isIOException(Throwable)}):
     *                          the subscriber then stops at the batch instead of letting the policy give up on it
     */
    // Package-private for BatchedPersistedEventSubscriberHandOffTest
    boolean handedOffToEventHandler(List<PersistedEvent> batch, Throwable failure) {
        try {
            if (eventHandler.handOffFailedBatch(batch, failure, subscriptionErrorPolicy)) {
                log.debug("[{}-{}] The {} event handler took over the failed batch [#{} - #{}] - the {} SubscriptionErrorPolicy does not give up on it",
                          eventStoreSubscription.subscriberId(),
                          eventStoreSubscription.aggregateType(),
                          eventHandler,
                          batch.getFirst().globalEventOrder(),
                          batch.getLast().globalEventOrder(),
                          subscriptionErrorPolicy.mode());
                return true;
            }
        } catch (RuntimeException handOffFailure) {
            if (IOExceptionUtil.isIOException(handOffFailure)) {
                throw handOffFailure;
            }
            failure.addSuppressed(handOffFailure);
            log.warn(msg("[{}-{}] The event handler failed to take over the failed batch [#{} - #{}] - the {} SubscriptionErrorPolicy applies",
                         eventStoreSubscription.subscriberId(),
                         eventStoreSubscription.aggregateType(),
                         batch.getFirst().globalEventOrder(),
                         batch.getLast().globalEventOrder(),
                         subscriptionErrorPolicy.mode()), handOffFailure);
        }
        return false;
    }

    /**
     * Acknowledge a batch the {@link SubscriptionErrorPolicy} skipped - outside any unit of work: the one that handled it
     * rolled back. A failure only leaves the gaps of gap fills in it open, which delivers those events again to a later
     * subscription, so it is logged rather than stopping the subscriber.
     */
    private void acknowledgeGivenUp(List<PersistedEvent> batch) {
        try {
            acknowledgement.acknowledge(batch);
        } catch (RuntimeException acknowledgementFailure) {
            log.warn(msg("[{}-{}] Could not acknowledge the skipped batch [#{} - #{}] - the gaps of gap fills in it stay open, and a later subscription is handed those events again",
                         eventStoreSubscription.subscriberId(),
                         eventStoreSubscription.aggregateType(),
                         batch.getFirst().globalEventOrder(),
                         batch.getLast().globalEventOrder()), acknowledgementFailure);
        }
    }

    /**
     * Tell the {@link SubscriptionAutoResumer} the subscriber is done with the batch ending at <code>lastEvent</code> - a
     * resumed subscription has recovered once it gets past the event it stopped at
     */
    private void movedPast(PersistedEvent lastEvent) {
        if (autoResumer != null) {
            autoResumer.movedPast(lastEvent.globalEventOrder());
        }
    }

    private GlobalEventOrder currentResumePoint() {
        synchronized (resumePointLock) {
            return resumePoint.getResumeFromAndIncluding();
        }
    }

    /**
     * @return true if a failed batch made this subscriber stop, as {@link SubscriptionErrorPolicy.Mode#STOP} prescribes.
     * A stopped subscriber handles no further events; the subscription must be started again to continue
     */
    public boolean isStoppedByErrorPolicy() {
        return stoppedByErrorPolicy;
    }

    /**
     * {@link SubscriptionErrorPolicy.Mode#STOP}: keep the resume point at the first event of the failed batch and stop
     * handling events. See {@code PersistedEventSubscriber#stopAt} - the same reasoning applies, per batch.
     *
     * @param stoppingPolicy the stopping policy the subscription is resumed by: the subscriber's own, or - when an I/O
     *                       failure of the hand-off stops a skipping policy - {@link SubscriptionErrorPolicy#stop()} with
     *                       its auto-resume
     */
    private void stopAt(PersistedEvent firstEventOfFailedBatch, Throwable cause, SubscriptionErrorPolicy stoppingPolicy) {
        // Set before the resume point is held, so the observer below already sees isStoppedByErrorPolicy() == true
        stoppedByErrorPolicy = true;
        var resumeFrom = holdResumePointAt(firstEventOfFailedBatch);
        cancelScheduledProcessing();
        var reason = stoppingPolicy == subscriptionErrorPolicy
                     ? "the SubscriptionErrorPolicy is " + subscriptionErrorPolicy.mode()
                     : "handing the failed batch off failed with an I/O failure, so the batch is redelivered instead of skipped (the SubscriptionErrorPolicy is " +
                       subscriptionErrorPolicy.mode() + ")";
        log.error(msg("[{}-{}] Stopping the subscription because handling the batch starting at #{} failed and {}. " +
                              "The resume point stays at #{}, so no event is skipped: no further events are handled until the subscription is resumed " +
                              "(automatically, unless the policy's auto-resume is disabled, or by EventStoreSubscription#resumeIfStoppedByErrorPolicy or the admin API) " +
                              "or started again (restart, resetFrom or unsubscribe/subscribe), " +
                              "and it then continues at this batch",
                      eventStoreSubscription.subscriberId(),
                      eventStoreSubscription.aggregateType(),
                      firstEventOfFailedBatch.globalEventOrder(),
                      reason,
                      resumeFrom), cause);
        try {
            eventStore.getEventStoreSubscriptionObserver().subscriptionStoppedByErrorPolicy(firstEventOfFailedBatch.globalEventOrder(), cause, eventStoreSubscription);
        } catch (RuntimeException observerFailure) {
            log.warn(msg("[{}-{}] EventStoreSubscriptionObserver#subscriptionStoppedByErrorPolicy failed",
                         eventStoreSubscription.subscriberId(),
                         eventStoreSubscription.aggregateType()), observerFailure);
        }
        Schedulers.boundedElastic().schedule(this::dispose);
        if (autoResumer != null) {
            autoResumer.stoppedAt(firstEventOfFailedBatch.globalEventOrder(), stoppingPolicy);
        }
    }

    /**
     * A stopping {@link SubscriptionErrorPolicy} gave up on the batch starting at <code>firstEvent</code>: skip the batch
     * instead of stopping if the subscription has already been resumed {@link SubscriptionErrorPolicy.AutoResume#maxAttempts()}
     * times at it
     *
     * @return true if the batch is to be skipped
     */
    private boolean skippingAfterAutoResumes(PersistedEvent firstEvent, PersistedEvent lastEvent, Throwable cause) {
        if (autoResumer == null || !autoResumer.skipInsteadOfStopping(firstEvent.globalEventOrder(), subscriptionErrorPolicy)) {
            return false;
        }
        var autoResumes = autoResumer.resumesAt(firstEvent.globalEventOrder());
        log.error(msg("[{}-{}] Skipping the batch [#{} - #{}]: handling it failed again after the subscription had been resumed at it {} time(s), the maximum " +
                              "its {} SubscriptionErrorPolicy allows. The resume point moves past the batch and it is not redelivered",
                      eventStoreSubscription.subscriberId(),
                      eventStoreSubscription.aggregateType(),
                      firstEvent.globalEventOrder(),
                      lastEvent.globalEventOrder(),
                      autoResumes,
                      subscriptionErrorPolicy.mode()), cause);
        try {
            eventStore.getEventStoreSubscriptionObserver().subscriptionSkippedEventAfterAutoResumes(firstEvent.globalEventOrder(), autoResumes, cause, eventStoreSubscription);
        } catch (RuntimeException observerFailure) {
            log.warn(msg("[{}-{}] EventStoreSubscriptionObserver#subscriptionSkippedEventAfterAutoResumes failed",
                         eventStoreSubscription.subscriberId(),
                         eventStoreSubscription.aggregateType()), observerFailure);
        }
        return true;
    }

    /**
     * The subscriber was stopped (disposed) while a batch was being handled or retried: leave the resume point at the
     * batch's first event, so the restarted subscription handles the batch again, instead of skipping it.
     */
    private void stoppedWhileHandling(PersistedEvent firstEvent, PersistedEvent lastEvent, Throwable failure) {
        var resumeFrom = holdResumePointAt(firstEvent);
        log.info("[{}-{}] The subscriber was stopped while handling the batch [#{} - #{}] was being retried or was in progress ({}) - " +
                         "the batch is not skipped: the resume point stays at #{} and the batch is handled again when the subscription is started again",
                 eventStoreSubscription.subscriberId(),
                 eventStoreSubscription.aggregateType(),
                 firstEvent.globalEventOrder(),
                 lastEvent.globalEventOrder(),
                 Exceptions.getRootCause(failure).toString(),
                 resumeFrom);
    }

    /**
     * Keep the resume point at the first event of a batch and stop later batches from advancing it. See
     * {@code PersistedEventSubscriber#holdResumePointAt} - the same reasoning applies, per batch.
     *
     * @return the resume point after holding it
     */
    private GlobalEventOrder holdResumePointAt(PersistedEvent firstEventOfBatch) {
        synchronized (resumePointLock) {
            resumePointHeld = true;
            if (resumePoint.getResumeFromAndIncluding().longValue() > firstEventOfBatch.globalEventOrder().longValue()) {
                resumePoint.setResumeFromAndIncluding(firstEventOfBatch.globalEventOrder());
            }
            return resumePoint.getResumeFromAndIncluding();
        }
    }

    /**
     * Events this subscriber was handed but will never handle - collected for a batch when it is stopped. One of them
     * below the resume point is a gap fill: the resume point had moved past it (gap fills are delivered after higher
     * events), and an event store that does not honour the {@link SubscriberAcknowledgement} resolved its gap once it
     * handed the event on, so a restarted subscription resuming where this one got to would never see it. Then the resume
     * point is held at the lowest of them, as for a batch the stop interrupted - redelivering what lies between is
     * at-least-once. Events at or above the resume point are read again anyway; for them nothing changes. An event store
     * that honours the acknowledgement keeps the gap of such a fill open instead, so nothing is held then.
     */
    private void holdResumePointBelow(List<PersistedEvent> unhandledEvents) {
        if (unhandledEvents.isEmpty() || acknowledgement.isHonoured()) {
            // Honoured: the event store resolves a gap fill's gap only once it was acknowledged, so the gap of one never
            // handled here stays open and the restarted subscription is handed it again
            return;
        }
        var lowest = unhandledEvents.stream().min(Comparator.comparing(PersistedEvent::globalEventOrder)).get();
        synchronized (resumePointLock) {
            if (resumePoint.getResumeFromAndIncluding().longValue() <= lowest.globalEventOrder().longValue()) {
                return;
            }
            var resumeFrom = holdResumePointAt(lowest);
            log.info("[{}-{}] The subscriber was stopped with {} event(s) collected for its next batch, among them #{} below its resume point (a gap fill) - " +
                             "the resume point stays at #{}, so the restarted subscription handles it",
                     eventStoreSubscription.subscriberId(),
                     eventStoreSubscription.aggregateType(),
                     unhandledEvents.size(),
                     lowest.globalEventOrder(),
                     resumeFrom);
        }
    }
}