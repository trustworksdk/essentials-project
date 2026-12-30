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

import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Trailer;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Generates reconciliation files of any size, deterministically from a seed.
 * <p>
 * Lines are spread at random over the given external references; a fraction of them use references no account has,
 * and become breaks when matched. Cash amounts are between -100.00 and 500.00; about half of the lines also carry a
 * position change in one of a few instruments.
 */
public final class ReconciliationFileGenerator {
    public static final List<String> INSTRUMENTS = List.of("DK0010274414", "DK0060534915", "US0378331005", "US5949181045", "SE0000108656");

    private final Random random;

    public ReconciliationFileGenerator(long seed) {
        this.random = new Random(seed);
    }

    /**
     * Writes {@code lineCount} lines and the trailer to {@code out} (not closed)
     *
     * @param externalRefs    the references lines are spread over
     * @param unmatchedRatio  the fraction of lines (0..1) that use an unknown reference
     * @return the trailer written
     */
    public Trailer write(long lineCount, List<String> externalRefs, double unmatchedRatio, OutputStream out) throws IOException {
        requireTrue(lineCount >= 0, "lineCount must be >= 0");
        requireNonNull(externalRefs, "No externalRefs provided");
        requireTrue(!externalRefs.isEmpty() || unmatchedRatio >= 1.0 || lineCount == 0, "No externalRefs provided");
        requireTrue(unmatchedRatio >= 0 && unmatchedRatio <= 1, "unmatchedRatio must be between 0 and 1");
        var writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), 1 << 16);
        var total  = BigDecimal.ZERO;
        for (long n = 0; n < lineCount; n++) {
            var line = nextLine(n, externalRefs, unmatchedRatio);
            total = total.add(line.cash());
            writer.write(line.format());
            writer.write('\n');
        }
        var trailer = new Trailer(lineCount, total);
        writer.write(ReconciliationFile.formatTrailer(trailer));
        writer.write('\n');
        writer.flush();
        return trailer;
    }

    /**
     * {@link #write} into memory
     */
    public byte[] generate(long lineCount, List<String> externalRefs, double unmatchedRatio) {
        var out = new ByteArrayOutputStream();
        try {
            write(lineCount, externalRefs, unmatchedRatio, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private ReconciliationFile.Line nextLine(long lineNo, List<String> externalRefs, double unmatchedRatio) {
        String ref = random.nextDouble() < unmatchedRatio
                     ? "UNKNOWN-" + random.nextInt(1_000)
                     : externalRefs.get(random.nextInt(externalRefs.size()));
        var cash = BigDecimal.valueOf(random.nextInt(60_001) - 10_000, 2);
        if (random.nextBoolean()) {
            long quantity = random.nextInt(201) - 100;
            if (quantity == 0) quantity = 1;
            return new ReconciliationFile.Line(lineNo, ref, cash, INSTRUMENTS.get(random.nextInt(INSTRUMENTS.size())), quantity);
        }
        return new ReconciliationFile.Line(lineNo, ref, cash, "", 0);
    }
}
