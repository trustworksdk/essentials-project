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
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.GlobalEventOrder;
import dk.trustworks.essentials.components.foundation.types.*;
import dk.trustworks.essentials.shared.time.StopWatch;
import reactor.util.retry.RetryBackoffSpec;

import java.time.Duration;
import java.util.Optional;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.*;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * Represents a non-exclusive batched asynchronous subscription to an event store.
 * This subscription fetches events in batches, processes them asynchronously, and
 * maintains its resume point for durability and recovery. It allows for fine-grained
 * control of fetching strategy, batch size, latency, and error handling.
 * <p>
 * This class is typically used for subscriptions that do not require exclusive
 * locking but instead rely on durability and asynchronous batch processing for
 * achieving scalability and resilience.
 */
public class NonExclusiveBatchedAsynchronousSubscription extends AbstractEventStoreSubscription {
    private final DurableSubscriptionRepository durableSubscriptionRepository;
    private final GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder;
    private final int maxBatchSize;
    private final Duration maxLatency;
    private final BatchedPersistedEventHandler eventHandler;
    private SubscriptionResumePoint resumePoint;
    private volatile BatchedPersistedEventSubscriber subscription;
    private final EventStoreSubscriptionManagerSettings eventStoreSubscriptionManagerSettings;

    /**
     * @param context        the arguments shared by every subscription — see {@link EventStoreSubscriptionContext#builder()}
     * @param durableContext the resume-point arguments shared by the asynchronous subscriptions
     * @param maxBatchSize   the maximum number of events delivered in one batch. Must be greater than 0
     * @param maxLatency     how long to wait for a batch to fill, counted from its first event, before delivering a partial one.
     *                       While another batch is being handled a partial batch waits until that one ends
     * @param eventHandler   the handler invoked for each batch of persisted events
     */
    public NonExclusiveBatchedAsynchronousSubscription(EventStoreSubscriptionContext context,
                                                       DurableSubscriptionContext durableContext,
                                                       int maxBatchSize,
                                                       Duration maxLatency,
                                                       BatchedPersistedEventHandler eventHandler) {
        super(context);
        requireNonNull(durableContext, "No durableContext provided");
        this.durableSubscriptionRepository = durableContext.durableSubscriptionRepository();
        this.onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder = durableContext.resolveOnFirstSubscriptionGlobalOrder(context.aggregateType());
        this.eventStoreSubscriptionManagerSettings = durableContext.eventStoreSubscriptionManagerSettings();
        requireTrue(maxBatchSize > 0, "maxBatchSize must be greater than 0");
        this.maxBatchSize = maxBatchSize;
        this.maxLatency = requireNonNull(maxLatency, "No maxLatency provided");
        this.eventHandler = requireNonNull(eventHandler, "No eventHandler provided");
    }

    /**
     * Synchronized with {@link #stop()} and {@link #resumeIfStoppedByErrorPolicy()}: a resume (stop + start) racing a stop
     * of the subscription must not start it again after the stop
     */
    @Override
    public synchronized void start() {
        if (!started) {
            started = true;
            try {
                subscribeFromResumePoint();
            } catch (RuntimeException e) {
                // Not started: marked started with nothing polling, it would skip every later start, and its stop would find
                // no resume point to save
                started = false;
                if (subscription != null) {
                    subscription.dispose();
                }
                subscription = null;
                resumePoint = null;
                throw e;
            }
        } else {
            log.debug("[{}-{}] Subscription was already started",
                    subscriberId,
                    aggregateType);
        }
    }

