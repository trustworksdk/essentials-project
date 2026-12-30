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

package dk.trustworks.essentials.examples.workflows.reconciliation.file;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.assertThat;

class ReconciliationFileGeneratorTest {
    static final List<String> REFS = List.of("REF-1", "REF-2", "REF-3");

    @Test
    void the_trailer_matches_the_lines() throws Exception {
        var content = new ReconciliationFileGenerator(42).generate(1_000, REFS, 0.0);
        var count   = new AtomicLong();
        var total   = new AtomicReference<>(BigDecimal.ZERO);

        var trailer = ReconciliationFile.forEachLine(new ByteArrayInputStream(content), 0, line -> {
            count.incrementAndGet();
            total.updateAndGet(t -> t.add(line.cash()));
        });

        assertThat(trailer.lineCount()).isEqualTo(1_000).isEqualTo(count.get());
        assertThat(trailer.cashTotal()).isEqualByComparingTo(total.get());
        assertThat(ReconciliationFile.readTrailer(content)).isEqualTo(trailer);
    }

    @Test
    void the_same_seed_gives_the_same_file() {
        assertThat(new ReconciliationFileGenerator(7).generate(500, REFS, 0.1))
                .isEqualTo(new ReconciliationFileGenerator(7).generate(500, REFS, 0.1))
                .isNotEqualTo(new ReconciliationFileGenerator(8).generate(500, REFS, 0.1));
    }

    @Test
    void the_unmatched_ratio_controls_the_unknown_references() throws Exception {
        assertThat(unknown(new ReconciliationFileGenerator(1).generate(2_000, REFS, 0.0))).isZero();
        assertThat(unknown(new ReconciliationFileGenerator(1).generate(2_000, REFS, 1.0))).isEqualTo(2_000);
        assertThat(unknown(new ReconciliationFileGenerator(1).generate(2_000, REFS, 0.25))).isBetween(400L, 600L);
    }

    private static long unknown(byte[] content) throws Exception {
        var unknown = new AtomicLong();
        ReconciliationFile.forEachLine(new ByteArrayInputStream(content), 0, line -> {
            if (!REFS.contains(line.externalRef())) unknown.incrementAndGet();
        });
        return unknown.get();
    }
}
