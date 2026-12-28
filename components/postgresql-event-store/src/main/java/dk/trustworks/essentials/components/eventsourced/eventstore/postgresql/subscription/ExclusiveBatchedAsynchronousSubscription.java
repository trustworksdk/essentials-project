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
import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.types.*;
import dk.trustworks.essentials.shared.time.StopWatch;
import reactor.util.retry.RetryBackoffSpec;

import java.time.Duration;
import java.util.Optional;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.*;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * {@link ExclusiveAsynchronousSubscription} delivering its events in batches: one node at a time, behind the same fenced
 * lock, resume point and {@link SubscriptionErrorPolicy} handling, but each batch is handed to a
 * {@link BatchedPersistedEventHandler} in ONE unit of work - which also advances the resume point - rather than one unit
 * of work per event. Built for {@code EventProcessor}'s batched forward (see {@code EventProcessor#getForwardBatchSize()}):
 * forwarding event by event committed once per event, which bounded a forwarding processor at about 850 events/s
 * (EF-2, {@code docs/design/key-partitioned-event-processing.md} §5, M1 and M4).
 * <p>
 * Kept line for line beside {@link ExclusiveAsynchronousSubscription}: the lock handling is the same, only the handler
 * and the subscriber it builds differ. A change to one belongs in the other.
 */
public class ExclusiveBatchedAsynchronousSubscription extends AbstractEventStoreSubscription implements ExclusiveSubscription {
    private final FencedLockManager fencedLockManager;
    private final DurableSubscriptionRepository durableSubscriptionRepository;
    private final Function<AggregateType, GlobalEventOrder> onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder;
    private final FencedLockAwareSubscriber fencedLockAwareSubscriber;
    private final BatchedPersistedEventHandler eventHandler;
    private final int maxBatchSize;
    private final Duration maxLatency;
    private final LockName lockName;
    private final EventStoreSubscriptionManagerSettings eventStoreSubscriptionManagerSettings;

    private SubscriptionResumePoint resumePoint;
    private volatile BatchedPersistedEventSubscriber subscription;
    /**
     * The lock this instance acquired, while it holds it. {@link #request(long)} asks it, in memory, whether it is still
     * held - see there
     */
    private volatile FencedLock acquiredLock;

    private volatile boolean active;
    /**
     * Serializes the fenced-lock callbacks with {@link #resumeIfStoppedByErrorPolicy()}: a resume racing a lock release
     * would otherwise subscribe a new subscriber after the release disposed the old one - delivering without the lock
     */
    private final Object     subscriberLifecycleLock = new Object();

    /**
     * How long a disposed subscriber is given to complete before the resume point is saved and, where it applies, a new
     * subscriber is subscribed - on a lock release, a resume after an error-policy stop and a reset
     */
    private static final long DISPOSED_SUBSCRIBER_COMPLETION_MILLIS = 500;

    /**
     * @param context                   the arguments shared by every subscription — see {@link EventStoreSubscriptionContext#builder()}
     * @param durableContext            the resume-point arguments shared by the asynchronous subscriptions
     * @param fencedLockManager         the lock manager that decides which node owns this subscription
     * @param fencedLockAwareSubscriber callback notified when this node acquires or loses the subscription's lock
     * @param delivery                  the batch size and latency, and the handler invoked for each batch
     */
    public ExclusiveBatchedAsynchronousSubscription(EventStoreSubscriptionContext context,
                                                    DurableSubscriptionContext durableContext,
                                                    FencedLockManager fencedLockManager,
                                                    FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                    BatchedDelivery delivery) {
        super(context);
        requireNonNull(durableContext, "No durableContext provided");
        this.fencedLockManager = requireNonNull(fencedLockManager, "No fencedLockManager provided");
        this.durableSubscriptionRepository = durableContext.durableSubscriptionRepository();
        this.onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder = durableContext.onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder();
        this.fencedLockAwareSubscriber = requireNonNull(fencedLockAwareSubscriber, "No fencedLockAwareSubscriber provided");
        requireNonNull(delivery, "No delivery provided");
        this.eventHandler = delivery.eventHandler();
        this.maxBatchSize = delivery.maxBatchSize();
        this.maxLatency = delivery.maxLatency();
        this.eventStoreSubscriptionManagerSettings = durableContext.eventStoreSubscriptionManagerSettings();
        this.lockName = EventStoreSubscriptionManager.exclusiveSubscriptionLockName(context.subscriberId(), context.aggregateType());
    }

