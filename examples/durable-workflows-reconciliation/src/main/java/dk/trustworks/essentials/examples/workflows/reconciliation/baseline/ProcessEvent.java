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

import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;

import java.math.BigDecimal;
import java.util.Map;

/**
 * The events of a {@link ReconciliationProcess}: each records one step's progress. They are the process state, and
 * what an operator reads to see how far one import got.
 */
public sealed interface ProcessEvent {
    String importId();

    record ImportStarted(String importId, String fileId, String sha256, long trailerLineCount, BigDecimal trailerCashTotal) implements ProcessEvent {}

    record FileParsed(String importId, long lineCount, BigDecimal cashTotal) implements ProcessEvent {}

    record ImportFailed(String importId, String reason) implements ProcessEvent {}

    record LinesMatched(String importId, long commandCount, long breakCount) implements ProcessEvent {}

    record ChunkPreviewed(String importId, long chunk, BigDecimal cashDelta, boolean negativeBalanceProjected,
                         Map<String, Long> expectedEventOrders) implements ProcessEvent {}

    record ApprovalRequested(String importId) implements ProcessEvent {}

    record ApprovalEscalated(String importId) implements ProcessEvent {}

    record ImportApproved(String importId, String by) implements ProcessEvent {}

    record ApplyStarted(String importId) implements ProcessEvent {}

    record ChunkApplied(String importId, long chunk) implements ProcessEvent {}

    /** The chunk drifted at drift round {@code round} (0 = the first apply) and was previewed again */
    record ChunkDrifted(String importId, long chunk, int round, Map<String, Long> expectedEventOrders) implements ProcessEvent {}

    /** The chunk is given up: still drifting after the last round, or a negative balance after drift */
    record ChunkAbandoned(String importId, long chunk, String reason) implements ProcessEvent {}

    record ImportFinished(String importId, Outcome outcome, String reportId) implements ProcessEvent {}
}
