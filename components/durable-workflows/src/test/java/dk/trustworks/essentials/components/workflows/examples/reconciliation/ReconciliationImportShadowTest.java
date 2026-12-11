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

import dk.trustworks.essentials.components.workflows.shadow.*;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static dk.trustworks.essentials.components.workflows.examples.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * E1 as a specification: written against the phase-0 API, enabled when the step DSL runs (phase 2).
 */
@Disabled("Phase 0 specification; enabled in phase 2, when the step DSL runs as a shadow run")
class ReconciliationImportShadowTest {
    static final ImportFile FILE = new ImportFile("file-1", 1_000_000, "abc", new Trailer(2_500, new BigDecimal("100.00")));

    ShadowRun base() {
        return ShadowRun.of(new ReconciliationImport())
                        .input(FILE)
                        .stub(ParseFile.class, r -> new Parsed(2_500, new BigDecimal("100.00")))
                        .stub(MatchLines.class, r -> new Matched(2_500, 0))
                        .stub(PreviewChunk.class, r -> new ChunkPreview(r.chunk(), r.chunk() == 0 ? new BigDecimal("100.00") : BigDecimal.ZERO, false, Map.of()))
                        .stub(ApplyChunk.class, r -> new ChunkApplied(r.chunk(), false))
                        .stub(AwaitAccountView.class, r -> new ViewCaughtUp(new BigDecimal("100.00")))
                        .stub(WriteReport.class, r -> new ReportWritten("report-" + r.outcome()));
    }

    @Test
    void checks_pass_so_the_file_is_applied_without_waiting_for_a_person() {
        var result = base().run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new ImportReport(Outcome.APPLIED, "report-APPLIED")));
        assertThat(result.unstubbed()).isEmpty();
    }

    @Test
    void a_failed_check_waits_for_approval_then_escalates_and_expires() {
        var result = base().stub(MatchLines.class, r -> new Matched(2_500, 500))
                           .stub(Escalate.class, r -> new Escalated())
                           .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new ImportReport(Outcome.REJECTED, "report-REJECTED")));
    }

    @Test
    void an_approval_signal_applies_the_file() {
        var result = base().stub(MatchLines.class, r -> new Matched(2_500, 500))
                           .signal(Duration.ofHours(1), new Approved("ops"))
                           .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new ImportReport(Outcome.APPLIED, "report-APPLIED")));
    }
}
