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

import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 7: applies one chunk's commands, in the unit of work that also records the step's completion, so the apply
 * happens exactly once with the workflow's progress. When any account is no longer at the event order the preview
 * saw, nothing is changed and the chunk is reported as drifted. A change landing between the load and the commit
 * fails the append optimistically; the attempt is retried and then reports the drift.
 */
@WorkflowActivity(value = "Reconciliation.ApplyChunk", transactional = true, maxConcurrent = 4)
public final class ApplyChunkActivity implements Activity<ApplyChunk, ChunkApplied> {
    private final StatefulAggregateRepository<String, AccountEvent, Account> accounts;
    private final EventStoreManagedUnitOfWorkFactory                         unitOfWorkFactory;

    public ApplyChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                              EventStoreManagedUnitOfWorkFactory unitOfWorkFactory) {
        this.accounts = requireNonNull(accounts, "No accounts provided");
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
    }

    @Override
    public ChunkApplied execute(ApplyChunk request, ActivityContext ctx) {
        var workflowId = ctx.workflowId().toString();
        var handle     = unitOfWorkFactory.getRequiredUnitOfWork().handle();
        var commands   = StagingCommands.chunk(handle, workflowId, request.chunk());
        var loaded     = new ArrayList<Account>(commands.size());
        for (var command : commands) {
            var account  = accounts.load(command.accountId());
            var expected = request.expectedEventOrders().get(command.accountId());
            if (expected == null || account.eventOrderOfLastRehydratedEvent().longValue() != expected) {
                return new ChunkApplied(request.chunk(), true);
            }
            loaded.add(account);
        }
        for (int i = 0; i < commands.size(); i++) {
            var command = commands.get(i);
            var account = loaded.get(i);
            account.adjust(command.cashDelta(), command.positionDeltas(), StagingCommands.reference(workflowId, command.commandNo()));
            StagingCommands.markApplied(handle, workflowId, command.commandNo(), account.eventOrderOfLastAppliedEvent().longValue());
        }
        return new ChunkApplied(request.chunk(), false);
    }
}
