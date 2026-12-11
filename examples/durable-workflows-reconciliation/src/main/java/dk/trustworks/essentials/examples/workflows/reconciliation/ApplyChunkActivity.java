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
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;

import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 7: applies one chunk's commands, in the unit of work that also records the step's completion, so the apply
 * happens exactly once with the workflow's progress.
 * <p>
 * Drift is checked before anything is appended: one statement locks the event log's stream head row of every account
 * in the chunk ({@code SELECT ... FOR UPDATE}, in account order) and compares each head's event order with the one
 * the preview saw. When any account moved, nothing is changed and the chunk is reported as drifted, without drawing a
 * {@code global_order}. Otherwise the locks are held until the unit of work commits, so no other writer can move one of
 * these accounts in between: a concurrent append waits and then loses its own optimistic check, which draws no
 * {@code global_order} either. Without the lock the appends at commit would be checked one account at a time, and an
 * account changed late in the chunk would roll back the appends already made to the accounts before it, leaving one
 * {@code global_order} hole per rolled-back event (each hole holds back every {@code CONTIGUOUS} subscriber of
 * {@code Accounts} until the reader resolves it).
 */
@WorkflowActivity(value = "Reconciliation.ApplyChunk", transactional = true, maxConcurrent = 4)
public final class ApplyChunkActivity implements Activity<ApplyChunk, ChunkApplied> {
    private final StatefulAggregateRepository<String, AccountEvent, Account> accounts;
    private final EventStoreManagedUnitOfWorkFactory                         unitOfWorkFactory;
    private final String                                                     lockHeads;
    private final ReconciliationFaults                                       faults;

    /**
     * @param accounts          the account repository
     * @param unitOfWorkFactory the unit of work factory the workflow engine runs the activity in
     * @param accountHeadTable  the event log's stream head table of {@link Account#AGGREGATE_TYPE}
     *                          ({@code EventLogAggregateEventStreamConfiguration.tables.headTable()})
     */
    public ApplyChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                              EventStoreManagedUnitOfWorkFactory unitOfWorkFactory,
                              String accountHeadTable) {
        this(accounts, unitOfWorkFactory, accountHeadTable, ReconciliationFaults.NONE);
    }

    /**
     * For the fault gate (test sources), which places crashes through {@link ReconciliationFaults#applied}
     */
    ApplyChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                       EventStoreManagedUnitOfWorkFactory unitOfWorkFactory,
                       String accountHeadTable,
                       ReconciliationFaults faults) {
        this.faults = requireNonNull(faults, "No faults provided");
        this.accounts = requireNonNull(accounts, "No accounts provided");
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        PostgresqlUtil.checkIsValidTableOrColumnName(requireNonNull(accountHeadTable, "No accountHeadTable provided"));
        this.lockHeads = "SELECT aggregate_id, version FROM " + accountHeadTable + " WHERE aggregate_id = ANY(:ids) ORDER BY aggregate_id FOR UPDATE";
    }

    @Override
    public ChunkApplied execute(ApplyChunk request, ActivityContext ctx) {
        var workflowId = ctx.workflowId().toString();
        var handle     = unitOfWorkFactory.getRequiredUnitOfWork().handle();
        var commands   = StagingCommands.chunk(handle, workflowId, request.chunk());
        var ids        = commands.stream().map(LineMatcher.AccountCommand::accountId).distinct().toArray(String[]::new);
        // The head row's version is the stream's last event order; locked in account order, so two applies never deadlock
        var heads = new HashMap<String, Long>(ids.length * 2);
        handle.createQuery(lockHeads)
              .bindArray("ids", String.class, (Object[]) ids)
              .map((rs, c) -> Map.entry(rs.getString(1), rs.getLong(2)))
              .forEach(e -> heads.put(e.getKey(), e.getValue()));
        for (var id : ids) {
            var expected = request.expectedEventOrders().get(id);
            if (expected == null || !expected.equals(heads.get(id))) {
                return new ChunkApplied(request.chunk(), true);
            }
        }
        for (var command : commands) {
            var account = accounts.load(command.accountId());
            if (account.eventOrderOfLastRehydratedEvent().longValue() != request.expectedEventOrders().get(command.accountId())) {
                // Cannot happen while the head rows are locked; reported as drift rather than appended over
                return new ChunkApplied(request.chunk(), true);
            }
            account.adjust(command.cashDelta(), command.positionDeltas(), StagingCommands.reference(workflowId, command.commandNo()));
            StagingCommands.markApplied(handle, workflowId, command.commandNo(), account.eventOrderOfLastAppliedEvent().longValue());
        }
        faults.applied(ctx.workflowId(), request.chunk(), unitOfWorkFactory.getRequiredUnitOfWork());
        return new ChunkApplied(request.chunk(), false);
    }
}
