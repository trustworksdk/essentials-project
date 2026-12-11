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

package dk.trustworks.essentials.examples.workflows.reconciliation.baseline;

import dk.trustworks.essentials.components.eventsourced.aggregates.EventHandler;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.modern.AggregateRoot;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.ChunkPreview;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Matched;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Parsed;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Trailer;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.WriteReport;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationSteps;
import dk.trustworks.essentials.examples.workflows.reconciliation.baseline.ProcessEvent.*;

import java.math.BigDecimal;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The hand-built E1 process state: an event-sourced aggregate, one per import (id {@code recon-<sha256>}), whose
 * events record each step's progress. The handlers in {@link ReconciliationProcessHandlers} load it, check that the
 * step they were sent for is still due (a message can be delivered again), do the step's work and record the result
 * here. The decisions that do not touch the database (the checks, when the apply is done, the report's content) live
 * here too, so they can be unit tested without one.
 */
public class ReconciliationProcess extends AggregateRoot<String, ProcessEvent, ReconciliationProcess> {
    public static final AggregateType AGGREGATE_TYPE   = AggregateType.of("ReconciliationProcesses");
    static final        int           MAX_DRIFT_ROUNDS = 3;
    static final        long          MAX_BREAKS       = 50;

    public enum Status {PARSING, MATCHING, PREVIEWING, AWAITING_APPROVAL, APPLYING, FINISHED, FAILED}

    private Status                    status;
    private Trailer                   trailer;
    private Parsed                    parsed;
    private Matched                   matched;
    private boolean                   escalated;
    private Map<Long, ChunkPreviewed> previews;
    private Map<Long, Map<String, Long>> expectedOrders;
    private Map<Long, Integer>        driftRounds;
    private SortedSet<Long>           applied;
    private SortedMap<Long, String>   abandoned;
    private Outcome                   outcome;

    /** Used for rehydration */
    public ReconciliationProcess(String importId) {
        super(importId);
    }

    public ReconciliationProcess(String importId, String fileId, String sha256, Trailer trailer) {
        this(importId);
        apply(new ImportStarted(importId, fileId, sha256, trailer.lineCount(), trailer.cashTotal()));
    }

    // ---- commands, each refused (false) when the step is no longer due ----

    public boolean fileParsed(Parsed parsed) {
        if (status != Status.PARSING) return false;
        apply(new FileParsed(aggregateId(), parsed.lineCount(), parsed.cashTotal()));
        return true;
    }

    public boolean fail(String reason) {
        if (status == Status.FINISHED || status == Status.FAILED) return false;
        apply(new ImportFailed(aggregateId(), reason));
        return true;
    }

    public boolean linesMatched(Matched matched) {
        if (status != Status.MATCHING) return false;
        apply(new LinesMatched(aggregateId(), matched.commandCount(), matched.breakCount()));
        return true;
    }

    public boolean chunkPreviewed(ChunkPreview preview) {
        if (status != Status.PREVIEWING || previews.containsKey(preview.chunk())) return false;
        apply(new ChunkPreviewed(aggregateId(), preview.chunk(), preview.cashDelta(), preview.negativeBalanceProjected(),
                                 new TreeMap<>(preview.expectedEventOrders())));
        return true;
    }

    /** True once every chunk has a preview recorded (step 5 then runs the checks) */
    public boolean allPreviewed() {
        return status == Status.PREVIEWING && previews.size() == chunkCount();
    }

    public void requestApproval() {
        if (status == Status.PREVIEWING) apply(new ApprovalRequested(aggregateId()));
    }

    public boolean escalate() {
        if (status != Status.AWAITING_APPROVAL || escalated) return false;
        apply(new ApprovalEscalated(aggregateId()));
        return true;
    }

    public boolean approve(String by) {
        if (status != Status.AWAITING_APPROVAL) return false;
        apply(new ImportApproved(aggregateId(), requireNonNull(by, "No by provided")));
        return true;
    }

    public void startApply() {
        if (status == Status.PREVIEWING) apply(new ApplyStarted(aggregateId()));
    }

    public boolean chunkApplied(long chunk) {
        if (!chunkOpen(chunk)) return false;
        apply(new ChunkApplied(aggregateId(), chunk));
        return true;
    }

    /** Records a drift; the caller has previewed the chunk again */
    public void chunkDrifted(long chunk, ChunkPreview repreview) {
        if (!chunkOpen(chunk)) return;
        int round = driftRounds.getOrDefault(chunk, 0);
        if (repreview.negativeBalanceProjected()) {
            apply(new ChunkAbandoned(aggregateId(), chunk, "chunk " + chunk + " would project a negative balance after drift"));
        } else if (round >= MAX_DRIFT_ROUNDS) {
            apply(new ChunkAbandoned(aggregateId(), chunk, "chunk " + chunk + " still drifting after " + MAX_DRIFT_ROUNDS + " rounds"));
        } else {
            apply(new ChunkDrifted(aggregateId(), chunk, round, new TreeMap<>(repreview.expectedEventOrders())));
        }
    }

    /** True when every chunk is applied or abandoned (the caller then waits for the view, or reports a partial apply) */
    public boolean allChunksResolved() {
        return status == Status.APPLYING && applied.size() + abandoned.size() == chunkCount();
    }

    public boolean finish(Outcome outcome, String reportId) {
        if (status == Status.FINISHED || status == Status.FAILED) return false;
        apply(new ImportFinished(aggregateId(), outcome, reportId));
        return true;
    }

    // ---- pure decisions ----

    /** Step 5, the checks between the preview and the apply (the same as the workflow version's) */
    public boolean checksPass() {
        var previewedTotal = previews.values().stream().map(ChunkPreviewed::cashDelta).reduce(BigDecimal.ZERO, BigDecimal::add);
        return trailer.lineCount() == parsed.lineCount()
                && trailer.cashTotal().compareTo(parsed.cashTotal()) == 0
                && trailer.cashTotal().compareTo(previewedTotal) == 0
                && previews.values().stream().noneMatch(ChunkPreviewed::negativeBalanceProjected)
                && matched.breakCount() <= MAX_BREAKS;
    }

    /** The report once every chunk is resolved: applied, or partially applied listing the chunks not applied */
    public WriteReport report() {
        if (abandoned.isEmpty()) return new WriteReport(Outcome.APPLIED, applied.size(), List.of(), "applied");
        var notApplied = new ArrayList<Long>();
        for (long c = 0; c < chunkCount(); c++) if (!applied.contains(c)) notApplied.add(c);
        return new WriteReport(Outcome.PARTIALLY_APPLIED, applied.size(), notApplied, String.join("; ", abandoned.values()));
    }

    public boolean chunkOpen(long chunk) {
        return status == Status.APPLYING && chunk >= 0 && chunk < chunkCount() && !applied.contains(chunk) && !abandoned.containsKey(chunk);
    }

    // ---- queries ----

    public Status status() {
        return status;
    }

    public long chunkCount() {
        return matched == null ? 0 : ReconciliationSteps.chunkCount(matched.commandCount());
    }

    public Map<String, Long> expectedEventOrders(long chunk) {
        return expectedOrders.get(chunk);
    }

    public int driftRound(long chunk) {
        return driftRounds.getOrDefault(chunk, 0);
    }

    public Set<Long> appliedChunks() {
        return Collections.unmodifiableSet(applied);
    }

    public Optional<Outcome> outcome() {
        return Optional.ofNullable(outcome);
    }

    // ---- event handlers ----

    @EventHandler
    private void on(ImportStarted e) {
        status = Status.PARSING;
        trailer = new Trailer(e.trailerLineCount(), e.trailerCashTotal());
        previews = new TreeMap<>();
        expectedOrders = new TreeMap<>();
        driftRounds = new TreeMap<>();
        applied = new TreeSet<>();
        abandoned = new TreeMap<>();
    }

    @EventHandler
    private void on(FileParsed e) {
        parsed = new Parsed(e.lineCount(), e.cashTotal());
        status = Status.MATCHING;
    }

    @EventHandler
    private void on(ImportFailed e) {
        status = Status.FAILED;
    }

    @EventHandler
    private void on(LinesMatched e) {
        matched = new Matched(e.commandCount(), e.breakCount());
        status = Status.PREVIEWING;
    }

    @EventHandler
    private void on(ChunkPreviewed e) {
        previews.put(e.chunk(), e);
        expectedOrders.put(e.chunk(), e.expectedEventOrders());
    }

    @EventHandler
    private void on(ApprovalRequested e) {
        status = Status.AWAITING_APPROVAL;
    }

    @EventHandler
    private void on(ApprovalEscalated e) {
        escalated = true;
    }

    @EventHandler
    private void on(ImportApproved e) {
        status = Status.APPLYING;
    }

    @EventHandler
    private void on(ApplyStarted e) {
        status = Status.APPLYING;
    }

    @EventHandler
    private void on(ChunkApplied e) {
        applied.add(e.chunk());
    }

    @EventHandler
    private void on(ChunkDrifted e) {
        driftRounds.put(e.chunk(), e.round() + 1);
        expectedOrders.put(e.chunk(), e.expectedEventOrders());
    }

    @EventHandler
    private void on(ChunkAbandoned e) {
        abandoned.put(e.chunk(), e.reason());
    }

    @EventHandler
    private void on(ImportFinished e) {
        status = Status.FINISHED;
        outcome = e.outcome();
    }
}
