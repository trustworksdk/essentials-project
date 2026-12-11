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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.dsl.*;
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Version 2 of E1, as an application ships one: its own class, a copy of version 1's {@code run} in which step 3 is
 * recorded as {@code match-lines} (was {@code match}) and step 6's signal wait, with its timer, as
 * {@code approval-v2} (was {@code approval}). Everything else is version 1's, so {@link #UPGRADE} renames exactly those
 * two ids. Registered next to version 1 through {@link ReconciliationApp.Builder#registry(java.util.function.Consumer)};
 * new starts then get this version, running instances stay on version 1 until they are upgraded.
 */
final class ReconciliationImportV2 extends StepWorkflow<ImportFile, ImportReport> {
    static final String MATCH    = "match-lines";
    static final String APPROVAL = "approval-v2";

    static final WorkflowType VERSION_1 = WorkflowType.of("ReconciliationImport", 1);
    static final WorkflowType VERSION_2 = WorkflowType.of("ReconciliationImport", 2);

    /** Moves a version 1 instance onto version 2, renaming the two step ids */
    static final WorkflowUpgrade UPGRADE = new WorkflowUpgrade() {
        @Override
        public WorkflowType from() {
            return VERSION_1;
        }

        @Override
        public WorkflowType to() {
            return VERSION_2;
        }

        @Override
        public StepIdMap stepIds() {
            return StepIdMap.builder().rename("match", MATCH).rename("approval", APPROVAL).build();
        }
    };

    private final Duration parseLeaseDuration;

    ReconciliationImportV2(Duration parseLeaseDuration) {
        this.parseLeaseDuration = requireNonNull(parseLeaseDuration, "No parseLeaseDuration provided");
    }

    /** Registers this version and its upgrade next to version 1 */
    static void register(WorkflowRegistry registry, Duration parseLeaseDuration) {
        registry.register(new ReconciliationImportV2(parseLeaseDuration)).registerUpgrade(UPGRADE);
    }

    @Override
    public WorkflowType type() {
        return VERSION_2;
    }

    @Override
    protected ImportReport run(ImportFile file, StepContext ctx) {
        // 2. Parse into staging, heartbeating with a line offset checkpoint
        var parsed = ctx.step("parse", new ParseFile(file.fileId(), file.sha256()), Parsed.class,
                              ActivityOptions.defaults().withStartToCloseTimeout(Duration.ofHours(2)).withRetry(ReconciliationImport.PARSE_RETRY)
                                             .withLeaseDuration(parseLeaseDuration));

        // 3. Match lines to accounts, build the commands; unmatched lines become breaks
        var matched = ctx.step(MATCH, new MatchLines(parsed.lineCount()), Matched.class);
        long chunks = (matched.commandCount() + ReconciliationImport.CHUNK_SIZE - 1) / ReconciliationImport.CHUNK_SIZE;

        // 4. Dry-run apply per chunk in a rollback-only unit of work
        List<ChunkPreview> previews = ctx.forEachChunk("preview", matched.commandCount(), ReconciliationImport.CHUNK_SIZE, ReconciliationImport.MAX_PARALLEL,
                                                       PreviewChunk::new, ChunkPreview.class);

        // 5. Pure checks between steps
        if (!ReconciliationImport.checksPass(file.trailer(), parsed, matched, previews)) {
            // 6. Wait for a person, escalating after 4 hours, expiring after 24
            var decision = ctx.awaitSignal(APPROVAL, ApprovalDecision.class, Duration.ofHours(4));
            if (decision.isEmpty()) {
                ctx.step("escalate", new Escalate("approval pending for 4 hours"), Escalated.class);
                decision = ctx.awaitSignal("approval-escalated", ApprovalDecision.class, Duration.ofHours(20));
            }
            if (decision.isEmpty() || decision.get() instanceof Rejected) {
                var report = ctx.step("report", new WriteReport(Outcome.REJECTED, 0, List.of(), "not approved"),
                                      ReportWritten.class);
                return new ImportReport(Outcome.REJECTED, report.reportId());
            }
        }

        // 7. Apply per chunk, exactly once with the workflow's progress; drifted chunks are previewed and checked again
        List<Long> applied = new ArrayList<>();
        try {
            Map<Long, ChunkPreview> byChunk = new HashMap<>();
            previews.forEach(p -> byChunk.put(p.chunk(), p));
            List<ChunkApplied> results = ctx.forEachChunk("apply", matched.commandCount(), ReconciliationImport.CHUNK_SIZE, ReconciliationImport.MAX_PARALLEL,
                                                          chunk -> new ApplyChunk(chunk, byChunk.get(chunk).expectedEventOrders()),
                                                          ChunkApplied.class);
            List<Long> drifted = new ArrayList<>();
            for (var r : results) {
                if (r.drifted()) drifted.add(r.chunk());
                else applied.add(r.chunk());
            }
            for (int round = 1; round <= ReconciliationImport.MAX_DRIFT_ROUNDS && !drifted.isEmpty(); round++) {
                List<Long> stillDrifted = new ArrayList<>();
                for (long chunk : drifted) {
                    var preview = ctx.step("preview#drift-" + round + "-" + chunk, new PreviewChunk(chunk), ChunkPreview.class);
                    if (preview.negativeBalanceProjected()) {
                        throw ctx.failAndCompensate("chunk " + chunk + " would project a negative balance after drift");
                    }
                    var result = ctx.step("apply#drift-" + round + "-" + chunk,
                                          new ApplyChunk(chunk, preview.expectedEventOrders()), ChunkApplied.class);
                    if (result.drifted()) stillDrifted.add(chunk);
                    else applied.add(chunk);
                }
                drifted = stillDrifted;
            }
            if (!drifted.isEmpty()) {
                return partial(ctx, chunks, applied, "chunks still drifting after " + ReconciliationImport.MAX_DRIFT_ROUNDS + " rounds");
            }
        } catch (StepFailedException e) {
            // 9. On any failure after step 7 began, the report lists exactly which chunks applied
            return partial(ctx, chunks, applied, e.getMessage());
        }

        // 8. Wait until the account view has caught up past the last apply (an activity retried until it has)
        ctx.step("await-view", new AwaitAccountView(chunks - 1), ViewCaughtUp.class,
                 ActivityOptions.defaults().withRetry(RetrySchedule.defaults().withMaxAttempts(60)));

        // 9. Report
        var report = ctx.step("report", new WriteReport(Outcome.APPLIED, applied.size(), List.of(), "applied"),
                              ReportWritten.class);
        return new ImportReport(Outcome.APPLIED, report.reportId());
    }

    private static ImportReport partial(StepContext ctx, long chunks, List<Long> applied, String note) {
        List<Long> notApplied = new ArrayList<>();
        for (long c = 0; c < chunks; c++) {
            if (!applied.contains(c)) notApplied.add(c);
        }
        var report = ctx.step("report-partial",
                              new WriteReport(Outcome.PARTIALLY_APPLIED, applied.size(), notApplied, note),
                              ReportWritten.class);
        return new ImportReport(Outcome.PARTIALLY_APPLIED, report.reportId());
    }
}
