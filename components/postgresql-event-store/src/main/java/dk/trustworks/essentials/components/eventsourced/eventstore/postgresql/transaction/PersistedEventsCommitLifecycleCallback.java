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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;
import dk.trustworks.essentials.components.foundation.transaction.*;

import java.util.List;

/**
 * Callback that can be registered with the {@link UnitOfWorkFactory}.<br/>
 * This life cycle will be called when ever any {@link UnitOfWork} is committed with any persisted {@link PersistedEvent}'s
 *
 * @see UnitOfWorkLifecycleCallback
 */
public interface PersistedEventsCommitLifecycleCallback {
    /**
     * The most rounds of {@link #beforeCommit(EventStoreUnitOfWork, List)} in a row in which the callbacks keep persisting
     * new events. Reaching it fails the commit: the callbacks most likely react to their own events and would never finish
     */
    int MAX_BEFORE_COMMIT_ROUNDS = 1000;

    /**
     * Before the {@link EventStoreUnitOfWork} is committed.<br/>
     * This method is called AFTER {@link UnitOfWorkLifecycleCallback#beforeCommit(UnitOfWork, java.util.List)}!<br/>
     * It can be called several times for one commit, each time with the events persisted since the previous call: events that a
     * callback persists while it runs are passed to every callback in a new round. The list can be empty.
     *
     * @param unitOfWork      the unit of work
     * @param persistedEvents the {@link PersistedEvent}'s persisted in the {@link UnitOfWork} that haven't been passed to this method before
     */
    void beforeCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents);

    /**
     * After the {@link EventStoreUnitOfWork} was committed.<br/>
     * This method is called AFTER {@link UnitOfWorkLifecycleCallback#afterCommit(UnitOfWork, java.util.List)}
     *
     * @param unitOfWork      the unit of work
     * @param persistedEvents ALL the {@link PersistedEvent}'s that were associated with the {@link UnitOfWork}
     */
    void afterCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents);

    void afterRollback(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents);
}
