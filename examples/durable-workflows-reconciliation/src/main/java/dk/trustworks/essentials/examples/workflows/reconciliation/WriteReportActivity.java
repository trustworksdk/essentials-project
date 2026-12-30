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

import dk.trustworks.essentials.components.workflows.activity.*;

import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.stereotype.Component;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 9: writes the import report, in the unit of work that records the step's completion. The report id is the
 * workflow id and the step id, so each report step writes one report.
 */
@Component
@WorkflowActivity(value = "Reconciliation.WriteReport", transactional = true)
public class WriteReportActivity implements Activity<WriteReport, ReportWritten> {
    private final JdbcOperations jdbc;

    public WriteReportActivity(JdbcOperations jdbc) {
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
    }

    @Override
    public ReportWritten execute(WriteReport request, ActivityContext ctx) {
        var reportId = ctx.workflowId() + ":" + ctx.stepId();
        ReconciliationSteps.writeReport(jdbc, reportId, ctx.workflowId().toString(), request);
        return new ReportWritten(reportId);
    }
}