    private void subscribeFromResumePoint() {
        log.info("[{}-{}] Looking up subscription resumePoint",
                subscriberId,
                aggregateType);
        var resolveResumePointTiming = StopWatch.start("resolveResumePoint (" + subscriberId + ", " + aggregateType + ")");
        resumePoint = durableSubscriptionRepository.getOrCreateResumePoint(subscriberId,
                aggregateType,
                onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder);
        log.info("[{}-{}] Starting subscription from globalEventOrder: {}",
                subscriberId,
                aggregateType,
                resumePoint.getResumeFromAndIncluding());
        eventStoreSubscriptionObserver.resolveResumePoint(resumePoint,
                onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                NonExclusiveBatchedAsynchronousSubscription.this,
                resolveResumePointTiming.stop().getDuration());

        // The subscriber reports what it handled, and the event store resolves a gap fill's gap only then
        var acknowledgement = SubscriberAcknowledgement.create();
        subscription = BatchedPersistedEventSubscriber.builder()
                                                      .setEventHandler(eventHandler)
                                                      .setEventStoreSubscription(this)
                                                      .setOnErrorHandler(this::onErrorHandlingEvent)
                                                      .setEventStorePollingBatchSize(eventStoreSubscriptionManagerSettings.eventStorePollingBatchSize())
                                                      .setEventStore(eventStore)
                                                      .setMaxBatchSize(maxBatchSize)
                                                      .setMaxLatency(maxLatency)
                                                      .setSubscriptionErrorPolicy(eventStoreSubscriptionManagerSettings.subscriptionErrorPolicyFor(eventHandler))
                                                      .setSubscriberAcknowledgement(acknowledgement)
                                                      .setAutoResumer(autoResumer)
                                                      .build();
        eventStore.pollEvents(aggregateType,
                        resumePoint.getResumeFromAndIncluding(),
                        Optional.of(eventStoreSubscriptionManagerSettings.eventStorePollingBatchSize()),
                        Optional.of(eventStoreSubscriptionManagerSettings.eventStorePollingInterval()),
                        onlyIncludeEventsForTenant(),
                        Optional.of(subscriberId),
                        Optional.of(eventStorePollingOptimizerFactory),
                        acknowledgement)
                .limitRate(eventStoreSubscriptionManagerSettings.eventStorePollingBatchSize())
                .subscribe(subscription);
    }

    @Override
    public void request(long n) {
        if (!started) {
            log.warn("[{}-{}] Cannot request {} event(s) as the subscriber isn't active",
                    subscriberId,
                    aggregateType,
                    n);
            return;
        }
        log.trace("[{}-{}] Requesting {} event(s)",
                subscriberId,
                aggregateType,
                n);
        eventStoreSubscriptionObserver.requestingEvents(n, this);
        subscription.requestEvents(n);
    }

    /**
     * The error handler called for any non-retryable Exceptions (as specified by the {@link RetryBackoffSpec})<br>
     * <b>Note: Default behaviour needs to at least request one more event</b><br>
     * Similar to:
     * <pre>{@code
     * void onErrorHandlingEvent(PersistedEvent e, Throwable cause) {
     *      log.error(msg("[{}-{}] (#{}) Skipping {} event because of error",
     *                      subscriberId,
     *                      aggregateType,
     *                      e.globalEventOrder(),
     *                      e.event().getEventTypeOrName().getValue()), cause);
     *      log.trace("[{}-{}] (#{}) Requesting 1 event from the EventStore",
     *                  subscriberId(),
     *                  aggregateType(),
     *                  e.globalEventOrder()
     *                  );
     *      eventStoreSubscription.request(1);
     * }
     * }</pre>
     *
     * @param e     the event that failed
     * @param cause the cause of the failure
     */
    /**
     * Error handler for batched event processing
     */
    @Override
    protected void onErrorHandlingEvent(PersistedEvent e, Throwable cause) {
        super.onErrorHandlingEvent(e, cause);
        log.trace("[{}-{}] (#{}) Requesting 1 event from the EventStore",
                subscriberId(),
                aggregateType(),
                e.globalEventOrder()
        );
        request(1);
    }

    @Override
    public synchronized void stop() {
        // Also when not started: a resume must never start the subscription after it was stopped
        autoResumer.subscriptionStopped();
        stopSubscriber();
    }

    /**
     * Stop without telling the {@link SubscriptionAutoResumer} - for a resume, which is still awaiting recovery from the stop
     */
    private void stopSubscriber() {
        if (started) {
            log.info("[{}-{}] Stopping subscription",
                    subscriberId,
                    aggregateType);
            try {
                log.debug("[{}-{}] Stopping subscription flux",
                        subscriberId,
                        aggregateType);
                subscription.dispose();
            } catch (Exception e) {
                log.error(msg("[{}-{}] Failed to dispose subscription flux",
                        subscriberId,
                        aggregateType), e);
            }
            try {
                // Allow the reactive components to complete
                if (!isShutdownCleanupAbandoned()) {
                    Thread.sleep(500);
                }
            } catch (InterruptedException e) {
                // Ignore
                Thread.currentThread().interrupt();
            }
            persistResumePointUntilSettled(durableSubscriptionRepository, resumePoint);
            started = false;
            log.info("[{}-{}] Stopped subscription",
                    subscriberId,
                    aggregateType);
        }
    }


