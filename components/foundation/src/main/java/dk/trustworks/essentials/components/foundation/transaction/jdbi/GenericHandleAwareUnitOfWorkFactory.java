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

package dk.trustworks.essentials.components.foundation.transaction.jdbi;

import dk.trustworks.essentials.components.foundation.transaction.*;
import org.jdbi.v3.core.*;
import org.slf4j.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static dk.trustworks.essentials.shared.Exceptions.rethrowIfCriticalError;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * Generic {@link HandleAwareUnitOfWorkFactory} variant where the implementation manually
 * manages the {@link UnitOfWork} and the underlying database Transaction.<br>
 * This class is built for inheritance, but can also be used directly - e.g. through the {@link JdbiUnitOfWorkFactory}<br>
 * <br>
 * If you e.g. need to have a {@link UnitOfWork} join in with an
 * existing <b>Spring</b> Managed transaction then please use the Spring specific {@link UnitOfWorkFactory},
 * <code>SpringManagedUnitOfWorkFactory</code>, provided with the <b>spring-postgresql-event-store</b> module.
 *
 * @param <UOW> the concrete {@link HandleAwareUnitOfWork} - such as the {@link GenericHandleAwareUnitOfWork}
 * @see GenericHandleAwareUnitOfWork
 * @see JdbiUnitOfWorkFactory
 */
public abstract class GenericHandleAwareUnitOfWorkFactory<UOW extends HandleAwareUnitOfWork> implements HandleAwareUnitOfWorkFactory<UOW> {
    private static final Logger log = LoggerFactory.getLogger(GenericHandleAwareUnitOfWorkFactory.class);

    private final Jdbi jdbi;

    /**
     * Contains the currently active {@link UnitOfWork}
     */
    private final ThreadLocal<UOW> unitOfWorks = new ThreadLocal<>();

    /**
     * Example of using the GenericHandleAwareUnitOfWorkFactory directly
     * <pre>{@code
     *         unitOfWorkFactory = new GenericHandleAwareUnitOfWorkFactory<>(jdbi) {
     *
     *             @Override
     *             protected GenericHandleAwareUnitOfWork createNewUnitOfWorkInstance(GenericHandleAwareUnitOfWorkFactory<GenericHandleAwareUnitOfWork> unitOfWorkFactory) {
     *                 return new GenericHandleAwareUnitOfWork(unitOfWorkFactory);
     *             }
     *         };
     * }</pre>
     *
     * @param jdbi the jdbi instance which provides access to the underlying database
     */
    public GenericHandleAwareUnitOfWorkFactory(Jdbi jdbi) {
        this.jdbi = requireNonNull(jdbi, "No jdbi instance provided");
    }

    public Jdbi getJdbi() {
        return jdbi;
    }

    @Override
    public UOW getRequiredUnitOfWork() {
        var unitOfWork = unitOfWorks.get();
        if (unitOfWork == null) {
            throw new NoActiveUnitOfWorkException();
        }
        return unitOfWork;
    }

    @Override
    public UOW getOrCreateNewUnitOfWork() {
        var unitOfWork = unitOfWorks.get();
        if (unitOfWork == null) {
            log.debug("Creating Managed UnitOfWork");
            unitOfWork = createNewUnitOfWorkInstance(this);
            unitOfWork.start();
            unitOfWorks.set(unitOfWork);
        }
        return unitOfWork;
    }

    protected abstract UOW createNewUnitOfWorkInstance(GenericHandleAwareUnitOfWorkFactory<UOW> unitOfWorkFactory);

    private void removeUnitOfWork() {
        log.debug("Removing Managed UnitOfWork");
        unitOfWorks.remove();
    }

    @Override
    public Optional<UOW> getCurrentUnitOfWork() {
        return Optional.ofNullable(unitOfWorks.get());
    }

    @SuppressWarnings("unchecked")
    public static class GenericHandleAwareUnitOfWork implements HandleAwareUnitOfWork {
        private final Logger log = LoggerFactory.getLogger(GenericHandleAwareUnitOfWork.class);

        private final GenericHandleAwareUnitOfWorkFactory<?>                 unitOfWorkFactory;
        private final Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> unitOfWorkLifecycleCallbackResources;

