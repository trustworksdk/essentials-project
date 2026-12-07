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

package dk.trustworks.essentials.components.eventsourced.aggregates.snapshot;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventOrder;
import dk.trustworks.essentials.shared.collections.Lists;
import org.slf4j.*;

import java.util.*;
import java.util.concurrent.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;


/**
 * Delegating {@link AggregateSnapshotRepository} which directly delegates all operations to the provided <code>delegateRepository</code>,
 * except for {@link AggregateSnapshotRepository#aggregateUpdated(Object, AggregateEventStream)}, {@link AggregateSnapshotRepository#deleteSnapshots(AggregateType, Object, Class, List)}, which are performed asynchronously in the background.<br>
 * This ensures that expensive update/clean-up for aggregate snapshots in the database don't affect aggregate persistence performance.
 * <p>
 * The background work runs on the {@link Executor} passed to {@link #delegateTo(AggregateSnapshotRepository, Executor)}, or by default on
 * one new virtual thread per operation, named {@code delayed-aggregate-snapshot}, at most {@code availableProcessors - 1} (at least 1) of
 * them running the delegate at once per instance, so a burst cannot take every database connection. There is no pool: nothing to shut
 * down, and nothing left running once the operations are done. It never runs on {@code ForkJoinPool.commonPool()}, where blocking
 * database calls would starve every other user of that pool. A failing background operation, or one the executor rejects, is logged at
 * ERROR and never reaches the caller.
 */
public class DelayedAddAndDeleteAggregateSnapshotDelegate implements AggregateSnapshotRepository {
    private static final Logger log = LoggerFactory.getLogger(DelayedAddAndDeleteAggregateSnapshotDelegate.class);

    private final AggregateSnapshotRepository delegateRepository;
    private final Executor                    executor;

    public static AggregateSnapshotRepository delegateTo(AggregateSnapshotRepository delegateRepository) {
        return new DelayedAddAndDeleteAggregateSnapshotDelegate(delegateRepository);
    }

    /**
     * @param delegateRepository the repository the operations are delegated to
     * @param executor           runs the delayed operations; owned by the caller, who shuts it down
     */
    public static AggregateSnapshotRepository delegateTo(AggregateSnapshotRepository delegateRepository, Executor executor) {
        return new DelayedAddAndDeleteAggregateSnapshotDelegate(delegateRepository, executor);
    }

    /** Runs the delayed operations on bounded virtual threads, see the class javadoc */
    public DelayedAddAndDeleteAggregateSnapshotDelegate(AggregateSnapshotRepository delegateRepository) {
        this(delegateRepository, boundedVirtualThreads(Math.max(1, Runtime.getRuntime().availableProcessors() - 1)));
    }

    /**
     * @param delegateRepository the repository the operations are delegated to
     * @param executor           runs the delayed operations; owned by the caller, who shuts it down
     */
    public DelayedAddAndDeleteAggregateSnapshotDelegate(AggregateSnapshotRepository delegateRepository, Executor executor) {
        this.delegateRepository = requireNonNull(delegateRepository, "No delegateRepository provided");
        this.executor = requireNonNull(executor, "No executor provided");
        log.info("Delegating to {}", delegateRepository);
    }

    @Override
    public <ID, AGGREGATE_IMPL_TYPE> Optional<AggregateSnapshot<ID, AGGREGATE_IMPL_TYPE>> loadSnapshot(AggregateType aggregateType, ID aggregateId, Class<AGGREGATE_IMPL_TYPE> aggregateImplType) {
        return delegateRepository.loadSnapshot(aggregateType, aggregateId, aggregateImplType);
    }

    @Override
    public <ID, AGGREGATE_IMPL_TYPE> Optional<AggregateSnapshot<ID, AGGREGATE_IMPL_TYPE>> loadSnapshot(AggregateType aggregateType, ID aggregateId, EventOrder withLastIncludedEventOrderLessThanOrEqualTo, Class<AGGREGATE_IMPL_TYPE> aggregateImplType) {
        return delegateRepository.loadSnapshot(aggregateType, aggregateId, withLastIncludedEventOrderLessThanOrEqualTo, aggregateImplType);
    }

