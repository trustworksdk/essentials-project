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

package dk.trustworks.essentials.components.foundation.transaction.spring;

import dk.trustworks.essentials.components.foundation.transaction.*;
import org.slf4j.*;
import org.springframework.transaction.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * Spring transaction-aware {@link UnitOfWork}<br>
 * Specializations can choose to override {@link #onStart()} to initialize any datastore specific resources (e.g. a JDBI handle) and {@link #onCleanup()} to release/cleanup the resources.
 *
 * @param <TRX_MGR> the {@link PlatformTransactionManager} specialization that this {@link SpringTransactionAwareUnitOfWork} is compatible with
 * @param <UOW>     the {@link SpringTransactionAwareUnitOfWork} specialization
 */
@SuppressWarnings("unchecked")
public class SpringTransactionAwareUnitOfWork<TRX_MGR extends PlatformTransactionManager, UOW extends SpringTransactionAwareUnitOfWork<TRX_MGR, UOW>> implements UnitOfWork {
    private static final Logger log = LoggerFactory.getLogger(SpringTransactionAwareUnitOfWork.class);

    protected SpringTransactionAwareUnitOfWorkFactory<TRX_MGR, UOW> unitOfWorkFactory;
    private   Optional<TransactionStatus>                           manuallyStartedSpringTransaction;
    Throwable        causeOfRollback;
    UnitOfWorkStatus status;
    protected Map<UnitOfWorkLifecycleCallback<Object>, List<Object>> unitOfWorkLifecycleCallbackResources;
    /**
     * Counts {@link #registerLifecycleCallbackForResource(Object, UnitOfWorkLifecycleCallback)} calls, so the commit can
     * tell that a pass registered new resources and make another
     */
    long lifecycleCallbackResourceRegistrations;
    /**
     * The resources registered since each open savepoint - see {@link #savepointTaken(String)}
     */
    private final SavepointJournal<LifecycleCallbackResources.Registration> resourcesRegisteredSinceSavepoint = new SavepointJournal<>();


    public SpringTransactionAwareUnitOfWork(SpringTransactionAwareUnitOfWorkFactory<TRX_MGR, UOW> unitOfWorkFactory) {
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        status = UnitOfWorkStatus.Ready;
        unitOfWorkLifecycleCallbackResources = new HashMap<>();
        manuallyStartedSpringTransaction = Optional.empty();
    }

    public SpringTransactionAwareUnitOfWork(SpringTransactionAwareUnitOfWorkFactory<TRX_MGR, UOW> unitOfWorkFactory, TransactionStatus manuallyManagedSpringTransaction) {
        this(unitOfWorkFactory);
        this.manuallyStartedSpringTransaction = Optional.of(requireNonNull(manuallyManagedSpringTransaction, "No manuallyManagedSpringTransaction provided"));
    }

    @Override
    public void start() {
        if (status == UnitOfWorkStatus.Ready || status.isCompleted()) {
            log.debug("Starting {} manged Spring Transaction-Aware {} with initial status {}: {}",
                      manuallyStartedSpringTransaction.isPresent() ? "manually" : "fully",
                      this.getClass().getSimpleName(),
                      status,
                      info());
            onStart();

            status = UnitOfWorkStatus.Started;
        } else if (status == UnitOfWorkStatus.Started) {
            log.warn("The Spring Transaction-Aware UnitOfWork was already started: {}", info());
        } else {
            cleanup();
            unitOfWorkFactory.removeUnitOfWork();
            throw new UnitOfWorkException(msg("Cannot start an {} as it has status {} and not the expected status {}, {} or {}",
                                              this.getClass().getSimpleName(),
                                              status,
                                              UnitOfWorkStatus.Started,
                                              UnitOfWorkStatus.Committed,
                                              UnitOfWorkStatus.RolledBack));
        }
    }

    /**
     * Called when the {@link UnitOfWork} is started.<br>
     * Here any unit of work related resources (e.g. JDBI handle) can be created
     */
    protected void onStart() {
    }

    /**
     * Called on clean up (e.g. after commit/rollback) of the {@link UnitOfWork}.<br>
     * Here any unit of work related resources (e.g. JDBI handle) created in {@link #onStart()} can be closed/cleaned-up
     */
    protected void onCleanup() {
    }

    void cleanup() {
        log.trace("Cleaning up");
        try {
            onCleanup();
        } catch (Exception e) {
            log.error("Failed to cleanup", e);
        } finally {
            unitOfWorkLifecycleCallbackResources.clear();
            resourcesRegisteredSinceSavepoint.clear();
        }
    }

    /**
     * For a specialization that supports savepoints: a savepoint was taken in the transaction
     *
     * @param name the name of the savepoint
     */
    protected void savepointTaken(String name) {
        resourcesRegisteredSinceSavepoint.savepoint(name);
    }

    /**
     * For a specialization that supports savepoints: the transaction was rolled back to a savepoint. The resources
     * registered since it was taken are no longer part of this {@link UnitOfWork}, and a {@link #markAsRollbackOnly(Throwable)}
     * since it was taken no longer applies. A rollback-only flag set on the Spring transaction itself, as a failing inner
     * {@code @Transactional} method sets, is not taken back
     *
     * @param name the name of the savepoint
     */
    protected void rolledBackToSavepoint(String name) {
        LifecycleCallbackResources.unregister(unitOfWorkLifecycleCallbackResources, resourcesRegisteredSinceSavepoint.rollbackTo(name));
        if (status == UnitOfWorkStatus.MarkedForRollbackOnly && resourcesRegisteredSinceSavepoint.takeBackRollbackOnlyMark()) {
            log.debug("UnitOfWork is no longer marked for Rollback Only: it was marked after savepoint '{}', which it was rolled back to: {}", name, info());
            status = UnitOfWorkStatus.Started;
            causeOfRollback = null;
        }
    }

    /**
     * For a specialization that supports savepoints: a savepoint was released
     *
     * @param name the name of the savepoint
     */
    protected void savepointReleased(String name) {
        resourcesRegisteredSinceSavepoint.release(name);
    }

    @Override
    public void commit() {
        if (status == UnitOfWorkStatus.Started && manuallyStartedSpringTransaction.isPresent()) {
            if (manuallyStartedSpringTransaction.get().isCompleted()) {
                log.warn("Cannot commit the already COMPLETED manually managed Spring Transaction, associated with this UnitOfWork: {}", info());
            } else if (manuallyStartedSpringTransaction.get().isRollbackOnly()) {
                // Typically a transactional participant - an inner @Transactional method or TransactionTemplate - failed,
                // and marked the transaction rollback-only, even if its caller caught the exception. The transaction can't
                // commit, but it must still be completed: handing it to the transaction manager's commit makes Spring roll
                // it back, unbind its resources from the thread and run the synchronizations (which complete this UnitOfWork
                // as RolledBack) - and, as for any Spring transaction a participant marked rollback-only, throw an
                // UnexpectedRollbackException, so the caller learns its work was discarded rather than believing it committed.
                // Only logging here left the transaction, its connection and this UnitOfWork bound to the thread, to be
                // joined by whatever ran on it next
                log.debug("Rolling back the MARKED FOR ROLLBACK ONLY manually managed Spring Transaction associated with this UnitOfWork: {}", info());
                unitOfWorkFactory.transactionManager.commit(manuallyStartedSpringTransaction.get());
            } else {
                log.debug("Committing the manually managed Spring Transaction associated with this UnitOfWork: {}", info());
                unitOfWorkFactory.transactionManager.commit(manuallyStartedSpringTransaction.get());
            }
        } else if (status == UnitOfWorkStatus.MarkedForRollbackOnly) {
            log.debug("Rolling back UnitOfWork with status {}: {}", status, info());
            unitOfWorkFactory.transactionManager.rollback(manuallyStartedSpringTransaction.get());
        } else {
            log.debug("Ignoring call to commit for the fully Spring managed Transaction associated with UnitOfWork with status {}: {}", status, info());
        }
    }

    @Override
    public void rollback(Throwable cause) {
        causeOfRollback = cause != null ? cause : causeOfRollback;
        var correctStatus = status == UnitOfWorkStatus.Started || status == UnitOfWorkStatus.MarkedForRollbackOnly;
        if (correctStatus && manuallyStartedSpringTransaction.isPresent()) {
            if (manuallyStartedSpringTransaction.get().isCompleted()) {
                final String description = msg("Skipping rolling back the already COMPLETED manually managed Spring Transaction associated with UnitOfWork with status {}{}: {}", status, causeOfRollback != null ? " due to " + causeOfRollback.getMessage() : "", info());
                if (log.isTraceEnabled()) {
                    log.trace(description, causeOfRollback);
                } else {
                    log.debug(description);
                }
            } else {
                final String description = msg("Rolling back the manually managed Spring Transaction associated with UnitOfWork with status {}{}: {}", status, causeOfRollback != null ? " due to " + causeOfRollback.getMessage() : "", info());
                if (log.isTraceEnabled()) {
                    log.trace(description, causeOfRollback);
                } else {
                    log.debug(description);
                }
                unitOfWorkFactory.transactionManager.rollback(manuallyStartedSpringTransaction.get());
            }
        } else {
            log.debug(msg("Ignoring call to rollback the fully Spring Managed Transaction associated with UnitOfWork with status {}: {}", status, info()), causeOfRollback);
        }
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
        if (status == UnitOfWorkStatus.Started && manuallyStartedSpringTransaction.isPresent()) {
            final String description = msg("Marking the manually managed Spring Transaction associated with this UnitOfWork for Rollback Only {}: {}", cause != null ? "due to " + cause.getMessage() : "", info());
            if (log.isTraceEnabled()) {
                log.trace(description, cause);
            } else {
                log.debug(description);
            }

            status = UnitOfWorkStatus.MarkedForRollbackOnly;
            resourcesRegisteredSinceSavepoint.markedRollbackOnly();
            causeOfRollback = cause;
        } else {
            log.debug("Ignoring call to mark the fully Spring Managed Transaction, associated with this UnitOfWork, as rollbackOnly. Current UnitOfWork status {}: {}", status, info());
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
}