        private UnitOfWorkStatus    status;
        private Throwable           causeOfRollback;
        /**
         * What {@link #commit()} throws because {@link Handle#commit()} threw; null when that has not happened
         */
        private UnitOfWorkException commitFailure;
        private Handle              handle;
        /**
         * Counts {@link #registerLifecycleCallbackForResource(Object, UnitOfWorkLifecycleCallback)} calls, so
         * {@link #commit()} can tell that a pass registered new resources and make another
         */
        private long                lifecycleCallbackResourceRegistrations;
        /**
         * The resources registered since each open {@link #savepoint(String)}
         */
        private final SavepointJournal<LifecycleCallbackResources.Registration> resourcesRegisteredSinceSavepoint = new SavepointJournal<>();

        public GenericHandleAwareUnitOfWork(GenericHandleAwareUnitOfWorkFactory<?> unitOfWorkFactory) {
            this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory instance provided");
            status = UnitOfWorkStatus.Ready;
            unitOfWorkLifecycleCallbackResources = new HashMap<>();
        }

        @Override
        public void start() {
            if (status == UnitOfWorkStatus.Ready || status.isCompleted()) {
                log.debug("Starting Managed UnitOfWork with initial status {}: {}", status, info());
                log.trace("Opening JDBI handle and will begin a DB transaction");
                handle = unitOfWorkFactory.jdbi.open();
                handle.begin();
                commitFailure = null;
                status = UnitOfWorkStatus.Started;
            } else if (status == UnitOfWorkStatus.Started) {
                log.warn("The Managed UnitOfWork was already started");
            } else {
                close();
                unitOfWorkFactory.removeUnitOfWork();
                throw new UnitOfWorkException(msg("Cannot start an Managed UnitOfWork as it has status {} and not the expected status {}, {} or {}", status, UnitOfWorkStatus.Started, UnitOfWorkStatus.Committed, UnitOfWorkStatus.RolledBack));
            }
        }

        private void close() {
            if (handle == null) {
                return;
            }
            log.trace("Closing JDBI handle");
            try {
                handle.close();
            } catch (Exception e) {
                log.error("Failed to close JDBI handle", e);
            } finally {
                unitOfWorkLifecycleCallbackResources.clear();
                resourcesRegisteredSinceSavepoint.clear();
                afterClosingHandle();
            }
        }


