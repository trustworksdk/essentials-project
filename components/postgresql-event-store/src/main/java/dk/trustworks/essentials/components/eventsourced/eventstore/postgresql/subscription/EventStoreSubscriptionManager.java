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

import dk.trustworks.essentials.components.distributed.fencedlock.postgresql.PostgresqlFencedLockManager;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EventJSON;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.GlobalEventOrder;
import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inbox;
import dk.trustworks.essentials.components.foundation.messaging.queue.OrderedMessage;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import dk.trustworks.essentials.components.foundation.types.*;
import dk.trustworks.essentials.shared.functional.tuple.Pair;

import java.time.Duration;
import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Provides support for durable {@link EventStore} subscriptions.<br>
 * The {@link EventStoreSubscriptionManager} will keep track of where in the Event Stream, for a given {@link AggregateType},
 * the individual subscribers are.<br>
 * If a subscription is added, the {@link EventStoreSubscriptionManager} will ensure that the subscriber resumes from where
 * it left of the last time, or ensure that they start from the specified <code>onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder</code>
 * in case it's the very first time the subscriber is subscribing
 * <p>
 * <b>Subscribing again</b><br>
 * The manager holds one subscription per {@link SubscriberId} and {@link AggregateType} from the subscribe call that
 * created it until {@link EventStoreSubscription#unsubscribe()} (or {@link #unsubscribe(EventStoreSubscription)}) removes it.
 * A subscribe call for a {@link SubscriberId} and {@link AggregateType} the manager already holds creates nothing: it
 * returns the subscription the manager holds, as it is - its arguments (event handler included) are not used.
 * Stopping a subscription directly ({@link EventStoreSubscription#stop()}) does not remove it, so a later subscribe returns
 * that stopped subscription without starting it, and it stays stopped until something starts it: its own
 * {@link EventStoreSubscription#start()}, or this manager being stopped and started again.
 * To subscribe again, call {@link EventStoreSubscription#unsubscribe()} instead of {@link EventStoreSubscription#stop()} -
 * as {@code EventProcessor}, {@code InTransactionEventProcessor} and {@code ViewEventProcessor} do.
 * Unsubscribing also drops the in-memory gap middles the subscription awaited - see {@link EventStore#forgetGapMiddlesAwaitedInMemory}
 */
@SuppressWarnings("OptionalUsedAsFieldOrParameterType")
public interface EventStoreSubscriptionManager extends Lifecycle {

    /**
     * The {@link EventStore} associated with the {@link EventStoreSubscriptionManager}
     *
     * @return the {@link EventStore} associated with the {@link EventStoreSubscriptionManager}
     */
    EventStore getEventStore();

    /**
     * The {@link FencedLockManager} behind this manager's exclusive subscriptions, if it has one. Processors read its lock
     * timeout to size retries that must outlast a failover.
     *
     * @return the lock manager, or {@link Optional#empty()} (the default) when the implementation does not expose one
     */
    default Optional<FencedLockManager> getFencedLockManager() {
        return Optional.empty();
    }

    /**
     * The {@link LockName} an exclusive subscription of the subscriber to the aggregate type holds while it reads - the one
     * place the name is made, so a caller that must keep the subscription from reading (a partitioned processor's reset)
     * takes the same lock.
     *
     * @param subscriberId  the subscriber
     * @param aggregateType the aggregate type
     * @return the lock name
     */
    static LockName exclusiveSubscriptionLockName(SubscriberId subscriberId, AggregateType aggregateType) {
        requireNonNull(subscriberId, "No subscriberId provided");
        requireNonNull(aggregateType, "No aggregateType provided");
        return LockName.of(dk.trustworks.essentials.shared.MessageFormatter.msg("[{}-{}]", subscriberId, aggregateType));
    }

    /**
     * Move the stored resume point of a subscriber that is <b>not running</b> - on this instance or any other - so its next
     * subscription starts from and including <code>resumeFromAndIncluding</code>; the resume point is created if the
     * subscriber never had one. For a reset that runs while the processor is stopped cluster-wide, from any instance,
     * where {@link EventStoreSubscription#resetFrom} needs the running subscription on the instance that holds it.
     * <p>
     * The caller guarantees that no instance runs the subscriber (a partitioned processor holds the subscriber's lock
     * while it calls this); an implementation refuses when a subscription of the pair is active in this manager.
     *
     * @param subscriberId           the subscriber
     * @param aggregateType          the aggregate type
     * @param resumeFromAndIncluding where the next subscription starts
     * @throws IllegalStateException         if a subscription of the pair is active in this manager
     * @throws UnsupportedOperationException (the default) if the implementation cannot move a stored resume point
     */
    default void resetStoredResumePoint(SubscriberId subscriberId, AggregateType aggregateType, GlobalEventOrder resumeFromAndIncluding) {
        throw new UnsupportedOperationException(getClass().getName() + " cannot move a stored resume point");
    }

    /**
     * Create a builder for the {@link EventStoreSubscriptionManager}
     *
     * @return a builder for the {@link EventStoreSubscriptionManager}
     */
    static EventStoreSubscriptionManagerBuilder builder() {
        return new EventStoreSubscriptionManagerBuilder();
    }

    /**
     * Create an asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #subscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, Optional, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    EventStoreSubscription subscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                    AggregateType forAggregateType,
                                                                    GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                    Optional<Tenant> onlyIncludeEventsForTenant,
                                                                    PersistedEventHandler eventHandler);

    /**
     * Create an asynchronous batched subscription that will receive {@link PersistedEvent}s in batches after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * This subscription method is a batching alternative that processes events in batches
     * to improve throughput, at the cost of higher latency, and reduce database load. It should be used when high throughput is needed and the event handlers can
     * efficiently process batches of events.
     * <p>
     * Key features:
     * <ul>
     *   <li>Processes events in batches for improved throughput</li>
     *   <li>Tracks batch progress and updates resume points only after entire batch completes</li>
     *   <li>Only requests more events after batch processing completes, and then only up to
     *       <code>max(eventStorePollingBatchSize, 2 * maxBatchSize)</code> events requested and not yet handled</li>
     *   <li>Supports max latency for processing partial batches</li>
     * </ul>
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param maxBatchSize                                            the maximum batch size before processing
     * @param maxLatency                                              the maximum time to wait before processing a partial batch, counted from its first event. While another batch is
     *                                                                being handled a partial batch waits until that one ends
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s in batches<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy}, applied to the
     *                                                                batch as a whole - by default ({@link SubscriptionErrorPolicy#defaultPolicy()}) the batch is retried, then the subscription stops
     *                                                                at it and resumes by itself until it succeeds. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}.
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    EventStoreSubscription batchSubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                         AggregateType forAggregateType,
                                                                         GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                         Optional<Tenant> onlyIncludeEventsForTenant,
                                                                         int maxBatchSize,
                                                                         Duration maxLatency,
                                                                         BatchedPersistedEventHandler eventHandler);

    /**
     * Create an asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param forwardToInbox                                          The Inbox where the {@link PersistedEvent}'s will be forwarded to as an {@link OrderedMessage} containing
     *                                                                the {@link PersistedEvent#event()}'s {@link EventJSON#getJsonDeserialized()} as payload and the {@link PersistedEvent#aggregateId()} as {@link OrderedMessage#getKey()}
     *                                                                and the {@link PersistedEvent#eventOrder()} as {@link OrderedMessage#getOrder()}.<br>
     *                                                                This reuses the {@link Inbox} ability to retry event deliveries
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                            AggregateType forAggregateType,
                                                                            GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                            Optional<Tenant> onlyIncludeEventsForTenant,
                                                                            Inbox forwardToInbox) {
        requireNonNull(forwardToInbox, "No forwardToInbox instance provided");
        return subscribeToAggregateEventsAsynchronously(subscriberId,
                                                        forAggregateType,
                                                        onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                        onlyIncludeEventsForTenant,
                                                        event -> forwardToInbox.addMessageReceived(OrderedMessage.of(event.event().getJsonDeserialized().get(),
                                                                                                                     event.aggregateId().toString(),
                                                                                                                     event.eventOrder().longValue())));
    }

    /**
     * Create an asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param forwardToInbox                                          The Inbox where the {@link PersistedEvent}'s will be forwarded to as an {@link OrderedMessage} containing
     *                                                                the {@link PersistedEvent#event()}'s {@link EventJSON#getJsonDeserialized()} as payload and the {@link PersistedEvent#aggregateId()} as {@link OrderedMessage#getKey()}
     *                                                                and the {@link PersistedEvent#eventOrder()} as {@link OrderedMessage#getOrder()}.<br>
     *                                                                This reuses the {@link Inbox} ability to retry event deliveries
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                            AggregateType forAggregateType,
                                                                            GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                            Inbox forwardToInbox) {

        return subscribeToAggregateEventsAsynchronously(subscriberId,
                                                        forAggregateType,
                                                        onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                        Optional.empty(),
                                                        forwardToInbox);
    }


    /**
     * Create an asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #subscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                            AggregateType forAggregateType,
                                                                            GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                            PersistedEventHandler eventHandler) {
        return subscribeToAggregateEventsAsynchronously(subscriberId,
                                                        forAggregateType,
                                                        onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                        Optional.empty(),
                                                        eventHandler);
    }

    /**
     * Create an asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem
     *
     * @param subscriberId                                            The unique identifier for the subscriber.
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder A function that determines the global event order
     *                                                                to start subscribing from on the first subscription.
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #subscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, Inbox)}
     * @return A subscription object that manages the lifecycle of the subscription - the one this manager already holds for {@code subscriberId}
     * and {@code forAggregateType}, as it is, when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                            AggregateType forAggregateType,
                                                                            Function<AggregateType, GlobalEventOrder> onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                            PersistedEventHandler eventHandler) {
        return subscribeToAggregateEventsAsynchronously(subscriberId,
                                                        forAggregateType,
                                                        onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder.apply(forAggregateType),
                                                        Optional.empty(),
                                                        eventHandler);
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param fencedLockAwareSubscriber                               Callback interface that will be called when the exclusive/fenced lock is acquired or released
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, Optional, FencedLockAwareSubscriber, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                       AggregateType forAggregateType,
                                                                                       GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                       Optional<Tenant> onlyIncludeEventsForTenant,
                                                                                       FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                                                       PersistedEventHandler eventHandler) {
        return exclusivelySubscribeToAggregateEventsAsynchronously(
                subscriberId,
                forAggregateType,
                a -> onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                onlyIncludeEventsForTenant,
                fencedLockAwareSubscriber,
                eventHandler
                                                                  );
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using the returned {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param fencedLockAwareSubscriber                               Callback interface that will be called when the exclusive/fenced lock is acquired or released
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, Optional, FencedLockAwareSubscriber, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                               AggregateType forAggregateType,
                                                                               Function<AggregateType, GlobalEventOrder> onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                               Optional<Tenant> onlyIncludeEventsForTenant,
                                                                               FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                                               PersistedEventHandler eventHandler);

    /**
     * Create an exclusive asynchronous subscription, as
     * {@link #exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, Function, Optional, FencedLockAwareSubscriber, PersistedEventHandler)},
     * that delivers its events in batches: each batch is handled in ONE unit of work, which also advances the resume
     * point, instead of one unit of work per event. The same fenced lock - one subscriber per <code>subscriberId</code>
     * across the cluster - so a subscriber can switch between the two without moving its resume point.
     * <p>
     * Added after the interface shipped, so it has a default that refuses: an implementation other than
     * {@link DefaultEventStoreSubscriptionManager} keeps compiling and does not have to offer batching.
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using the returned {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param maxBatchSize                                            the maximum number of events in a batch
     * @param maxLatency                                              the longest a partial batch waits for more events before it is handled, counted from its first event. While another
     *                                                                batch is being handled a partial batch waits until that one ends
     * @param fencedLockAwareSubscriber                               Callback interface that will be called when the exclusive/fenced lock is acquired or released
     * @param eventHandler                                            the handler receiving the batches. Exceptions it throws are handled according to the
     *                                                                {@link SubscriptionErrorPolicy}, applied to the batch as a whole
     * @return the subscription handle
     */
    default EventStoreSubscription exclusivelyBatchSubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                            AggregateType forAggregateType,
                                                                                            Function<AggregateType, GlobalEventOrder> onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                            Optional<Tenant> onlyIncludeEventsForTenant,
                                                                                            int maxBatchSize,
                                                                                            Duration maxLatency,
                                                                                            FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                                                            BatchedPersistedEventHandler eventHandler) {
        throw new UnsupportedOperationException(getClass().getName() + " does not support exclusive batched subscriptions");
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param fencedLockAwareSubscriber                               Callback interface that will be called when the exclusive/fenced lock is acquired or released
     * @param eventHandler                                            the event handler that will receive the published {@link PersistedEvent}'s<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, FencedLockAwareSubscriber, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                       AggregateType forAggregateType,
                                                                                       GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                       FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                                                       PersistedEventHandler eventHandler) {
        return exclusivelySubscribeToAggregateEventsAsynchronously(subscriberId,
                                                                   forAggregateType,
                                                                   onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                   Optional.empty(),
                                                                   fencedLockAwareSubscriber,
                                                                   eventHandler);
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param fencedLockAwareSubscriber                               Callback interface that will be called when the exclusive/fenced lock is acquired or released
     * @param forwardToInbox                                          The Inbox where the {@link PersistedEvent}'s will be forwarded to as an {@link OrderedMessage} containing
     *                                                                the {@link PersistedEvent#event()}'s {@link EventJSON#getJsonDeserialized()} as payload and the {@link PersistedEvent#aggregateId()} as {@link OrderedMessage#getKey()}
     *                                                                and the {@link PersistedEvent#eventOrder()} as {@link OrderedMessage#getOrder()}.<br>
     *                                                                This reuses the {@link Inbox} ability to retry event deliveries
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                       AggregateType forAggregateType,
                                                                                       GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                       Optional<Tenant> onlyIncludeEventsForTenant,
                                                                                       FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                                                       Inbox forwardToInbox) {
        requireNonNull(forwardToInbox, "No forwardToInbox instance provided");
        return exclusivelySubscribeToAggregateEventsAsynchronously(subscriberId,
                                                                   forAggregateType,
                                                                   onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                   onlyIncludeEventsForTenant,
                                                                   fencedLockAwareSubscriber,
                                                                   event -> forwardToInbox.addMessageReceived(OrderedMessage.of(event.event().getJsonDeserialized().get(),
                                                                                                                                event.aggregateId().toString(),
                                                                                                                                event.eventOrder().longValue())));
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param fencedLockAwareSubscriber                               Callback interface that will be called when the exclusive/fenced lock is acquired or released
     * @param forwardToInbox                                          The Inbox where the {@link PersistedEvent}'s will be forwarded to as an {@link OrderedMessage} containing
     *                                                                the {@link PersistedEvent#event()}'s {@link EventJSON#getJsonDeserialized()} as payload and the {@link PersistedEvent#aggregateId()} as {@link OrderedMessage#getKey()}
     *                                                                and the {@link PersistedEvent#eventOrder()} as {@link OrderedMessage#getOrder()}.<br>
     *                                                                This reuses the {@link Inbox} ability to retry event deliveries
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                       AggregateType forAggregateType,
                                                                                       GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                       FencedLockAwareSubscriber fencedLockAwareSubscriber,
                                                                                       Inbox forwardToInbox) {
        requireNonNull(forwardToInbox, "No forwardToInbox instance provided");
        return exclusivelySubscribeToAggregateEventsAsynchronously(subscriberId,
                                                                   forAggregateType,
                                                                   onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                   Optional.empty(),
                                                                   fencedLockAwareSubscriber,
                                                                   forwardToInbox);
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param handler                                                 the event handler that will receive the published {@link PersistedEvent}'s and the callback interface will be called when the exclusive/fenced lock is acquired or released<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, FencedLockAwareSubscriber, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default <HANDLER extends PersistedEventHandler & FencedLockAwareSubscriber> EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                                                                                           AggregateType forAggregateType,
                                                                                                                                                           GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                                                                                           HANDLER handler) {
        return exclusivelySubscribeToAggregateEventsAsynchronously(subscriberId,
                                                                   forAggregateType,
                                                                   onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                   Optional.empty(),
                                                                   handler);
    }

    /**
     * Create an exclusive asynchronous subscription that will receive {@link PersistedEvent} after they have been committed to the {@link EventStore}<br>
     * This ensures that the handling of events can occur in a separate transaction, than the one that persisted the events, thereby avoiding the dual write problem<br>
     * An exclusive subscription means that the {@link EventStoreSubscriptionManager} will acquire a distributed {@link FencedLock} to ensure that only one active subscriber in a cluster,
     * out of all subscribers that share the same <code>subscriberId</code>, is allowed to have an active subscribe at a time
     *
     * @param subscriberId                                            the unique id for the subscriber
     * @param forAggregateType                                        the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder If it's the first time the given <code>subscriberId</code> is subscribing then the subscription will be using this {@link GlobalEventOrder} as the starting point in the
     *                                                                EventStream associated with the <code>aggregateType</code>
     * @param onlyIncludeEventsForTenant                              if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param handler                                                 the event handler that will receive the published {@link PersistedEvent}'s and the callback interface will be called when the exclusive/fenced lock is acquired or released<br>
     *                                                                Exceptions thrown from the eventHandler are handled according to the manager's {@link SubscriptionErrorPolicy} - by default
     *                                                                ({@link SubscriptionErrorPolicy#defaultPolicy()}) the event is retried, then the subscription stops at it and resumes by itself
     *                                                                until it succeeds, so no event is skipped. See {@link EventStoreSubscriptionManagerBuilder#setSubscriptionErrorPolicy(SubscriptionErrorPolicy)}
     *                                                                for skipping instead ({@link SubscriptionErrorPolicy.Mode#SKIP}, {@link SubscriptionErrorPolicy.Mode#RETRY_N_THEN_SKIP}).
     *                                                                If you need a durable per-event retry capability
     *                                                                please use {@link #exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId, AggregateType, GlobalEventOrder, Optional, FencedLockAwareSubscriber, Inbox)}
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default <HANDLER extends PersistedEventHandler & FencedLockAwareSubscriber> EventStoreSubscription exclusivelySubscribeToAggregateEventsAsynchronously(SubscriberId subscriberId,
                                                                                                                                                           AggregateType forAggregateType,
                                                                                                                                                           GlobalEventOrder onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                                                                                                           Optional<Tenant> onlyIncludeEventsForTenant,
                                                                                                                                                           HANDLER handler) {
        return exclusivelySubscribeToAggregateEventsAsynchronously(subscriberId,
                                                                   forAggregateType,
                                                                   onFirstSubscriptionSubscribeFromAndIncludingGlobalOrder,
                                                                   onlyIncludeEventsForTenant,
                                                                   handler,
                                                                   handler);
    }

    /**
     * Create an inline event subscription, that will receive {@link PersistedEvent}'s right after they're appended to the {@link EventStore} but before the associated
     * {@link UnitOfWork} is committed. This allows you to create transactional consistent event projections.
     *
     * @param subscriberId     the unique id for the subscriber
     * @param forAggregateType the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param eventHandler     the event handler that will receive the published {@link PersistedEvent}'s. Exceptions thrown by this handler will cause the {@link UnitOfWork} to rollback
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsInTransaction(SubscriberId subscriberId,
                                                                           AggregateType forAggregateType,
                                                                           TransactionalPersistedEventHandler eventHandler) {
        return subscribeToAggregateEventsInTransaction(subscriberId,
                                                       forAggregateType,
                                                       Optional.empty(),
                                                       eventHandler);
    }


    /**
     * Create an exclusive in-transaction event subscription, that will receive {@link PersistedEvent}'s right after they're appended to the {@link EventStore} but before the associated
     * {@link UnitOfWork} is committed. This allows you to create transactional consistent event projections.
     *
     * @param subscriberId               the unique id for the subscriber
     * @param forAggregateType           the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onlyIncludeEventsForTenant if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param eventHandler               the event handler that will receive the published {@link PersistedEvent}'s. Exceptions thrown by this handler will cause the {@link UnitOfWork} to rollback
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    EventStoreSubscription exclusivelySubscribeToAggregateEventsInTransaction(SubscriberId subscriberId,
                                                                              AggregateType forAggregateType,
                                                                              Optional<Tenant> onlyIncludeEventsForTenant,
                                                                              TransactionalPersistedEventHandler eventHandler);

    /**
     * Create an in-transaction event subscription, that will receive {@link PersistedEvent}'s right after they're appended to the {@link EventStore} but before the associated
     * {@link UnitOfWork} is committed. This allows you to create transactional consistent event projections.
     *
     * @param subscriberId               the unique id for the subscriber
     * @param forAggregateType           the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onlyIncludeEventsForTenant if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param eventHandler               the event handler that will receive the published {@link PersistedEvent}'s. Exceptions thrown by this handler will cause the {@link UnitOfWork} to rollback
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    EventStoreSubscription subscribeToAggregateEventsInTransaction(SubscriberId subscriberId,
                                                                   AggregateType forAggregateType,
                                                                   Optional<Tenant> onlyIncludeEventsForTenant,
                                                                   TransactionalPersistedEventHandler eventHandler);

    /**
     * Create an in-transaction event subscription, that will receive {@link PersistedEvent}'s right after they're appended to the {@link EventStore} but before the associated
     * {@link UnitOfWork} is committed. This allows you to create transactional consistent event projections.
     *
     * @param subscriberId               the unique id for the subscriber
     * @param forAggregateType           the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param onlyIncludeEventsForTenant if {@link Optional#isPresent()} then only include events that belong to the specified {@link Tenant}, otherwise all Events matching the criteria are returned
     * @param forwardToInbox             The Inbox where the {@link PersistedEvent}'s will be forwarded to as an {@link OrderedMessage} containing
     *                                   the {@link PersistedEvent#event()}'s {@link EventJSON#getJsonDeserialized()} as payload and the {@link PersistedEvent#aggregateId()} as {@link OrderedMessage#getKey()}
     *                                   and the {@link PersistedEvent#eventOrder()} as {@link OrderedMessage#getOrder()}.<br>
     *                                   This reuses the {@link Inbox} ability to retry event deliveries
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsInTransaction(SubscriberId subscriberId,
                                                                           AggregateType forAggregateType,
                                                                           Optional<Tenant> onlyIncludeEventsForTenant,
                                                                           Inbox forwardToInbox) {
        requireNonNull(forwardToInbox, "No forwardToInbox instance provided");
        return subscribeToAggregateEventsInTransaction(subscriberId,
                                                       forAggregateType,
                                                       onlyIncludeEventsForTenant,
                                                       (event, unitOfWork) -> forwardToInbox.addMessageReceived(OrderedMessage.of(event.event().getJsonDeserialized().get(),
                                                                                                                                  event.aggregateId().toString(),
                                                                                                                                  event.eventOrder().longValue())));

    }

    /**
     * Create an in-transaction event subscription, that will receive {@link PersistedEvent}'s right after they're appended to the {@link EventStore} but before the associated
     * {@link UnitOfWork} is committed. This allows you to create transactional consistent event projections.
     *
     * @param subscriberId     the unique id for the subscriber
     * @param forAggregateType the type of aggregate that we're subscribing for {@link PersistedEvent}'s related to
     * @param forwardToInbox   The Inbox where the {@link PersistedEvent}'s will be forwarded to as an {@link OrderedMessage} containing
     *                         the {@link PersistedEvent#event()}'s {@link EventJSON#getJsonDeserialized()} as payload and the {@link PersistedEvent#aggregateId()} as {@link OrderedMessage#getKey()}
     *                         and the {@link PersistedEvent#eventOrder()} as {@link OrderedMessage#getOrder()}.<br>
     *                         This reuses the {@link Inbox} ability to retry event deliveries
     * @return the subscription handle - the one this manager already holds for {@code subscriberId} and {@code forAggregateType}, as it is,
     * when there is one (see "Subscribing again" in the {@link EventStoreSubscriptionManager} javadoc)
     */
    default EventStoreSubscription subscribeToAggregateEventsInTransaction(SubscriberId subscriberId,
                                                                           AggregateType forAggregateType,
                                                                           Inbox forwardToInbox) {
        requireNonNull(forwardToInbox, "No forwardToInbox instance provided");
        return subscribeToAggregateEventsInTransaction(subscriberId,
                                                       forAggregateType,
                                                       Optional.empty(),
                                                       forwardToInbox);

    }

    /**
     * Create a new {@link EventStoreSubscriptionManager} that can manage event subscriptions against the provided <code>eventStore</code>
     * Use {@link #builder()} instead
     *
     * @param eventStore                    the event store that the created {@link EventStoreSubscriptionManager} can manage event subscriptions against
     * @param eventStorePollingBatchSize    how many events should The {@link EventStore} maximum return when polling for events
     * @param eventStorePollingInterval     how often should the {@link EventStore} be polled for new events
     * @param fencedLockManager             the {@link FencedLockManager} that will be used to acquire a {@link FencedLock} for exclusive asynchronous subscriptions
     * @param snapshotResumePointsEvery     How often should active (for exclusive subscribers this means subscribers that have acquired a distributed lock) subscribers have their {@link SubscriptionResumePoint} saved
     * @param durableSubscriptionRepository The repository responsible for persisting {@link SubscriptionResumePoint}
     * @return the newly create {@link EventStoreSubscriptionManager}
     * @see PostgresqlFencedLockManager
     * @see PostgresqlDurableSubscriptionRepository
     * @see DefaultEventStoreSubscriptionManager
     */
    static EventStoreSubscriptionManager createFor(EventStore eventStore,
                                                   int eventStorePollingBatchSize,
                                                   Duration eventStorePollingInterval,
                                                   FencedLockManager fencedLockManager,
                                                   Duration snapshotResumePointsEvery,
                                                   DurableSubscriptionRepository durableSubscriptionRepository) {
        return builder().setEventStore(eventStore)
                        .setEventStorePollingBatchSize(eventStorePollingBatchSize)
                        .setEventStorePollingInterval(eventStorePollingInterval)
                        .setFencedLockManager(fencedLockManager)
                        .setSnapshotResumePointsEvery(snapshotResumePointsEvery)
                        .setDurableSubscriptionRepository(durableSubscriptionRepository)
                        .build();
    }

    /**
     * Stops the subscription and removes it from this manager, so a later subscribe for its {@link SubscriberId} and
     * {@link AggregateType} creates a new subscription, started at once when this manager is started - see "Subscribing again" in the
     * {@link EventStoreSubscriptionManager} javadoc. Called by {@link EventStoreSubscription#unsubscribe()}.<br>
     * Does nothing for a subscription this manager does not hold - one already unsubscribed, even when the manager
     * holds a newer subscription for the same {@link SubscriberId} and {@link AggregateType}, which is left as it is
     *
     * @param eventStoreSubscription the subscription to unsubscribe
     */
    void unsubscribe(EventStoreSubscription eventStoreSubscription);

    default boolean hasSubscription(EventStoreSubscription subscription) {
        requireNonNull(subscription, "No subscription provided");
        return hasSubscription(subscription.subscriberId(), subscription.aggregateType());
    }

    boolean hasSubscription(SubscriberId subscriberId, AggregateType aggregateType);

    /**
     * Retrieves the set of active subscriptions.
     *
     * @return a set of pairs where each pair consists of a SubscriberId and an AggregateType,
     * representing the active subscriptions.
     */
    Set<Pair<SubscriberId, AggregateType>> getActiveSubscriptions();

    /**
     * Retrieves the set of subscriptions registered with this subscription manager, whether or not they are active.
     * <br>
     * An exclusive subscription that has not (yet) acquired its {@link dk.trustworks.essentials.components.foundation.fencedlock.FencedLock}
     * is registered but not active, so this set is a superset of {@link #getActiveSubscriptions()}.
     * <p>
     * The default implementation returns {@link #getActiveSubscriptions()}, which under-reports for a custom
     * subscription manager that has not overridden it.
     *
     * @return a set of pairs where each pair consists of a SubscriberId and an AggregateType,
     * representing the registered subscriptions.
     */
    default Set<Pair<SubscriberId, AggregateType>> getSubscriptions() {
        return getActiveSubscriptions();
    }

    /**
     * Retrieves the subscription associated with the given subscriber ID and aggregate type.
     *
     * @param subscriberId the unique identifier of the subscriber for which the subscription is to be retrieved
     * @param aggregateType the type of aggregate associated with the subscription
     * @return an Optional containing the corresponding EventStoreSubscription if present, otherwise an empty Optional
     */
    Optional<EventStoreSubscription> getSubscription(SubscriberId subscriberId, AggregateType aggregateType);

    /**
     * Resume the subscription of the given subscriber and aggregate type if its {@link SubscriptionErrorPolicy} stopped it -
     * see {@link EventStoreSubscription#resumeIfStoppedByErrorPolicy()}.
     *
     * @param subscriberId  the unique identifier of the subscriber
     * @param aggregateType the type of aggregate the subscriber subscribes to
     * @return true if the subscription was stopped by its error policy and has been resumed; false if this manager has no
     * such subscription, or it is not stopped by its error policy in this instance - nothing was done then
     */
    default boolean resumeSubscriptionIfStoppedByErrorPolicy(SubscriberId subscriberId, AggregateType aggregateType) {
        return getSubscription(subscriberId, aggregateType).map(EventStoreSubscription::resumeIfStoppedByErrorPolicy)
                                                           .orElse(false);
    }

    /**
     * @return current event order for the given subscriber only of the subscriber has a registered resume point
     */
    Optional<GlobalEventOrder> getCurrentEventOrder(SubscriberId subscriberId, AggregateType aggregateType);

}
