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
import dk.trustworks.essentials.examples.workflows.reconciliation.file.MalformedReconciliationFileException;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * E1, the trade reconciliation file import, written in the step DSL (design § Verification examples, E1).
 * <p>
 * Steps 2-9 of the design's table. Step 1 (storing the file and starting the workflow) is the caller's.
 */
public final class ReconciliationImport extends StepWorkflow<ImportFile, ImportReport> {
    static final int  CHUNK_SIZE       = 1_000;
    static final int  MAX_PARALLEL     = 8;
    static final int  MAX_DRIFT_ROUNDS = 3;
    static final long MAX_BREAKS       = 50;

    /**
     * The default schedule, except that a malformed file fails the parse step at once: parsing the same bytes again
     * fails the same way
     */
    static final RetrySchedule PARSE_RETRY = RetrySchedule.defaults().withNonRetryable(MalformedReconciliationFileException.class);

    /** How long a parse attempt may go without a heartbeat before another node takes it over */
    private final Duration parseLeaseDuration;

    public ReconciliationImport() {
        this(ActivityOptions.defaults().leaseDuration());
    }

    /**
     * @param parseLeaseDuration how long a parse attempt may go without a heartbeat (checkpoint) before its lease runs out
     *                           and another node takes the attempt over from its last checkpoint
     */
    public ReconciliationImport(Duration parseLeaseDuration) {
        this.parseLeaseDuration = requireNonNull(parseLeaseDuration, "No parseLeaseDuration provided");
    }

    @Override
    public WorkflowType type() {
        return WorkflowType.of("ReconciliationImport", 1);
    }

    @Override
    protected ImportReport run(ImportFile file, StepContext ctx) {
        // 2. Parse into staging, heartbeating with a line offset checkpoint
        var parsed = ctx.step("parse", new ParseFile(file.fileId(), file.sha256()), Parsed.class,
                              ActivityOptions.defaults().withStartToCloseTimeout(Duration.ofHours(2)).withRetry(PARSE_RETRY)
                                             .withLeaseDuration(parseLeaseDuration));

        // 3. Match lines to accounts, build the commands; unmatched lines become breaks
        var matched = ctx.step("match", new MatchLines(parsed.lineCount()), Matched.class);
        long chunks = (matched.commandCount() + CHUNK_SIZE - 1) / CHUNK_SIZE;

        // 4. Dry-run apply per chunk in a rollback-only unit of work
        List<ChunkPreview> previews = ctx.forEachChunk("preview", matched.commandCount(), CHUNK_SIZE, MAX_PARALLEL,
                                                       PreviewChunk::new, ChunkPreview.class);

        // 5. Pure checks between steps
        if (!checksPass(file.trailer(), parsed, matched, previews)) {
            // 6. Wait for a person, escalating after 4 hours, expiring after 24
            var decision = ctx.awaitSignal("approval", ApprovalDecision.class, Duration.ofHours(4));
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
            List<ChunkApplied> results = ctx.forEachChunk("apply", matched.commandCount(), CHUNK_SIZE, MAX_PARALLEL,
                                                          chunk -> new ApplyChunk(chunk, byChunk.get(chunk).expectedEventOrders()),
                                                          ChunkApplied.class);
            List<Long> drifted = new ArrayList<>();
            for (var r : results) {
                if (r.drifted()) drifted.add(r.chunk());
                else applied.add(r.chunk());
            }
            for (int round = 1; round <= MAX_DRIFT_ROUNDS && !drifted.isEmpty(); round++) {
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
                return partial(ctx, chunks, applied, "chunks still drifting after " + MAX_DRIFT_ROUNDS + " rounds");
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

    static boolean checksPass(Trailer trailer, Parsed parsed, Matched matched, List<ChunkPreview> previews) {
        var previewedTotal = previews.stream().map(ChunkPreview::cashDelta).reduce(BigDecimal.ZERO, BigDecimal::add);
        return trailer.lineCount() == parsed.lineCount()
                && trailer.cashTotal().compareTo(parsed.cashTotal()) == 0
                && trailer.cashTotal().compareTo(previewedTotal) == 0
                && previews.stream().noneMatch(ChunkPreview::negativeBalanceProjected)
                && matched.breakCount() <= MAX_BREAKS;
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