    @Override
    public boolean isExclusive() {
        return false;
    }

    @Override
    public boolean isInTransaction() {
        return false;
    }

    @Override
    public synchronized void resetFrom(GlobalEventOrder subscribeFromAndIncludingGlobalOrder, Consumer<GlobalEventOrder> resetProcessor) {
        requireNonNull(subscribeFromAndIncludingGlobalOrder, "subscribeFromAndIncludingGlobalOrder must not be null");
        requireNonNull(resetProcessor, "resetProcessor must not be null");
        // The resume point moves, so the count of resumes at the event the subscription stopped at no longer applies
        autoResumer.reset();

        eventStoreSubscriptionObserver.resettingFrom(subscribeFromAndIncludingGlobalOrder, this);
        if (started) {
            log.info("[{}-{}] Resetting resume point and re-starts the subscriber from and including globalOrder {}",
                    subscriberId,
                    aggregateType,
                    subscribeFromAndIncludingGlobalOrder);
            stop();
            overrideResumePoint(subscribeFromAndIncludingGlobalOrder);
            resetProcessor.accept(subscribeFromAndIncludingGlobalOrder);
            start();
        } else {
            overrideResumePoint(subscribeFromAndIncludingGlobalOrder);
            resetProcessor.accept(subscribeFromAndIncludingGlobalOrder);
        }
    }

    private void overrideResumePoint(GlobalEventOrder subscribeFromAndIncludingGlobalOrder) {
        requireNonNull(subscribeFromAndIncludingGlobalOrder, "No subscribeFromAndIncludingGlobalOrder value provided");
        // Override resume point
        log.info("[{}-{}] Overriding resume point to start from-and-including-globalOrder {}",
                subscriberId,
                aggregateType,
                subscribeFromAndIncludingGlobalOrder);
        resumePoint.setResumeFromAndIncluding(subscribeFromAndIncludingGlobalOrder);
        durableSubscriptionRepository.saveResumePoint(resumePoint);
        // The resume point moved deliberately: a middle of a wide gap awaited below it must not be delivered after the reset
        eventStore.forgetGapMiddlesAwaitedInMemory(subscriberId, aggregateType);
        try {
            eventHandler.onResetFrom(this, subscribeFromAndIncludingGlobalOrder);
        } catch (Exception e) {
            log.info(msg("[{}-{}] Failed to reset eventHandler '{}' to use start from-and-including-globalOrder {}",
                            subscriberId,
                            aggregateType,
                            eventHandler,
                            subscribeFromAndIncludingGlobalOrder),
                    e);
        }
    }

    @Override
    public Optional<SubscriptionResumePoint> currentResumePoint() {
        return Optional.ofNullable(resumePoint);
    }

    /**
     * @return true if the {@link SubscriptionErrorPolicy} stopped the current subscriber - see {@link EventStoreSubscription#isStoppedByErrorPolicy()}
     */
    @Override
    public boolean isStoppedByErrorPolicy() {
        var subscriber = subscription;
        return subscriber != null && subscriber.isStoppedByErrorPolicy();
    }

    /**
     * Stops and starts this subscription, as {@link #resetFrom(GlobalEventOrder, Consumer)} does but without moving the
     * resume point: {@link #stop()} saves the resume point the {@link SubscriptionErrorPolicy} held at the first event of the
     * failed batch, and {@link #start()} subscribes a new subscriber from it. Synchronized so two concurrent resumes do not
     * stop each other's restarted subscriber. See {@link EventStoreSubscription#resumeIfStoppedByErrorPolicy()}
     */
    @Override
    public synchronized boolean resumeIfStoppedByErrorPolicy() {
        if (!started || !isStoppedByErrorPolicy()) {
            log.debug("[{}-{}] Not resuming - the subscription is not stopped by its SubscriptionErrorPolicy (started: {})",
                      subscriberId,
                      aggregateType,
                      started);
            return false;
        }
        log.info("[{}-{}] Resuming the subscription stopped by its SubscriptionErrorPolicy from and including globalOrder {}",
                 subscriberId,
                 aggregateType,
                 resumePoint.getResumeFromAndIncluding());
        // Not stop(): the resumed subscription has yet to get past the failed event
        autoResumer.cancel();
        stopSubscriber();
        start();
        return true;
    }

    @Override
    public boolean isActive() {
        return started;
    }
}