        @Override
        public void commit() {
            if (status == UnitOfWorkStatus.Started) {
                log.trace("Calling UnitOfWorkLifecycleCallbacks#beforeCommit prior to committing the Managed UnitOfWork: {}", info());
                var processingStatus = new AtomicReference<>(UnitOfWorkLifecycleCallback.BeforeCommitProcessingStatus.REQUIRED);
                while (processingStatus.get() == UnitOfWorkLifecycleCallback.BeforeCommitProcessingStatus.REQUIRED) {
                    log.trace("BeforeCommit: Performing BeforeCommitProcessing since processingStatus is {}", processingStatus.get());
                    processingStatus.set(UnitOfWorkLifecycleCallback.BeforeCommitProcessingStatus.COMPLETED);
                    var registrationsBeforeThisPass = lifecycleCallbackResourceRegistrations;
                    // A snapshot, because a callback may register further resources while it runs - with flush-and-publish an
                    // in-transaction handler runs inside the append a callback makes. Those are picked up by the next pass
                    snapshotOf(unitOfWorkLifecycleCallbackResources).forEach((key, resources) -> {
                        try {
                            log.trace("BeforeCommit: Calling {} with {} associated resource(s)",
                                      key.getClass().getName(),
                                      resources.size());
                            var newProcessingStatus = key.beforeCommit(this, resources);
                            if (newProcessingStatus == UnitOfWorkLifecycleCallback.BeforeCommitProcessingStatus.REQUIRED &&
                                    processingStatus.get() == UnitOfWorkLifecycleCallback.BeforeCommitProcessingStatus.COMPLETED) {
                                log.trace("BeforeCommit: {} changed BeforeCommitProcessing processingStatus back to {}", key.getClass().getName(), newProcessingStatus);
                                processingStatus.set(newProcessingStatus);
                            }
                        } catch (RuntimeException e) {
                            UnitOfWorkException unitOfWorkException = new UnitOfWorkException(msg("{} failed during beforeCommit", key.getClass().getName()), e);
                            unitOfWorkException.fillInStackTrace();
                            rollback(unitOfWorkException);
                            throw unitOfWorkException;
                        }
                    });
                    beforeCommitting();
                    if (lifecycleCallbackResourceRegistrations != registrationsBeforeThisPass) {
                        // A resource registered during this pass - by a callback, or by an in-transaction handler run from
                        // beforeCommitting() - has not been through beforeCommit yet. Without another pass its changes
                        // would be committed without ever being written
                        log.trace("BeforeCommit: resources were registered during the pass - performing another");
                        processingStatus.set(UnitOfWorkLifecycleCallback.BeforeCommitProcessingStatus.REQUIRED);
                    }
                }

                log.trace("Committing Managed UnitOfWork: {}", info());
                // Taken before close(), which clears the registered resources. Iterating the live map afterwards
                // meant no afterCommit callback ever ran with this factory
                var callbackResources = snapshotOf(unitOfWorkLifecycleCallbackResources);
                try {
                    handle.commit();
                } catch (Exception e) {
                    var failure = new UnitOfWorkException("Failed to commit UnitOfWork", e);
                    completeAfterFailedCommit(callbackResources, failure);
                    throw failure;
                } finally {
                    // Does nothing more after a failed commit, which has already closed the handle and removed this UnitOfWork
                    if (commitFailure == null) {
                        close();
                        unitOfWorkFactory.removeUnitOfWork();
                    }
                }
                status = UnitOfWorkStatus.Committed;
                // The transaction is committed, so nothing a callback throws may stop the rest from running - least of all
                // afterCommitting(), which publishes the committed events in-memory. Only a critical error propagates,
                // and only once afterCommitting() has run
                try {
                    callbackResources.forEach((key, resources) -> {
                        try {
                            log.trace("AfterCommit: Calling {} with {} associated resource(s)",
                                      key.getClass().getName(),
                                      resources.size());
                            key.afterCommit(this, resources);
                        } catch (Throwable e) {
                            rethrowIfCriticalError(e);
                            log.error(msg("Failed {} failed during afterCommit", key.getClass().getName()), e);
                        }
                    });
                } finally {
                    afterCommitting();
                }
            } else if (status == UnitOfWorkStatus.MarkedForRollbackOnly) {
                rollback();
            } else {
                close();
                unitOfWorkFactory.removeUnitOfWork();
                throw new UnitOfWorkException(msg("Cannot commit Managed UnitOfWork as it has status {} and not the expected status {}", status, UnitOfWorkStatus.Started));
            }

        }


        @Override
        public void rollback(Throwable cause) {
            if (status == UnitOfWorkStatus.Started || status == UnitOfWorkStatus.MarkedForRollbackOnly) {
                causeOfRollback = cause != null ? cause : causeOfRollback;
                final String description = msg("Rolling back Managed UnitOfWork with current status {}{}: {}", status, cause != null ? " due to " + causeOfRollback.getMessage() : "", info());
                if (log.isTraceEnabled()) {
                    log.trace(description, causeOfRollback);
                } else {
                    log.debug(description);
                }

                Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> callbackResources;
                try {
                    unitOfWorkLifecycleCallbackResources.entrySet().forEach(unitOfWorkLifecycleCallbackListEntry -> {
                        try {
                            log.trace("BeforeRollback: Calling {} with {} associated resource(s)",
                                      unitOfWorkLifecycleCallbackListEntry.getKey().getClass().getName(),
                                      unitOfWorkLifecycleCallbackListEntry.getValue().size());
                            unitOfWorkLifecycleCallbackListEntry.getKey().beforeRollback(this, unitOfWorkLifecycleCallbackListEntry.getValue(), cause);
                        } catch (Throwable e) {
                            rethrowIfCriticalError(e);
                            log.error(msg("Failed {} failed during beforeRollback", unitOfWorkLifecycleCallbackListEntry.getKey().getClass().getName()), e);
                        }
                    });

                    beforeRollback(cause);
                } finally {
                    // Even a critical error from a beforeRollback callback must not leave the transaction open
                    try {
                        handle.rollback();
                    } catch (Exception e) {
                        // Ignore
                    }
                    status = UnitOfWorkStatus.RolledBack;
                    // Taken before close(), which clears the registered resources - see commit()
                    callbackResources = snapshotOf(unitOfWorkLifecycleCallbackResources);
                    close();
                    // Removed before the afterRollback callbacks run, as commit() does: a callback that opens a UnitOfWork -
                    // e.g. to write a compensating change - must get a new one, not join this rolled-back one, whose
                    // handle is closed
                    unitOfWorkFactory.removeUnitOfWork();
                }

                callAfterRollback(callbackResources, cause);
            } else if (status == UnitOfWorkStatus.RolledBack && commitFailure != null) {
                // The caller that saw commit() throw rolls back: the failed commit has already completed this UnitOfWork
                log.debug("Ignoring the rollback of a Managed UnitOfWork whose commit failed: {}", info());
            } else {
                close();
                unitOfWorkFactory.removeUnitOfWork();
                throw new UnitOfWorkException(msg("Cannot Rollback Managed UnitOfWork as it has status {} and not the expected status {} or {}", status, UnitOfWorkStatus.Started, UnitOfWorkStatus.MarkedForRollbackOnly), cause);
            }
        }

