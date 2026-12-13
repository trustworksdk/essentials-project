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

package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.eventlog.processor.EventLogEventStore;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;

import java.util.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.eventlog.processor.EventLogAggregateEventStreamConfiguration;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import org.springframework.stereotype.Component;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 7: applies one chunk's commands, in the unit of work that also records the step's completion, so the apply
 * happens exactly once with the workflow's progress.
 * <p>
 * Drift is checked before anything is appended: {@code EventLogEventStore.lockStreamHeads} locks the stream head of
 * every account in the chunk (in account order) and compares each head's event order with the one
 * the preview saw. When any account moved, nothing is changed and the chunk is reported as drifted, without drawing a
 * {@code global_order}. Otherwise the locks are held until the unit of work commits, so no other writer can move one of
 * these accounts in between: a concurrent append waits and then loses its own optimistic check, which draws no
 * {@code global_order} either. Without the lock the appends at commit would be checked one account at a time, and an
 * account changed late in the chunk would roll back the appends already made to the accounts before it, leaving one
 * {@code global_order} hole per rolled-back event (each hole holds back every {@code CONTIGUOUS} subscriber of
 * {@code Accounts} until the reader resolves it).
 */
@Component
@WorkflowActivity(value = "Reconciliation.ApplyChunk", transactional = true, maxConcurrent = 4)
public class ApplyChunkActivity implements Activity<ApplyChunk, ChunkApplied> {
    private final StatefulAggregateRepository<String, AccountEvent, Account> accounts;
    private final EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork>  unitOfWorkFactory;
    private final EventLogEventStore                                         eventStore;

    /**
     * @param accounts          the account repository (registers {@link Account#AGGREGATE_TYPE} with the event store, so it comes first)
     * @param unitOfWorkFactory the unit of work factory the workflow engine runs the activity in
     * @param eventStore        the event store; must be the event log's {@link EventLogEventStore}, which locks the stream heads
     */
    public ApplyChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                              EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory,
                              ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore) {
        this.accounts = requireNonNull(accounts, "No accounts provided");
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        // The starter declares the event store bean as ConfigurableEventStore; locking stream heads is the event log's
        if (!(requireNonNull(eventStore, "No eventStore provided") instanceof EventLogEventStore eventLogEventStore)) {
            throw new IllegalStateException("ApplyChunkActivity needs the event log's EventLogEventStore, got " + eventStore.getClass().getName());
        }
        this.eventStore = eventLogEventStore;
    }

    @Override
    public ChunkApplied execute(ApplyChunk request, ActivityContext ctx) {
        var handle = unitOfWorkFactory.getRequiredUnitOfWork().handle();
        boolean applied = ReconciliationSteps.apply(accounts, eventStore, handle, ctx.workflowId().toString(), request.chunk(), request.expectedEventOrders());
        return new ChunkApplied(request.chunk(), !applied);
    }
}
