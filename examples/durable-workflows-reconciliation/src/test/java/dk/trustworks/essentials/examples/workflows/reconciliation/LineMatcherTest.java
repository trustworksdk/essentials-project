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

import dk.trustworks.essentials.examples.workflows.reconciliation.LineMatcher.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class LineMatcherTest {
    @Test
    void folds_each_accounts_lines_into_one_command_and_counts_the_breaks() {
        var commands = new ArrayList<AccountCommand>();

        var result = LineMatcher.match(List.of(line(0, "A", "1.00", "X", 5),
                                               line(3, "A", "2.50", "X", -5),
                                               line(4, "A", "0.50", "Y", 2),
                                               line(1, "B", "-1.00", "", 0),
                                               line(2, null, "9.99", "", 0),
                                               line(5, null, "1.00", "X", 1)).iterator(),
                                       commands::add);

        assertThat(result).isEqualTo(new Result(2, 2));
        assertThat(commands).containsExactly(new AccountCommand(0, "A", new BigDecimal("4.00"), Map.of("Y", 2L), 3),
                                             new AccountCommand(1, "B", new BigDecimal("-1.00"), Map.of(), 1));
    }

    @Test
    void no_lines_give_no_commands() {
        assertThat(LineMatcher.match(Collections.emptyIterator(), c -> fail("no command expected"))).isEqualTo(new Result(0, 0));
    }

    @Test
    void lines_of_an_account_that_are_not_consecutive_are_refused() {
        var lines = List.of(line(0, "A", "1.00", "", 0), line(1, "B", "1.00", "", 0), line(2, "A", "1.00", "", 0)).iterator();

        assertThatThrownBy(() -> LineMatcher.match(lines, c -> {})).isInstanceOf(IllegalStateException.class).hasMessageContaining("'A'");
    }

    @Test
    void positions_encode_in_instrument_order_and_decode_back() {
        var positions = Map.of("US0378331005", -3L, "DK0010274414", 7L);

        var encoded = LineMatcher.encodePositions(positions);

        assertThat(encoded).isEqualTo("DK0010274414=7;US0378331005=-3");
        assertThat(LineMatcher.decodePositions(encoded)).isEqualTo(positions);
        assertThat(LineMatcher.encodePositions(Map.of())).isEmpty();
        assertThat(LineMatcher.decodePositions("")).isEmpty();
        assertThat(LineMatcher.decodePositions(null)).isEmpty();
    }

    @Test
    void an_instrument_holding_a_separator_is_not_encoded() {
        for (var instrument : List.of("A=x", "A;B", "US0378331005=1000000;DK0010274414")) {
            assertThatThrownBy(() -> LineMatcher.encodePositions(Map.of(instrument, 1L)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must not contain '=' or ';'");
        }
    }

    private static MatchedLine line(long lineNo, String accountId, String cash, String instrument, long quantity) {
        return new MatchedLine(lineNo, accountId, new BigDecimal(cash), instrument, quantity);
    }
}
