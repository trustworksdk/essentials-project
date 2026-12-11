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

import dk.trustworks.essentials.components.workflows.shadow.*;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * E1 as a specification: written against the phase-0 API, run as shadow runs since phase 2.
 */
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

    /**
     * Phase 8: E1's three scenarios run from history snapshots (every 1 to 50 entries, read back from JSON) give the
     * same outcome and the same trace, transition by transition, as from the full history.
     */
    @Test
    void snapshots_do_not_change_any_scenario() {
        java.util.List<java.util.function.Supplier<ShadowRun>> scenarios = java.util.List.of(
                this::base,
                () -> base().stub(MatchLines.class, r -> new Matched(2_500, 500)).stub(Escalate.class, r -> new Escalated()),
                () -> base().stub(MatchLines.class, r -> new Matched(2_500, 500)).signal(Duration.ofHours(1), new Approved("ops")));
        for (var scenario : scenarios) {
            var full = scenario.get().run();
            for (int every : new int[]{1, 2, 3, 5, 8, 13, 50}) {
                var snapshotted = scenario.get().snapshotEvery(every).run();
                assertThat(snapshotted.outcome()).as("snapshot every %d", every).isEqualTo(full.outcome());
                assertThat(snapshotted.trace()).as("snapshot every %d", every).isEqualTo(full.trace());
            }
        }
    }
}
