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

import java.math.BigDecimal;
import java.util.*;

/**
 * E1's requests, results and signals. Large data stays in the application's tables (files, staging lines, staging
 * commands), keyed by workflow id; these carry references, counts and totals only.
 */
public final class ReconciliationMessages {
    private ReconciliationMessages() {
    }

    // Input: the uploaded file, by reference
    public record ImportFile(String fileId, long sizeBytes, String sha256, Trailer trailer) {}

    public record Trailer(long lineCount, BigDecimal cashTotal) {}

    // Step 2
    public record ParseFile(String fileId, String sha256) {}

    public record Parsed(long lineCount, BigDecimal cashTotal) {}

    public record ParseCheckpoint(long lineOffset) {}

    // Step 3
    public record MatchLines(long lineCount) {}

    public record Matched(long commandCount, long breakCount) {}

    // Step 4 (rollback-only) and step 7 (transactional)
    public record PreviewChunk(long chunk) {}

    public record ChunkPreview(long chunk, BigDecimal cashDelta, boolean negativeBalanceProjected,
                               Map<String, Long> expectedEventOrders) {}

    public record ApplyChunk(long chunk, Map<String, Long> expectedEventOrders) {}

    public record ChunkApplied(long chunk, boolean drifted) {}

    // Step 6
    public record Escalate(String reason) {}

    public record Escalated() {}

    public sealed interface ApprovalDecision permits Approved, Rejected {}

    public record Approved(String by) implements ApprovalDecision {}

    public record Rejected(String by, String reason) implements ApprovalDecision {}

    // Step 8
    public record AwaitAccountView(long lastAppliedChunk) {}

    public record ViewCaughtUp(BigDecimal actualCashTotal) {}

    // Step 9
    public record WriteReport(Outcome outcome, long chunksApplied, List<Long> chunksNotApplied, String note) {}

    public record ReportWritten(String reportId) {}

    public enum Outcome {APPLIED, REJECTED, PARTIALLY_APPLIED}

    public record ImportReport(Outcome outcome, String reportId) {}
}
