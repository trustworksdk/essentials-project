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

package dk.trustworks.essentials.examples.workflows.reconciliation.baseline;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateEventStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.operations.AppendToStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import dk.trustworks.essentials.shared.interceptor.InterceptorOrder;
import org.jdbi.v3.core.Handle;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The baseline's dry run (step 4): runs a function in a unit of work of its own, on a virtual thread of its own (the
 * queue handler's thread already has a unit of work bound, which a nested one would join), and always rolls it back.
 * Registered as an {@link EventStoreInterceptor} running first, it refuses any append made in such a unit of work
 * before the append draws a {@code global_order}: an append rolled back after drawing one would leave a hole that the
 * account view waits on. The same approach as the workflow engine's rollback-only activities, written by hand.
 */
@InterceptorOrder(Integer.MIN_VALUE)
final class RollbackOnlyPreviews implements EventStoreInterceptor {
    private final EventStoreManagedUnitOfWorkFactory unitOfWorkFactory;
    private final Set<UnitOfWork>                    running = ConcurrentHashMap.newKeySet();

    RollbackOnlyPreviews(EventStoreManagedUnitOfWorkFactory unitOfWorkFactory) {
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
    }

    /**
     * Waits for the dry run without a time limit, so everything its thread can fail with, opening the unit of work and
     * rolling it back included, must complete {@code outcome}
     */
    <R> R run(Function<Handle, R> dryRun) {
        var outcome = new CompletableFuture<R>();
        var thread = Thread.ofVirtual().name("recon-baseline-preview").start(() -> {
            try {
                outcome.complete(runInOwnUnitOfWork(dryRun));
            } catch (Throwable t) {
                outcome.completeExceptionally(t);
            }
        });
        try {
            return outcome.get();
        } catch (InterruptedException e) {
            thread.interrupt();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for a dry run", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new IllegalStateException("The dry run failed", e.getCause());
        }
    }

    private <R> R runInOwnUnitOfWork(Function<Handle, R> dryRun) {
        var unitOfWork = unitOfWorkFactory.getOrCreateNewUnitOfWork();
        running.add(unitOfWork);
        try {
            return dryRun.apply(unitOfWork.handle());
        } finally {
            running.remove(unitOfWork);
            unitOfWork.rollback();
        }
    }

    @Override
    public <ID> AggregateEventStream<ID> intercept(AppendToStream<ID> operation, EventStoreInterceptorChain<AppendToStream<ID>, AggregateEventStream<ID>> chain) {
        if (!running.isEmpty() && unitOfWorkFactory.getCurrentUnitOfWork().filter(running::contains).isPresent()) {
            throw new IllegalStateException("A dry run tried to append to '" + operation.getAggregateType() + "'; its unit of work is always rolled back");
        }
        return chain.proceed();
    }
}
