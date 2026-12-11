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

package dk.trustworks.essentials.components.workflows.examples.reconciliation;

import dk.trustworks.essentials.components.workflows.activity.*;

import static dk.trustworks.essentials.components.workflows.examples.reconciliation.ReconciliationMessages.*;

/**
 * E1's activities, as signatures. Their bodies are built with the E1 examples module in phase 5.
 */
final class ReconciliationActivities {
    private ReconciliationActivities() {
    }

    /** Long-running: heartbeats every 10 000 lines with a {@link ParseCheckpoint}. */
    @WorkflowActivity("Reconciliation.ParseFile")
    static final class ParseFileActivity implements Activity<ParseFile, Parsed> {
        public Parsed execute(ParseFile request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }

    @WorkflowActivity("Reconciliation.MatchLines")
    static final class MatchLinesActivity implements Activity<MatchLines, Matched> {
        public Matched execute(MatchLines request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }

    /** The domain dry-run: always rolled back, event-log appends refused. */
    @WorkflowActivity(value = "Reconciliation.PreviewChunk", transactional = true, rollbackOnly = true, maxConcurrent = 4)
    static final class PreviewChunkActivity implements Activity<PreviewChunk, ChunkPreview> {
        public ChunkPreview execute(PreviewChunk request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }

    /** Exactly once with the workflow's progress; appends with the preview's expected event orders. */
    @WorkflowActivity(value = "Reconciliation.ApplyChunk", transactional = true, maxConcurrent = 4)
    static final class ApplyChunkActivity implements Activity<ApplyChunk, ChunkApplied> {
        public ChunkApplied execute(ApplyChunk request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }

    @WorkflowActivity("Reconciliation.Escalate")
    static final class EscalateActivity implements Activity<Escalate, Escalated> {
        public Escalated execute(Escalate request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }

    /** Throws a retryable exception until the account view has caught up. */
    @WorkflowActivity("Reconciliation.AwaitAccountView")
    static final class AwaitAccountViewActivity implements Activity<AwaitAccountView, ViewCaughtUp> {
        public ViewCaughtUp execute(AwaitAccountView request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }

    @WorkflowActivity(value = "Reconciliation.WriteReport", transactional = true)
    static final class WriteReportActivity implements Activity<WriteReport, ReportWritten> {
        public ReportWritten execute(WriteReport request, ActivityContext ctx) {
            throw new UnsupportedOperationException("Built in phase 5");
        }
    }
}
