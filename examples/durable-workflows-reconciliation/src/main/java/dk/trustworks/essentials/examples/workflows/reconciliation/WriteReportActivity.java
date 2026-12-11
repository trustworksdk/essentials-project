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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory;
import dk.trustworks.essentials.components.workflows.activity.*;

import java.util.stream.Collectors;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 9: writes the import report, in the unit of work that records the step's completion. The report id is the
 * workflow id and the step id, so each report step writes one report.
 */
@WorkflowActivity(value = "Reconciliation.WriteReport", transactional = true)
public final class WriteReportActivity implements Activity<WriteReport, ReportWritten> {
    private final EventStoreManagedUnitOfWorkFactory unitOfWorkFactory;

    public WriteReportActivity(EventStoreManagedUnitOfWorkFactory unitOfWorkFactory) {
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
    }

    @Override
    public ReportWritten execute(WriteReport request, ActivityContext ctx) {
        var reportId = ctx.workflowId() + ":" + ctx.stepId();
        unitOfWorkFactory.getRequiredUnitOfWork().handle()
                         .createUpdate("INSERT INTO recon_reports (report_id, workflow_id, outcome, chunks_applied, chunks_not_applied, note) " +
                                       "VALUES (:id, :wf, :outcome, :applied, :notApplied, :note) ON CONFLICT (report_id) DO NOTHING")
                         .bind("id", reportId)
                         .bind("wf", ctx.workflowId().toString())
                         .bind("outcome", request.outcome().name())
                         .bind("applied", request.chunksApplied())
                         .bind("notApplied", request.chunksNotApplied().stream().map(String::valueOf).collect(Collectors.joining(",")))
                         .bind("note", request.note())
                         .execute();
        return new ReportWritten(reportId);
    }
}
