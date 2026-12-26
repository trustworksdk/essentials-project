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
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class ReconciliationFileTest {
    static final String FILE = """
            L|REF-1|10.50|DK0010274414|5
            L|REF-2|-3.25||0
            L|REF-1|1.00|US0378331005|-2
            T|3|8.25
            """;

    @Test
    void parses_every_line_and_returns_the_trailer() throws Exception {
        var lines = new ArrayList<ReconciliationFile.Line>();

        var trailer = ReconciliationFile.forEachLine(stream(FILE), 0, lines::add);

        assertThat(trailer).isEqualTo(new Trailer(3, new BigDecimal("8.25")));
        assertThat(lines).containsExactly(new ReconciliationFile.Line(0, "REF-1", new BigDecimal("10.50"), "DK0010274414", 5),
                                          new ReconciliationFile.Line(1, "REF-2", new BigDecimal("-3.25"), "", 0),
                                          new ReconciliationFile.Line(2, "REF-1", new BigDecimal("1.00"), "US0378331005", -2));
    }

    @Test
    void skips_the_lines_before_the_offset() throws Exception {
        var lineNos = new ArrayList<Long>();

        ReconciliationFile.forEachLine(stream(FILE), 2, line -> lineNos.add(line.lineNo()));

        assertThat(lineNos).containsExactly(2L);
    }

    @Test
    void a_line_formats_back_to_its_text() {
        var text = "L|REF-1|10.50|DK0010274414|5";

        assertThat(ReconciliationFile.parseLine(text, 0).format()).isEqualTo(text);
    }

    @Test
    void reads_the_trailer_from_the_end_without_parsing_the_lines() {
        assertThat(ReconciliationFile.readTrailer(FILE.getBytes(StandardCharsets.UTF_8))).isEqualTo(new Trailer(3, new BigDecimal("8.25")));
        assertThat(ReconciliationFile.formatTrailer(new Trailer(3, new BigDecimal("8.25")))).isEqualTo("T|3|8.25");
    }

    @Test
    void malformed_input_is_rejected() {
        assertThatThrownBy(() -> ReconciliationFile.parseLine("L|REF-1|ten|X|1", 4))
                .isInstanceOf(MalformedReconciliationFileException.class).hasMessageContaining("Line 4");
        assertThatThrownBy(() -> ReconciliationFile.parseLine("L|REF-1|1.00||3", 0))
                .isInstanceOf(MalformedReconciliationFileException.class).hasMessageContaining("no instrument");
        assertThatThrownBy(() -> ReconciliationFile.parseLine("X|REF-1|1.00", 0)).isInstanceOf(MalformedReconciliationFileException.class);
        assertThatThrownBy(() -> ReconciliationFile.parseTrailer("T|three|1.00")).isInstanceOf(MalformedReconciliationFileException.class);
        assertThatThrownBy(() -> ReconciliationFile.readTrailer(new byte[0])).isInstanceOf(MalformedReconciliationFileException.class);
        assertThatThrownBy(() -> ReconciliationFile.forEachLine(stream("L|REF-1|1.00||0\n"), 0, line -> {}))
                .isInstanceOf(MalformedReconciliationFileException.class).hasMessageContaining("no trailer");
        assertThatThrownBy(() -> ReconciliationFile.forEachLine(stream(FILE + "L|REF-1|1.00||0\n"), 0, line -> {}))
                .isInstanceOf(MalformedReconciliationFileException.class).hasMessageContaining("after the trailer");
    }

    @Test
    void sha256_is_hex_of_the_content() {
        assertThat(ReconciliationFile.sha256("abc".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    private static ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