        /**
         * {@link Handle#commit()} threw: this unit of work ends as {@link UnitOfWorkStatus#RolledBack} and its
         * afterRollback callbacks run, so that what they hold for the transaction is given back. The database can still
         * have committed it, when the connection was lost before its answer arrived. The beforeRollback callbacks don't
         * run: there is no transaction left for them to work in.
         */
        private void completeAfterFailedCommit(Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> callbackResources, UnitOfWorkException failure) {
            commitFailure = failure;
            causeOfRollback = failure;
            status = UnitOfWorkStatus.RolledBack;
            close();
            unitOfWorkFactory.removeUnitOfWork();
            callAfterRollback(callbackResources, failure);
        }

        /**
         * As for the afterCommit callbacks: a callback that throws does not stop the others or {@link #afterRollback(Throwable)};
         * only a critical error propagates, and only once {@link #afterRollback(Throwable)} has run
         */
        private void callAfterRollback(Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> callbackResources, Throwable cause) {
            try {
                callbackResources.forEach((callback, resources) -> {
                    try {
                        log.trace("AfterRollback: Calling {} with {} associated resource(s)", callback.getClass().getName(), resources.size());
                        callback.afterRollback(this, resources, cause);
                    } catch (Throwable e) {
                        rethrowIfCriticalError(e);
                        log.error(msg("Failed {} failed during afterRollback", callback.getClass().getName()), e);
                    }
                });
            } finally {
                afterRollback(cause);
            }
        }

        @Override
        public <T> T registerLifecycleCallbackForResource(T resource, UnitOfWorkLifecycleCallback<T> associatedUnitOfWorkCallback) {
            requireNonNull(resource, "You must provide a resource");
            requireNonNull(associatedUnitOfWorkCallback, "You must provide a UnitOfWorkLifecycleCallback");
            List<Object> resources = unitOfWorkLifecycleCallbackResources.computeIfAbsent((UnitOfWorkLifecycleCallback<Object>) associatedUnitOfWorkCallback, callback -> new LinkedList<>());
            resources.add(resource);
            lifecycleCallbackResourceRegistrations++;
            resourcesRegisteredSinceSavepoint.record(new LifecycleCallbackResources.Registration((UnitOfWorkLifecycleCallback<Object>) associatedUnitOfWorkCallback, resource));
            return resource;
        }

        @Override
        public void savepoint(String name) {
            handle().savepoint(name);
            resourcesRegisteredSinceSavepoint.savepoint(name);
        }

        @Override
        public void rollbackToSavepoint(String name) {
            handle().rollbackToSavepoint(name);
            LifecycleCallbackResources.unregister(unitOfWorkLifecycleCallbackResources, resourcesRegisteredSinceSavepoint.rollbackTo(name));
            if (status == UnitOfWorkStatus.MarkedForRollbackOnly && resourcesRegisteredSinceSavepoint.takeBackRollbackOnlyMark()) {
                log.debug("Managed UnitOfWork is no longer marked for Rollback Only: it was marked after savepoint '{}', which it was rolled back to: {}", name, info());
                status = UnitOfWorkStatus.Started;
                causeOfRollback = null;
            }
        }

