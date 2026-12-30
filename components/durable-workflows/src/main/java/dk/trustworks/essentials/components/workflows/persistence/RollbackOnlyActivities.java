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
package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateEventStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.operations.AppendToStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.components.workflows.activity.RollbackOnlyAppendRefusedException;
import dk.trustworks.essentials.shared.interceptor.InterceptorOrder;

import java.util.*;
import java.util.concurrent.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Decision G50: a rollback-only activity runs in a unit of work of its own, on a thread of its own that the transition
 * thread joins, and that unit of work is always rolled back. A savepoint in the transition's unit of work is not enough:
 * an aggregate repository appends in {@code beforeCommit}, which would fire at the transition's commit.
 * <p>
 * Registered once per engine as an {@link EventStoreInterceptor} running before every other one, it refuses every
 * append in such a unit of work before the append draws a {@code global_order}: an append rolled back after drawing one
 * leaves a hole that subscribers wait on. The attempt then fails with the refusal, also when the activity caught it.
 * While it runs, the activity holds a second pooled connection.
 */
@InterceptorOrder(Integer.MIN_VALUE)
final class RollbackOnlyActivities implements EventStoreInterceptor {
    /** A unit of work by identity */
    private record Key(UnitOfWork unitOfWork) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && key.unitOfWork == unitOfWork;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(unitOfWork);
        }
    }

    /** One running rollback-only attempt; {@code refusal} is the first append it tried */
    private static final class Run {
        private final String                             activityType;
        private volatile RollbackOnlyAppendRefusedException refusal;

        private Run(String activityType) {
            this.activityType = activityType;
        }
    }

    /**
     * The outcome of a rollback-only attempt: its result, or the exception it failed with (the refusal of its first
     * append when there was one, whatever the activity did after it)
     */
    record Result(Object result, Exception failure) {
    }

    private final EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory;
    private final Map<Key, Run>                                      running = new ConcurrentHashMap<>();

    RollbackOnlyActivities(EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory) {
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
    }

    /**
     * Runs {@code activity} on a new virtual thread in a new unit of work that is rolled back afterwards, and waits for
     * it. An {@link Error} from the activity is rethrown here.
     *
     * @param causedBy the {@code ActivityScheduled} event, bound as the {@link CausationContext} of the activity
     */
    Result run(String activityType, Optional<EventId> causedBy, Callable<Object> activity) {
        var outcome = new CompletableFuture<Result>();
        var thread = Thread.ofVirtual().name("wf-rollback-only-" + activityType).start(() -> {
            try {
                outcome.complete(runInOwnUnitOfWork(activityType, causedBy, activity));
            } catch (Throwable t) {
                outcome.completeExceptionally(t);
            }
        });
        try {
            return outcome.get();
        } catch (InterruptedException e) {
            thread.interrupt();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for rollback-only activity '" + activityType + "'", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Rollback-only activity '" + activityType + "' could not run", e.getCause());
        }
    }

    private Result runInOwnUnitOfWork(String activityType, Optional<EventId> causedBy, Callable<Object> activity) {
        var unitOfWork = unitOfWorkFactory.getOrCreateNewUnitOfWork();
        var key = new Key(unitOfWork);
        var run = new Run(activityType);
        running.put(key, run);
        Object result = null;
        Exception failure = null;
        try {
            result = CausationContext.where(causedBy).call(activity::call);
        } catch (Exception e) {
            failure = e;
        } finally {
            running.remove(key);
            unitOfWork.rollback();
        }
        if (run.refusal != null) {
            return new Result(null, run.refusal);
        }
        return new Result(result, failure);
    }

    @Override
    public <ID> AggregateEventStream<ID> intercept(AppendToStream<ID> operation,
                                                    EventStoreInterceptorChain<AppendToStream<ID>, AggregateEventStream<ID>> chain) {
        if (!running.isEmpty()) {
            var current = unitOfWorkFactory.getCurrentUnitOfWork();
            if (current.isPresent()) {
                var run = running.get(new Key(current.get()));
                if (run != null) {
                    var refusal = new RollbackOnlyAppendRefusedException(
                            "Rollback-only activity '" + run.activityType + "' tried to append to aggregate type '" + operation.getAggregateType() +
                            "'. Its unit of work is always rolled back, and an append rolled back after drawing a global_order leaves a hole " +
                            "that subscribers wait on, so the append is refused. Defer the append to the commit (StatefulAggregateRepository) of a " +
                            "later transactional step, or append in a transactional step");
                    if (run.refusal == null) {
                        run.refusal = refusal;
                    }
                    throw refusal;
                }
            }
        }
        return chain.proceed();
    }
}
