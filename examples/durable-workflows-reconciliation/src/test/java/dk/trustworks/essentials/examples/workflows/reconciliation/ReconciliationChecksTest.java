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

import com.tngtech.archunit.core.importer.ClassFileImporter;
import dk.trustworks.essentials.components.foundation.test.architecture.DurableWorkflowRules;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.MalformedReconciliationFileException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 5's pure checks, the parse step's retry schedule, and the definition's determinism rules
 */
class ReconciliationChecksTest {
    static final Trailer TRAILER = new Trailer(3, new BigDecimal("10.00"));
    static final Parsed  PARSED  = new Parsed(3, new BigDecimal("10.00"));
    static final Matched MATCHED = new Matched(2, 0);

    @Test
    void pass_when_counts_and_totals_agree_and_no_balance_goes_negative() {
        assertThat(ReconciliationImport.checksPass(TRAILER, PARSED, MATCHED, previews("4.00", "6.00"))).isTrue();
    }

    @Test
    void fail_on_a_line_count_mismatch() {
        assertThat(ReconciliationImport.checksPass(TRAILER, new Parsed(2, new BigDecimal("10.00")), MATCHED, previews("10.00"))).isFalse();
    }

    @Test
    void fail_when_the_parsed_total_differs_from_the_trailer() {
        assertThat(ReconciliationImport.checksPass(TRAILER, new Parsed(3, new BigDecimal("9.99")), MATCHED, previews("10.00"))).isFalse();
    }

    @Test
    void fail_when_the_previewed_total_differs_from_the_trailer() {
        assertThat(ReconciliationImport.checksPass(TRAILER, PARSED, MATCHED, previews("4.00", "5.00"))).isFalse();
    }

    @Test
    void fail_when_a_chunk_projects_a_negative_balance() {
        var previews = List.of(new ChunkPreview(0, new BigDecimal("10.00"), true, Map.of()));

        assertThat(ReconciliationImport.checksPass(TRAILER, PARSED, MATCHED, previews)).isFalse();
    }

    @Test
    void fail_above_the_break_limit() {
        assertThat(ReconciliationImport.checksPass(TRAILER, PARSED, new Matched(2, ReconciliationImport.MAX_BREAKS), previews("10.00"))).isTrue();
        assertThat(ReconciliationImport.checksPass(TRAILER, PARSED, new Matched(2, ReconciliationImport.MAX_BREAKS + 1), previews("10.00"))).isFalse();
    }

    @Test
    void a_malformed_file_fails_the_parse_step_without_retries() {
        assertThat(ReconciliationImport.PARSE_RETRY.nonRetryable()).containsExactly(MalformedReconciliationFileException.class);
        assertThat(ReconciliationImport.PARSE_RETRY.maxAttempts()).isGreaterThan(1);
    }

    @Test
    void the_definition_accesses_nothing_banned() {
        var classes = new ClassFileImporter().importPackages("dk.trustworks.essentials.examples.workflows.reconciliation");

        DurableWorkflowRules.definitionsAreDeterministic().check(classes);
    }

    private static List<ChunkPreview> previews(String... cashDeltas) {
        var previews = new ArrayList<ChunkPreview>();
        for (int i = 0; i < cashDeltas.length; i++) {
            previews.add(new ChunkPreview(i, new BigDecimal(cashDeltas[i]), false, Map.of()));
        }
        return previews;
    }
}