    @Override
    public void start() {
        if (started) {
            log.debug("[{}-{}] Subscription was already started",
                    subscriberId,
                    aggregateType);
            return;
        }
        if (!fencedLockManager.isStarted()) {
            // resetFrom() does stop()/start() around the reset, so a concurrent shutdown of the subscription manager
            // (which stops the lock manager) can land in between. Leaving started == false means a later manager
            // start() genuinely restarts this subscription instead of finding it "already started" and skipping it,
            // which would leave the subscription permanently dead
            log.info("[{}-{}] Not starting subscriber - the FencedLockManager isn't started",
                    subscriberId,
                    aggregateType);
            return;
        }

        started = true;
        log.info("[{}-{}] Started subscriber",
                subscriberId,
                aggregateType);

        fencedLockManager.acquireLockAsync(lockName,
                LockCallback.builder()
                        .onLockAcquired(this::onLockAcquired)
                        .onLockReleased(this::onLockReleased)
                        .build());
    }

    private void onLockAcquired(FencedLock fencedLock) {
        synchronized (subscriberLifecycleLock) {
            // During a shutdown the lock manager can release the lock, and call lockReleased, before this callback runs (see
            // LockCallback): a subscriber subscribed now would deliver events without the lock, after stop()
            if (!started || !fencedLock.isLocked()) {
                log.info("[{}-{}] FencedLock '{}' was released, or the subscription stopped, before lockAcquired ran - not subscribing",
                         subscriberId,
                         aggregateType,
                         lockName);
                return;
            }
            subscribeOnLockAcquired(fencedLock);
        }
    }

    private void subscribeOnLockAcquired(FencedLock fencedLock) {
        log.info("[{}-{}] 🎉 Acquired lock. Looking up subscription resumePoint",
                subscriberId,
                aggregateType);
        active = true;
        acquiredLock = fencedLock;
        eventStoreSubscriptionObserver.lockAcquired(fencedLock, ExclusiveBatchedAsynchronousSubscription.this);


        var resolveResumePointTiming = StopWatch.start("resolveResumePoint (" + subscriberId + ", " + aggregateType + ")");
        resumePoint = durableSubscriptionRepository.getOrCreateResumePoint(subscriberId,
                aggregateType,
                onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder);
        fenceResumePointSaves(fencedLock);
        log.info("[{}-{}] Starting subscription from globalEventOrder: {}",
                subscriberId,
                aggregateType,
                resumePoint.getResumeFromAndIncluding());
        eventStoreSubscriptionObserver.resolveResumePoint(resumePoint,
                onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder.apply(aggregateType),
                ExclusiveBatchedAsynchronousSubscription.this,
                resolveResumePointTiming.stop().getDuration());

        try {
            fencedLockAwareSubscriber.onLockAcquired(fencedLock, resumePoint);
        } catch (Exception e) {
            log.error(msg("FencedLockAwareSubscriber#onLockAcquired failed for lock {} and resumePoint {}", fencedLock.getName(), resumePoint), e);
        }

        subscribeFromResumePoint();
    }

    /**
     * Every save of the resume point from now on carries the token of the lock just acquired, so the repository refuses a
     * late save of the previous lock holder once this holder has saved, and refuses this holder's saves once a later holder
     * has - see {@link SubscriptionResumePoint#fencedBy(long)}.<br>
     * First, once per lock acquisition, a stored fence token higher than this lock's token - left by holders from before the
     * lock's row was deleted, whose tokens restart at the initial value - is overwritten with this lock's token, after the
     * repository verified the lock is held with it - see {@link DurableSubscriptionRepository#overwriteHigherStoredFenceToken}
     */
    private void fenceResumePointSaves(FencedLock fencedLock) {
        var fenceToken = fencedLock.getCurrentToken();
        if (fenceToken != null) {
            durableSubscriptionRepository.overwriteHigherStoredFenceToken(subscriberId, aggregateType, fencedLock, fencedLockManager);
            resumePoint.fencedBy(fenceToken);
        } else {
            log.warn("[{}-{}] The acquired lock '{}' has no fence token - the resume point is saved without one",
                     subscriberId,
                     aggregateType,
                     fencedLock.getName());
        }
    }

