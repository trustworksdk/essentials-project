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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStoreSubscription;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.GlobalEventOrder;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;

import java.util.*;

/**
 * Handler for processing batches of {@link PersistedEvent}s. Implementations can
 * optimize processing by handling events in bulk rather than one at a time.
 * <p>
 * This handler is used by the {@link BatchedPersistedEventSubscriber}, which collects
 * events up to a specified batch size or maximum latency before invoking the handler.
 * <p>
 * <b>Causation:</b> unlike the per-event subscriptions, a batch is delivered with no cause bound in
 * {@link CausationContext} - a batch has as many causes as it has events, and binding any one of them would be a
 * guess. A handler that appends events in response to a specific event in the batch binds that event as the cause
 * itself:
 * <pre>{@code
 * for (var event : events) {
 *     CausationContext.where(event.eventId()).run(() -> react(event));
 * }
 * }</pre>
 */
public interface BatchedPersistedEventHandler {
    /**
     * Handle a batch of {@link PersistedEvent}s. The batch is provided as an immutable
     * list of events in the order they were received.
     * <p>
     * This method is called within the context of a {@link UnitOfWork}
     * and is automatically retried for IO related exceptions according to the retry policy
     * configured in the {@link BatchedPersistedEventSubscriber}.
     * <p>
     * The returned number is an upper limit on how many events to request from the event store after this batch; 0 or a
     * negative number counts as 1. The {@link BatchedPersistedEventSubscriber} requests fewer, or none, when that many would
     * bring the events requested and not yet handled above {@code max(eventStorePollingBatchSize, 2 * maxBatchSize)}.
     * Returning the maximum batch size, also for a smaller batch, is therefore safe and keeps full batches possible.
     *
     * @param events the batch of events to handle, guaranteed to be non-empty and in order
     * @return the most events to request next (0 or negative values count as 1)
     */
    int handleBatch(List<PersistedEvent> events);

    /**
     * Called when the subscription is reset to start from a specific {@link GlobalEventOrder}.<br>
     * On an exclusive subscription it is called once the reset has been saved, while the subscription still holds its
     * fenced lock and before it stops, so no instance delivers from the reset point before it returns; a lock release
     * meanwhile waits for it, so it must not wait for the subscription's lock or a lock release itself
     *
     * @param subscription                         the subscription that will be reset
     * @param subscribeFromAndIncludingGlobalOrder the global order to reset to
     */
    default void onResetFrom(EventStoreSubscription subscription, GlobalEventOrder subscribeFromAndIncludingGlobalOrder) {
        // Default is no-op
    }

    /**
     * Offer a failed batch back to the handler instead of letting the {@link SubscriptionErrorPolicy} give up on it - the
     * batched counterpart of {@link PersistedEventHandler#handOffFailedEvent(PersistedEvent, Throwable)}.
     * <p>
     * Called by {@link BatchedPersistedEventSubscriber} on its batch-handling thread when {@link #handleBatch(List)} failed
     * and the {@link SubscriptionErrorPolicy} has run out of options: after its retries, in place of skipping the batch or
     * stopping at its first event. The {@link UnitOfWork} the batch was handled in has been rolled back by then and none is
     * active, so a handler that takes the batch over - e.g. by handling its events one at a time, each in a
     * {@link UnitOfWork} of its own - must open its own.
     * <p>
     * Not called for a failure the subscriber's I/O retry handles, nor when the subscription was stopped while the batch
     * was being handled (the restarted subscription handles the batch again).
     *
     * @param events  the batch whose handling failed, in order
     * @param failure the failure the {@link SubscriptionErrorPolicy} gave up on
     * @return true if the handler took the batch over: the subscriber then carries on as if the batch had been handled -
     * the policy does not skip or stop, the failure is not reported to the observer, and the resume point moves past the
     * batch. false (the default) to let the {@link SubscriptionErrorPolicy} give up as usual, which it also does if this
     * method throws - except an I/O or connection failure ({@code IOExceptionUtil.isIOException}): then the subscriber
     * stops at the batch's first event whatever the policy, resumes as a stopping policy's auto-resume does, and hands
     * the whole batch on again
     */
    default boolean handOffFailedBatch(List<PersistedEvent> events, Throwable failure) {
        return false;
    }

    /**
     * {@link #handOffFailedBatch(List, Throwable)}, also given the {@link SubscriptionErrorPolicy} that gave up on the
     * batch - the policy the {@link BatchedPersistedEventSubscriber} was built with, so the handler need not work out for
     * itself which policy applies (its own {@link #subscriptionErrorPolicy()} or the {@link EventStoreSubscriptionManager}'s).
     * This is the method the {@link BatchedPersistedEventSubscriber} calls; override it instead of the two-argument one
     * when what the handler does depends on whether the policy stops or skips.
     *
     * @param events                  the batch whose handling failed, in order
     * @param failure                 the failure the {@link SubscriptionErrorPolicy} gave up on
     * @param subscriptionErrorPolicy the policy the subscriber handles the batch's failures with
     * @return see {@link #handOffFailedBatch(List, Throwable)}; the default delegates to it
     */
    default boolean handOffFailedBatch(List<PersistedEvent> events, Throwable failure, SubscriptionErrorPolicy subscriptionErrorPolicy) {
        return handOffFailedBatch(events, failure);
    }

    /**
     * The {@link SubscriptionErrorPolicy} for the batched subscription this handler is subscribed with, in place of the
     * policy of the {@link EventStoreSubscriptionManager}. See {@link SubscriptionErrorPolicy} for which setting wins.
     * <p>
     * Read each time the subscription subscribes its subscriber (start, {@code resetFrom},
     * {@link EventStoreSubscription#resumeIfStoppedByErrorPolicy()}), so return the same policy every time.
     *
     * @return the policy for this handler's subscription, or {@link Optional#empty()} (the default) to use the
     * {@link EventStoreSubscriptionManager}'s policy
     */
    default Optional<SubscriptionErrorPolicy> subscriptionErrorPolicy() {
        return Optional.empty();
    }
}