    @Override
    public <ID, AGGREGATE_IMPL_TYPE> List<AggregateSnapshot<ID, AGGREGATE_IMPL_TYPE>> loadAllSnapshots(AggregateType aggregateType, ID aggregateId, Class<AGGREGATE_IMPL_TYPE> aggregateImplType, boolean includeSnapshotPayload) {
        return delegateRepository.loadAllSnapshots(aggregateType, aggregateId, aggregateImplType, includeSnapshotPayload);
    }

    @Override
    public <ID, AGGREGATE_IMPL_TYPE> void aggregateUpdated(AGGREGATE_IMPL_TYPE aggregate, AggregateEventStream<ID> persistedEvents) {
        runDelayed("aggregateUpdated", persistedEvents.aggregateType(), persistedEvents.aggregateId(), () -> {
            log.debug("[{}:{}] Delegating aggregateUpdated for '{}' and last_included_event_order {}",
                      persistedEvents.aggregateType(),
                      persistedEvents.aggregateId(),
                      aggregate.getClass().getName(),
                      Lists.last(persistedEvents.eventList()).get().eventOrder());
            delegateRepository.aggregateUpdated(aggregate, persistedEvents);
        });
    }

    @Override
    public <AGGREGATE_IMPL_TYPE> void deleteAllSnapshots(Class<AGGREGATE_IMPL_TYPE> ofAggregateImplementationType) {
        delegateRepository.deleteAllSnapshots(ofAggregateImplementationType);
    }

    @Override
    public <ID, AGGREGATE_IMPL_TYPE> void deleteSnapshots(AggregateType aggregateType, ID aggregateId, Class<AGGREGATE_IMPL_TYPE> withAggregateImplementationType) {
        delegateRepository.deleteSnapshots(aggregateType, aggregateId, withAggregateImplementationType);
    }

    @Override
    public <ID, AGGREGATE_IMPL_TYPE> void deleteSnapshots(AggregateType aggregateType, ID aggregateId, Class<AGGREGATE_IMPL_TYPE> withAggregateImplementationType, List<EventOrder> snapshotEventOrdersToDelete) {
        runDelayed("deleteSnapshots", aggregateType, aggregateId, () -> {
            log.debug("[{}:{}] Delegating deleteSnapshots for '{}' and snapshotEventOrdersToDelete: {}",
                      aggregateType,
                      aggregateId,
                      withAggregateImplementationType.getName(),
                      snapshotEventOrdersToDelete);
            delegateRepository.deleteSnapshots(aggregateType, aggregateId, withAggregateImplementationType, snapshotEventOrdersToDelete);
        });
    }

    /** Hands the operation to the executor; its failure, or the executor's refusal, is logged and never reaches the caller */
    private void runDelayed(String operation, AggregateType aggregateType, Object aggregateId, Runnable work) {
        try {
            executor.execute(() -> {
                try {
                    work.run();
                } catch (Throwable e) {
                    log.error("[{}:{}] Delayed {} failed", aggregateType, aggregateId, operation, e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.error("[{}:{}] Delayed {} was rejected by the executor and is skipped", aggregateType, aggregateId, operation, e);
        }
    }

    /**
     * @param maxConcurrent the most operations running at once; the rest wait, each on its own (cheap) virtual thread
     * @return an executor starting a virtual thread per operation, which waits for one of {@code maxConcurrent} permits before running it
     */
    static Executor boundedVirtualThreads(int maxConcurrent) {
        var permits = new Semaphore(maxConcurrent);
        var threads = Thread.ofVirtual().name("delayed-aggregate-snapshot");
        return work -> threads.start(() -> {
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while waiting to run a delayed snapshot operation; it is skipped");
                return;
            }
            try {
                work.run();
            } finally {
                permits.release();
            }
        });
    }
}