    /**
     * Subscribe a new {@link BatchedPersistedEventSubscriber} to the event store from {@link #resumePoint}. Called with
     * the fenced lock held, under {@link #subscriberLifecycleLock}
     */
    private void subscribeFromResumePoint() {
        // The subscriber reports what it handled, and the event store resolves a gap fill's gap only then
        var acknowledgement = SubscriberAcknowledgement.create();
        subscription = BatchedPersistedEventSubscriber.builder()
                                                      .setEventHandler(eventHandler)
                                                      .setEventStoreSubscription(ExclusiveBatchedAsynchronousSubscription.this)
                                                      .setOnErrorHandler(ExclusiveBatchedAsynchronousSubscription.this::onErrorHandlingEvent)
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

    private void onLockReleased(FencedLock fencedLock) {
        synchronized (subscriberLifecycleLock) {
            unsubscribeOnLockReleased(fencedLock);
        }
    }

    /**
     * Resumes this subscription without letting go of its fenced lock: the stopped subscriber is disposed, the resume point
     * the {@link SubscriptionErrorPolicy} held at the failed event is saved, and a new subscriber is subscribed from it -
     * the same steps a lock release followed by a re-acquire would take, minus the release, so the subscription cannot flap
     * to another node in between. On an instance that does not hold the lock this returns false: only the lock holder
     * runs (and so can stop) the subscription. See {@link EventStoreSubscription#resumeIfStoppedByErrorPolicy()}
     */
    @Override
    public boolean resumeIfStoppedByErrorPolicy() {
        synchronized (subscriberLifecycleLock) {
            var stoppedSubscriber = subscription;
            if (!started || !active || stoppedSubscriber == null || !stoppedSubscriber.isStoppedByErrorPolicy()) {
                log.debug("[{}-{}] Not resuming - the subscription is not stopped by its SubscriptionErrorPolicy in this instance (started: {}, active (is-lock-acquired): {})",
                          subscriberId,
                          aggregateType,
                          started,
                          active);
                return false;
            }
            log.info("[{}-{}] Resuming the subscription stopped by its SubscriptionErrorPolicy from and including globalOrder {} - keeping the fenced lock",
                     subscriberId,
                     aggregateType,
                     resumePoint.getResumeFromAndIncluding());
            // A resume by hand replaces the pending automatic one, which would otherwise resume the next stop early and count as an attempt
            autoResumer.cancel();
            // Already disposed by the stop itself (asynchronously) - disposing again makes sure it is before we subscribe anew
            stoppedSubscriber.dispose();
            // Allow the reactive components to complete, as on a lock release
            allowTheDisposedSubscriberToComplete();
            persistResumePointUntilSettled(durableSubscriptionRepository, resumePoint);
            subscribeFromResumePoint();
            return true;
        }
    }

    private void unsubscribeOnLockReleased(FencedLock fencedLock) {
        // The subscription moves to the node that acquires the lock - it resumes at the held resume point there
        autoResumer.subscriptionStopped();
        acquiredLock = null;
        if (!active) {
            return;
        }
        log.info("[{}-{}] 🚨 Lock Released. Stopping subscription",
                subscriberId,
                aggregateType);
        try {
            eventStoreSubscriptionObserver.lockReleased(fencedLock, ExclusiveBatchedAsynchronousSubscription.this);
            if (subscription != null) {
                log.debug("[{}-{}] Stopping subscription flux",
                        subscriberId,
                        aggregateType);
                subscription.dispose();
                subscription = null;
            } else {
                log.debug("[{}-{}] Didn't find a subscription flux to dispose",
                        subscriberId,
                        aggregateType);
            }
        } catch (Exception e) {
            log.error(msg("[{}-{}] Failed to dispose subscription flux",
                    subscriberId,
                    aggregateType), e);
        }

        // A fenced-lock hand-over loses the middles of wide gaps awaited in memory: whoever holds the lock next - another
        // node, or this one later, after another node may have delivered them - starts afresh from the saved resume point
        eventStore.forgetGapMiddlesAwaitedInMemory(subscriberId, aggregateType);

        try {
            fencedLockAwareSubscriber.onLockReleased(fencedLock);
        } catch (Exception e) {
            log.error(msg("FencedLockAwareSubscriber#onLockReleased failed for lock {}", fencedLock.getName()), e);
        }

        // Allow the reactive components to complete
        allowTheDisposedSubscriberToComplete();

        // Save resume point to be the next global order event AFTER the one we know we just handled
        persistResumePointUntilSettled(durableSubscriptionRepository, resumePoint);
        active = false;
        log.info("[{}-{}] Stopped subscription",
                subscriberId,
                aggregateType);

    }

    /**
     * Asks the subscriber for {@code n} more events, if this instance still holds the subscription's lock.
     * <p>
     * Whether it does is answered in memory, by the {@link FencedLock} this instance acquired: the lock manager marks it
     * released ({@code markAsReleased}) as soon as it learns the lock is lost, before it calls {@link #onLockReleased}.
     * Asking the lock manager instead ({@link FencedLockManager#isLockedByThisLockManagerInstance(LockName)}) looked
     * the lock up in the database, in a unit of work of its own - and the subscriber requests after every event it
     * handles, so every exclusive subscription paid a transaction per event for it (EF-2,
     * {@code docs/design/key-partitioned-event-processing.md} §5). The database answer was no safer: the lock can be lost the
     * moment after either check, and fencing is the lock token's job, not this guard's.
     */
    @Override
    public void request(long n) {
        if (!started) {
            log.warn("[{}-{}] Cannot request {} event(s) as the subscriber isn't active",
                    subscriberId,
                    aggregateType,
                    n);
            return;
        }
        var lock = acquiredLock;
        if (lock == null || !lock.isLockedByThisLockManagerInstance()) {
            log.warn("[{}-{}] Cannot request {} event(s) as the subscriber hasn't acquired the lock",
                    subscriberId,
                    aggregateType,
                    n);
            return;
        }
        // Read once: onLockReleased nulls the field from the fenced-lock thread while the delivery thread is in here
        var subscriber = subscription;
        if (subscriber == null) {
            log.info("[{}-{}] Cannot request {} event(s) as the subscriber is null - the exclusive subscription is shutting down",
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
        subscriber.requestEvents(n);
    }

    /**
     * The error handler called for any non-retryable Exceptions (as specified by the {@link RetryBackoffSpec})<br><br>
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
    public void stop() {
        autoResumer.subscriptionStopped();
        if (started) {
            fencedLockManager.cancelAsyncLockAcquiring(lockName);
            started = false;
        }
    }


    @Override
    public boolean isExclusive() {
        return true;
    }

    @Override
    public boolean isInTransaction() {
        return false;
    }

    @Override
    public void resetFrom(GlobalEventOrder subscribeFromAndIncludingGlobalOrder, Consumer<GlobalEventOrder> resetProcessor) {
        requireNonNull(subscribeFromAndIncludingGlobalOrder, "subscribeFromAndIncludingGlobalOrder must not be null");
        requireNonNull(resetProcessor, "resetProcessor must not be null");
        // The resume point moves, so the count of resumes at the event the subscription stopped at no longer applies
        autoResumer.reset();

        eventStoreSubscriptionObserver.resettingFrom(subscribeFromAndIncludingGlobalOrder, this);
        if (isStarted() && isActive()) {
            log.info("[{}-{}] Resetting resume point and re-starts the subscriber from and including globalOrder {}",
                    subscriberId,
                    aggregateType,
                    subscribeFromAndIncludingGlobalOrder);
            if (!overrideResumePointWhileHoldingTheLock(subscribeFromAndIncludingGlobalOrder)) {
                log.info("[{}-{}] Cannot reset resume point to fromAndIncluding {} because the underlying lock was lost, or the reset was not saved, before the reset could be applied",
                         subscriberId,
                         aggregateType,
                         subscribeFromAndIncludingGlobalOrder);
                return;
            }
            stop();
            resetProcessor.accept(subscribeFromAndIncludingGlobalOrder);
            start();
        } else {
            log.info("[{}-{}] Cannot reset resume point to fromAndIncluding {} because the underlying lock hasn't been acquired. isStarted: {}, isActive (is-lock-acquired): {}",
                    subscriberId,
                    aggregateType,
                    subscribeFromAndIncludingGlobalOrder,
                    isStarted(),
                    isActive());

        }
    }

    /**
     * Gives a just disposed subscriber {@link #DISPOSED_SUBSCRIBER_COMPLETION_MILLIS} to complete, unless the shutdown
     * cleanup was abandoned. An interrupt ends the wait and is kept on the thread
     */
    private void allowTheDisposedSubscriberToComplete() {
        try {
            if (!isShutdownCleanupAbandoned()) {
                Thread.sleep(DISPOSED_SUBSCRIBER_COMPLETION_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stores the reset while this instance still holds the fenced lock, and only then lets the lock go ({@link #resetFrom}
     * stops the subscription afterwards, which releases it). Saved after the release, as before, another instance could
     * acquire the lock and read the old resume point first - and its first save, carrying its newer lock token, would then
     * overwrite the reset. Saved before, the reset carries this holder's token: it passes the repository's guard, and every
     * later lock holder reads it.<br>
     * The subscriber is disposed first and given the time a lock release gives it to complete, so it does not move the
     * resume point after the reset (a subscriber stopped during a retry holds the resume point at the retried event).<br>
     * All of it - the dispose, the wait for the subscriber to complete, the save and the event handler's {@code onResetFrom} -
     * runs under {@link #subscriberLifecycleLock} with the fenced lock held, on purpose, so a lock-release callback or
     * {@link #resumeIfStoppedByErrorPolicy()} on another thread waits for it:
     * <ul>
     *     <li>Released between the dispose and the save, the lock could be acquired again, here or elsewhere, and a new
     *     subscriber would run from the old resume point while the reset is saved under it.</li>
     *     <li>Released between the save and {@code onResetFrom}, another instance could take the lock over and handle events
     *     from the reset point before this instance's handler has reset - whatever {@code onResetFrom} clears could then
     *     include what the new holder already did. Calling {@code onResetFrom} while holding the lock means no instance
     *     delivers from the reset point until the handler has reset.</li>
     * </ul>
     * The cost is that a lock release arriving meanwhile is handled only after {@code onResetFrom} returns, so a handler's
     * {@code onResetFrom} must not wait for the subscription's lock or for a lock release.
     *
     * @return false if the lock was lost before the reset could be saved, or the repository did not write it (the save failed,
     * or was refused because a newer fenced lock holder has written the resume point) - nothing was reset, and the subscriber
     * goes on from where it was
     */
    private boolean overrideResumePointWhileHoldingTheLock(GlobalEventOrder subscribeFromAndIncludingGlobalOrder) {
        synchronized (subscriberLifecycleLock) {
            if (!active) {
                return false;
            }
            var subscriber = subscription;
            if (subscriber != null) {
                subscriber.dispose();
                subscription = null;
                // Allow the reactive components to complete, as on a lock release
                allowTheDisposedSubscriberToComplete();
            }
            return overrideResumePoint(subscribeFromAndIncludingGlobalOrder);
        }
    }

    /**
     * Called with {@link #subscriberLifecycleLock} held and the subscriber disposed.
     *
     * @return true if the repository wrote the reset; false if it did not - the resume point is then moved back to where it
     * was and a new subscriber is subscribed from it, so neither the event handler nor the stored resume point sees a reset
     */
    private boolean overrideResumePoint(GlobalEventOrder subscribeFromAndIncludingGlobalOrder) {
        requireNonNull(subscribeFromAndIncludingGlobalOrder, "No subscribeFromAndIncludingGlobalOrder value provided");
        // Override resume point
        log.info("[{}-{}] Overriding resume point to start from-and-including-globalOrder {}",
                subscriberId,
                aggregateType,
                subscribeFromAndIncludingGlobalOrder);
        var resumeFromBeforeTheReset = resumePoint.getResumeFromAndIncluding();
        var reset                    = resumePoint.setResumeFromAndIncluding(subscribeFromAndIncludingGlobalOrder).snapshot();
        Exception saveFailure = null;
        try {
            durableSubscriptionRepository.saveResumePoint(resumePoint);
        } catch (Exception e) {
            saveFailure = e;
        }
        // The repository reports a failed or refused save only through the resume point: a refused one is marked superseded,
        // a failed one is logged and left unwritten
        if (!resumePoint.isWritten(reset)) {
            log.warn(msg("[{}-{}] Did not reset the resume point to fromAndIncluding {}: the reset was not saved - it failed, or a newer fenced lock holder has written the resume point. " +
                                 "Nothing was reset; the subscriber goes on from and including globalOrder {}",
                         subscriberId,
                         aggregateType,
                         subscribeFromAndIncludingGlobalOrder,
                         resumeFromBeforeTheReset),
                     saveFailure);
            // A new epoch, so a later save writes this value over a reset the failed save might still have stored
            resumePoint.setResumeFromAndIncluding(resumeFromBeforeTheReset);
            subscribeFromResumePoint();
            return false;
        }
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
        return true;
    }

    @Override
    public Optional<SubscriptionResumePoint> currentResumePoint() {
        if (resumePoint != null && !active) {
            // We've had a lock released, so the resume point is no longer valid - refresh the resume point
            log.trace("[{}-{}] Resume point is no longer valid - refreshing", subscriberId, aggregateType);
            resumePoint = durableSubscriptionRepository.getResumePoint(subscriberId,
                    aggregateType).orElse(null);

        }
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

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public LockName lockName() {
        return lockName;
    }

    /**
     * How an {@link ExclusiveBatchedAsynchronousSubscription} delivers: up to {@code maxBatchSize} events per batch, a
     * partial batch once its first event has waited {@code maxLatency} and no other batch is being handled, each batch to {@code eventHandler} in one unit of work
     */
    public record BatchedDelivery(int maxBatchSize, Duration maxLatency, BatchedPersistedEventHandler eventHandler) {
        public BatchedDelivery {
            requireTrue(maxBatchSize > 0, "maxBatchSize must be greater than 0");
            requireNonNull(maxLatency, "No maxLatency provided");
            requireNonNull(eventHandler, "No eventHandler provided");
        }
    }
}
