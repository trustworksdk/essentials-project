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

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The baseline's process decisions without a database: the aggregate is driven with the results the handlers would
 * record. What this cannot test is the handlers' order of work (lock, load, check, work, record, queue next).
 */
class ReconciliationProcessTest {
    static final BigDecimal TOTAL = new BigDecimal("100.00");

    @Test
    void a_clean_import_passes_the_checks_and_is_applied_chunk_by_chunk() {
        var p = previewed(TOTAL, 0, false);
        assertThat(p.allPreviewed()).isTrue();
        assertThat(p.checksPass()).isTrue();
        p.startApply();
        assertThat(p.chunkApplied(0)).isTrue();
        assertThat(p.chunkApplied(0)).as("a redelivered apply is not recorded twice").isFalse();
        assertThat(p.allChunksResolved()).isFalse();
        p.chunkApplied(1);
        assertThat(p.allChunksResolved()).isTrue();
        assertThat(p.report().outcome()).isEqualTo(Outcome.APPLIED);
    }

    @Test
    void too_many_breaks_or_a_negative_balance_fail_the_checks() {
        assertThat(previewed(TOTAL, 51, false).checksPass()).isFalse();
        assertThat(previewed(TOTAL, 0, true).checksPass()).isFalse();
        var p = previewed(TOTAL, 51, false);
        p.requestApproval();
        assertThat(p.escalate()).isTrue();
        assertThat(p.escalate()).as("escalated once").isFalse();
        assertThat(p.approve("ops")).isTrue();
        assertThat(p.approve("ops")).isFalse();
        assertThat(p.status()).isEqualTo(ReconciliationProcess.Status.APPLYING);
    }

    @Test
    void a_chunk_still_drifting_after_the_last_round_is_abandoned_and_the_report_is_partial() {
        var p = previewed(TOTAL, 0, false);
        p.startApply();
        p.chunkApplied(0);
        for (int round = 0; round <= ReconciliationProcess.MAX_DRIFT_ROUNDS; round++) {
            assertThat(p.chunkOpen(1)).isTrue();
            p.chunkDrifted(1, new ChunkPreview(1, new BigDecimal("40.00"), false, Map.of("a", (long) round + 1)));
        }
        assertThat(p.chunkOpen(1)).isFalse();
        var report = p.report();
        assertThat(report.outcome()).isEqualTo(Outcome.PARTIALLY_APPLIED);
        assertThat(report.chunksNotApplied()).containsExactly(1L);
    }

    /** An import of 1 500 commands (2 chunks) whose two previews sum to {@code total} */
    private static ReconciliationProcess previewed(BigDecimal total, long breaks, boolean negative) {
        var p = new ReconciliationProcess("recon-x", "x", "x", new Trailer(2_500, total));
        p.fileParsed(new Parsed(2_500, total));
        p.linesMatched(new Matched(1_500, breaks));
        p.chunkPreviewed(new ChunkPreview(0, new BigDecimal("60.00"), negative, Map.of("a", 1L)));
        p.chunkPreviewed(new ChunkPreview(1, total.subtract(new BigDecimal("60.00")), false, Map.of("b", 1L)));
        return p;
    }
}
