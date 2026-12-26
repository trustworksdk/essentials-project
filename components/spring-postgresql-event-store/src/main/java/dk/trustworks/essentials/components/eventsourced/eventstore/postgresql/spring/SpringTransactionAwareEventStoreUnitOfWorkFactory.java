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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.spring;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.spring.*;
import org.jdbi.v3.core.*;
import org.slf4j.*;
import org.springframework.transaction.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * A {@link SpringTransactionAwareUnitOfWorkFactory} version of the {@link EventStoreUnitOfWorkFactory} which supports the standard {@link EventStoreUnitOfWork}
 *
 * @see dk.trustworks.essentials.components.foundation.transaction.spring.jdbi.SpringTransactionAwareJdbiUnitOfWorkFactory
 */
public class SpringTransactionAwareEventStoreUnitOfWorkFactory
        extends SpringTransactionAwareUnitOfWorkFactory<PlatformTransactionManager, SpringTransactionAwareEventStoreUnitOfWorkFactory.SpringTransactionAwareEventStoreUnitOfWork>
        implements EventStoreUnitOfWorkFactory<SpringTransactionAwareEventStoreUnitOfWorkFactory.SpringTransactionAwareEventStoreUnitOfWork> {
    private static final Logger                                       log = LoggerFactory.getLogger(SpringTransactionAwareEventStoreUnitOfWorkFactory.class);
    final                Jdbi                                         jdbi;
    private final        List<PersistedEventsCommitLifecycleCallback> persistedEventsLifecycleCallbacks;

    public SpringTransactionAwareEventStoreUnitOfWorkFactory(Jdbi jdbi,
                                                             PlatformTransactionManager platformTransactionManager) {
        super(platformTransactionManager);
        this.jdbi = requireNonNull(jdbi, "No jdbi instance provided");
        persistedEventsLifecycleCallbacks = new ArrayList<>();
    }

    public Jdbi getJdbi() {
        return jdbi;
    }

    @Override
    protected SpringTransactionAwareEventStoreUnitOfWork createUnitOfWorkForFactoryManagedTransaction(TransactionStatus transaction) {
        return new SpringTransactionAwareEventStoreUnitOfWork(this, transaction);
    }

    @Override
    protected SpringTransactionAwareEventStoreUnitOfWork createUnitOfWorkForSpringManagedTransaction() {
        return new SpringTransactionAwareEventStoreUnitOfWork(this);
    }

    @Override
    protected void afterCommitAfterCallingLifecycleCallbackResources(SpringTransactionAwareEventStoreUnitOfWork unitOfWork) {
        log.trace("Calling PersistedEventsCommitLifecycleCallback#afterCommit after committing the Spring Transaction-Aware UnitOfWork: {}", unitOfWork.info());
        for (var callback : persistedEventsLifecycleCallbacks) {
            try {
                log.trace("AfterCommit PersistedEvents for {} with {} persisted events", callback.getClass().getName(), unitOfWork.afterCommitEventsPersisted.size());
                callback.afterCommit(unitOfWork, unitOfWork.afterCommitEventsPersisted);
            } catch (RuntimeException e) {
                log.error(msg("Failed {} failed during afterCommit PersistedEvents", callback.getClass().getName()), e);
            }
        }
        unitOfWork.afterCommitEventsPersisted.clear();
    }

    /**
     * Events a callback appends directly to the event store register no resource with the unit of work, so the commit can't
     * see them. They are passed to the callbacks in a further round here, until a round persists no new events
     * (the same as {@code EventStoreManagedUnitOfWork#beforeCommitting} on the JDBI path)
     */
    @Override
    protected void beforeCommitAfterCallingLifecycleCallbackResources(SpringTransactionAwareEventStoreUnitOfWork unitOfWork) {
        log.trace("Calling PersistedEventsCommitLifecycleCallback#beforeCommit prior to committing the Spring Transaction-Aware UnitOfWork: {}", unitOfWork.info());
        var round = 0;
        do {
            if (++round > PersistedEventsCommitLifecycleCallback.MAX_BEFORE_COMMIT_ROUNDS) {
                throw new UnitOfWorkException(msg("New events were still being persisted after {} rounds of beforeCommit PersistedEvents - does a synchronous event subscriber react to its own events?",
                                                  PersistedEventsCommitLifecycleCallback.MAX_BEFORE_COMMIT_ROUNDS));
            }
            beforeCommitRound(unitOfWork);
        } while (!unitOfWork.beforeCommitEventsPersisted.isEmpty());
    }

    private void beforeCommitRound(SpringTransactionAwareEventStoreUnitOfWork unitOfWork) {
        // Moved on before the callbacks run, so that only events persisted during this round are left for the next
        var events = List.copyOf(unitOfWork.beforeCommitEventsPersisted);
        unitOfWork.beforeCommitEventsPersisted.clear();
        unitOfWork.afterCommitEventsPersisted.addAll(events);
        for (var callback : persistedEventsLifecycleCallbacks) {
            try {
                log.trace("BeforeCommit PersistedEvents for {} with {} persisted events", callback.getClass().getName(), events.size());
                callback.beforeCommit(unitOfWork, events);
            } catch (RuntimeException e) {
                UnitOfWorkException unitOfWorkException = new UnitOfWorkException(msg("{} failed during beforeCommit PersistedEvents", callback.getClass().getName()), e);
                unitOfWorkException.fillInStackTrace();
                throw unitOfWorkException;
            }
        }
    }

    /**
     * The events persisted in this unit of work were rolled back, including those a completed {@code beforeCommit}
     * round had already moved on to the after-commit list, so they are reported as rolled back and never as committed
     * (the same as {@code EventStoreManagedUnitOfWork#afterRollback} on the JDBI path)
     */
    @Override
    protected void afterRollbackAfterCallingLifecycleCallbackResources(SpringTransactionAwareEventStoreUnitOfWork unitOfWork) {
        var rolledBackEvents = new ArrayList<PersistedEvent>(unitOfWork.afterCommitEventsPersisted.size() + unitOfWork.beforeCommitEventsPersisted.size());
        rolledBackEvents.addAll(unitOfWork.afterCommitEventsPersisted);
        rolledBackEvents.addAll(unitOfWork.beforeCommitEventsPersisted);
        unitOfWork.afterCommitEventsPersisted.clear();
        unitOfWork.beforeCommitEventsPersisted.clear();
        log.trace("Calling PersistedEventsCommitLifecycleCallback#afterRollback after rolling back the Spring Transaction-Aware UnitOfWork: {}", unitOfWork.info());
        for (var callback : persistedEventsLifecycleCallbacks) {
            try {
                log.trace("AfterRollback PersistedEvents for {} with {} persisted events", callback.getClass().getName(), rolledBackEvents.size());
                callback.afterRollback(unitOfWork, rolledBackEvents);
            } catch (RuntimeException e) {
                log.error(msg("PersistedEventsCommitLifecycleCallback {} failed during afterRollback", callback.getClass().getName()), e);
            }
        }
    }

    @Override
    public EventStoreUnitOfWorkFactory registerPersistedEventsCommitLifeCycleCallback(PersistedEventsCommitLifecycleCallback callback) {
        persistedEventsLifecycleCallbacks.add(requireNonNull(callback, "No callback provided"));
        return this;
    }

    public static class SpringTransactionAwareEventStoreUnitOfWork extends SpringTransactionAwareUnitOfWork<PlatformTransactionManager, SpringTransactionAwareEventStoreUnitOfWork> implements EventStoreUnitOfWork {
        private static final Logger log = LoggerFactory.getLogger(SpringTransactionAwareEventStoreUnitOfWork.class);
        private              Handle handle;
        List<PersistedEvent> beforeCommitEventsPersisted = new ArrayList<>();
        List<PersistedEvent> afterCommitEventsPersisted = new ArrayList<>();
        private final SavepointJournal<PersistedEvent> eventsPersistedSinceSavepoint = new SavepointJournal<>();
        private long         numberOfEventsPersisted;

        public SpringTransactionAwareEventStoreUnitOfWork(SpringTransactionAwareUnitOfWorkFactory<PlatformTransactionManager, SpringTransactionAwareEventStoreUnitOfWork> unitOfWorkFactory) {
            super(unitOfWorkFactory);
        }

        public SpringTransactionAwareEventStoreUnitOfWork(SpringTransactionAwareUnitOfWorkFactory<PlatformTransactionManager, SpringTransactionAwareEventStoreUnitOfWork> unitOfWorkFactory, TransactionStatus manuallyManagedSpringTransaction) {
            super(unitOfWorkFactory, manuallyManagedSpringTransaction);
        }

        @Override
        public Handle handle() {
            if (handle == null) throw new IllegalStateException("UnitOfWork hasn't been started");
            return handle;
        }

        @Override
        protected void onStart() {
            log.trace("Opening JDBI handle");
            handle = ((SpringTransactionAwareEventStoreUnitOfWorkFactory) unitOfWorkFactory).jdbi.open();
            handle.begin();
        }

        @Override
        protected void onCleanup() {
            if (handle == null) {
                return;
            }
            log.trace("Closing JDBI handle");
            try {
                handle.close();
            } catch (Exception e) {
                log.error("Failed to close JDBI handle", e);
            } finally {
                handle = null;
                eventsPersistedSinceSavepoint.clear();
            }
        }

        @Override
        public void registerEventsPersisted(List<PersistedEvent> eventsPersistedInThisUnitOfWork) {
            requireNonNull(eventsPersistedInThisUnitOfWork, "No eventsPersistedInThisUnitOfWork provided");
            this.beforeCommitEventsPersisted.addAll(eventsPersistedInThisUnitOfWork);
            numberOfEventsPersisted += eventsPersistedInThisUnitOfWork.size();
            eventsPersistedInThisUnitOfWork.forEach(eventsPersistedSinceSavepoint::record);
        }

        @Override
        public void savepoint(String name) {
            handle().savepoint(name);
            savepointTaken(name);
            eventsPersistedSinceSavepoint.savepoint(name);
        }

        /**
         * Also takes back the events persisted since the savepoint: their rows are gone, so they are published neither
         * before nor after the commit
         */
        @Override
        public void rollbackToSavepoint(String name) {
            handle().rollbackToSavepoint(name);
            rolledBackToSavepoint(name);
            SavepointRollbacks.removeRolledBack(eventsPersistedSinceSavepoint.rollbackTo(name), beforeCommitEventsPersisted, afterCommitEventsPersisted);
        }

        @Override
        public void releaseSavepoint(String name) {
            handle().release(name);
            savepointReleased(name);
            eventsPersistedSinceSavepoint.release(name);
        }

        @Override
        public void removeFlushedEventsPersisted(List<PersistedEvent> eventsPersistedToRemoveFromThisUnitOfWork) {
            requireNonNull(eventsPersistedToRemoveFromThisUnitOfWork, "No eventsPersistedToRemoveFromThisUnitOfWork provided");
            this.beforeCommitEventsPersisted.removeAll(eventsPersistedToRemoveFromThisUnitOfWork);
        }

        @Override
        public void removeFlushedEventPersisted(PersistedEvent eventPersistedToRemoveFromThisUnitOfWork) {
            requireNonNull(eventPersistedToRemoveFromThisUnitOfWork, "No eventPersistedToRemoveFromThisUnitOfWork provided");
            this.beforeCommitEventsPersisted.remove(eventPersistedToRemoveFromThisUnitOfWork);
        }

        @Override
        public long getNumberOfEventsPersisted() {
            return numberOfEventsPersisted;
        }
    }
}
