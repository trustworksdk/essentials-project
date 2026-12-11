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

import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;

import java.math.BigDecimal;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 4: a dry run of one chunk's commands against the accounts, in a rollback-only unit of work. Records the event
 * order each account was at, so the apply can tell when an account changed in between (drift). Nothing is appended:
 * the adjusted accounts are discarded with the rollback.
 */
@WorkflowActivity(value = "Reconciliation.PreviewChunk", transactional = true, rollbackOnly = true, maxConcurrent = 4)
public final class PreviewChunkActivity implements Activity<PreviewChunk, ChunkPreview> {
    private final StatefulAggregateRepository<String, AccountEvent, Account> accounts;
    private final EventStoreManagedUnitOfWorkFactory                         unitOfWorkFactory;
    private final ReconciliationFaults                                       faults;

    public PreviewChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                                EventStoreManagedUnitOfWorkFactory unitOfWorkFactory) {
        this(accounts, unitOfWorkFactory, ReconciliationFaults.NONE);
    }

    /** For the fault gate (test sources), which places crashes through {@link ReconciliationFaults} */
    PreviewChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                         EventStoreManagedUnitOfWorkFactory unitOfWorkFactory,
                         ReconciliationFaults faults) {
        this.accounts = requireNonNull(accounts, "No accounts provided");
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        this.faults = requireNonNull(faults, "No faults provided");
    }

    @Override
    public ChunkPreview execute(PreviewChunk request, ActivityContext ctx) {
        var preview = ReconciliationSteps.preview(accounts, unitOfWorkFactory.getRequiredUnitOfWork().handle(), ctx.workflowId().toString(), request.chunk());
        faults.previewed(ctx.workflowId(), request.chunk());
        return preview;
    }
}