        @Override
        public void releaseSavepoint(String name) {
            handle().release(name);
            resourcesRegisteredSinceSavepoint.release(name);
        }

        private static Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> snapshotOf(Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> callbackResources) {
            var snapshot = new LinkedHashMap<UnitOfWorkLifecycleCallback<Object>, List<Object>>();
            callbackResources.forEach((callback, resources) -> snapshot.put(callback, new ArrayList<>(resources)));
            return snapshot;
        }

        @Override
        public <T> List<T> getUnitOfWorkLifecycleCallbackResources(UnitOfWorkLifecycleCallback<T> associatedUnitOfWorkCallback) {
            requireNonNull(associatedUnitOfWorkCallback, "You must provide a UnitOfWorkLifecycleCallback");
            return (List<T>) Collections.unmodifiableList(unitOfWorkLifecycleCallbackResources.getOrDefault(associatedUnitOfWorkCallback, List.of()));
        }

        @Override
        public List<Object> getAllUnitOfWorkLifecycleCallbackResources() {
            return unitOfWorkLifecycleCallbackResources.values().stream()
                                                       .flatMap(List::stream)
                                                       .toList();
        }

        @Override
        public boolean hasLifecycleCallbackResourcesWithPendingChanges() {
            return unitOfWorkLifecycleCallbackResources.entrySet().stream()
                                                       .anyMatch(callbackAndResources -> callbackAndResources.getValue().stream()
                                                                                                             .anyMatch(callbackAndResources.getKey()::hasPendingChanges));
        }

        @Override
        public String info() {
            return "TYPE:" + this.getClass().getSimpleName() + ":HASH:" + this.hashCode() + ":STATUS:" + this.status();
        }

        @Override
        public UnitOfWorkStatus status() {
            return status;
        }

        @Override
        public Throwable getCauseOfRollback() {
            return causeOfRollback;
        }

        @Override
        public void markAsRollbackOnly(Throwable cause) {
            if (status == UnitOfWorkStatus.Started) {
                final String description = msg("Marking Managed UnitOfWork for Rollback Only {}: {}", cause != null ? "due to " + cause.getMessage() : "", info());
                if (log.isTraceEnabled()) {
                    log.trace(description, cause);
                } else {
                    log.debug(description);
                }

                status = UnitOfWorkStatus.MarkedForRollbackOnly;
                resourcesRegisteredSinceSavepoint.markedRollbackOnly();
                causeOfRollback = cause;
            } else if (status == UnitOfWorkStatus.MarkedForRollbackOnly) {
                log.debug(msg("Cannot Mark current Managed UnitOfWork for Rollback Only as it has already been marked as such: {}", info()), cause);
            } else {
                close();
                unitOfWorkFactory.removeUnitOfWork();
                throw new UnitOfWorkException(msg("Cannot Mark Managed UnitOfWork for Rollback Only it has status {} and not the expected status {}", status, UnitOfWorkStatus.Started), cause);
            }
        }

        @Override
        public Handle handle() {
            if (handle == null) {
                throw new UnitOfWorkException("No active transaction");
            }
            return handle;
        }

        /**
         * Called right after the {@link Handle} is closed. Perform any additional clean-ups by overriding this method
         */
        protected void afterClosingHandle() {
        }

        /**
         * Called right after {@link Handle#commit()} has been called.
         */
        protected void afterCommitting() {

        }

        /**
         * Called right before {@link Handle#commit()} is called.
         */
        protected void beforeCommitting() {

        }

        /**
         * Called after {@link Handle#rollback()} has been called, and after a {@link Handle#commit()} that threw.
         *
         * @param cause the cause of the rollback
         */
        protected void afterRollback(Throwable cause) {

        }

        /**
         * Called right before {@link Handle#rollback()} is called.
         *
         * @param cause the cause of the rollback
         */
        protected void beforeRollback(Throwable cause) {

        }
    }
}
