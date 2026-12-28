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

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Consumer;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Step 3's logic, free of the database: turns staging lines, already joined with the account directory and sorted by
 * account, into one {@link AccountCommand} per account. A line whose reference matched no account is a break.
 * <p>
 * One command per account is what keeps two chunks of the same file from touching the same account, so a file never
 * drifts against itself. Command numbers are dense from 0 in account order; chunk {@code c} is commands
 * {@code [c * CHUNK_SIZE, (c + 1) * CHUNK_SIZE)}.
 */
public final class LineMatcher {
    private LineMatcher() {
    }

    /**
     * @param accountId the matched account, or null for a break
     */
    public record MatchedLine(long lineNo, String accountId, BigDecimal cash, String instrument, long quantity) {}

    public record AccountCommand(long commandNo, String accountId, BigDecimal cashDelta, Map<String, Long> positionDeltas, int lineCount) {}

    public record Result(long commandCount, long breakCount) {}

    /**
     * @param lines lines grouped by account (all of an account's lines consecutive); breaks may appear anywhere
     * @param sink  receives the commands, in command-number order
     * @throws IllegalStateException when an account's lines are not consecutive
     */
    public static Result match(Iterator<MatchedLine> lines, Consumer<AccountCommand> sink) {
        requireNonNull(lines, "No lines provided");
        requireNonNull(sink, "No sink provided");
        var        seen      = new HashSet<String>();
        long       commandNo = 0;
        long       breaks    = 0;
        String     current   = null;
        BigDecimal cash      = BigDecimal.ZERO;
        var        positions = new TreeMap<String, Long>();
        int        count     = 0;
        while (lines.hasNext()) {
            var line = lines.next();
            if (line.accountId() == null) {
                breaks++;
                continue;
            }
            if (!line.accountId().equals(current)) {
                if (current != null) {
                    sink.accept(command(commandNo++, current, cash, positions, count));
                }
                if (!seen.add(line.accountId())) {
                    throw new IllegalStateException("Lines of account '" + line.accountId() + "' are not consecutive (line " + line.lineNo() + ")");
                }
                current = line.accountId();
                cash = BigDecimal.ZERO;
                positions = new TreeMap<>();
                count = 0;
            }
            cash = cash.add(line.cash());
            if (!line.instrument().isEmpty() && line.quantity() != 0) {
                positions.merge(line.instrument(), line.quantity(), Long::sum);
            }
            count++;
        }
        if (current != null) {
            sink.accept(command(commandNo++, current, cash, positions, count));
        }
        return new Result(commandNo, breaks);
    }

    private static AccountCommand command(long commandNo, String accountId, BigDecimal cash, TreeMap<String, Long> positions, int count) {
        positions.values().removeIf(q -> q == 0);
        return new AccountCommand(commandNo, accountId, cash, Collections.unmodifiableMap(positions), count);
    }

    /**
     * @return {@code positions} as {@code instrument=quantity;...} in instrument order; empty for none
     * @throws IllegalArgumentException when an instrument contains {@code =} or {@code ;}: the text would not decode, or would decode as other positions
     */
    public static String encodePositions(Map<String, Long> positions) {
        var sb = new StringBuilder();
        new TreeMap<>(positions).forEach((instrument, quantity) -> {
            requireTrue(instrument.indexOf('=') < 0 && instrument.indexOf(';') < 0, "An instrument must not contain '=' or ';'");
            if (!sb.isEmpty()) sb.append(';');
            sb.append(instrument).append('=').append(quantity);
        });
        return sb.toString();
    }

    public static Map<String, Long> decodePositions(String encoded) {
        var positions = new TreeMap<String, Long>();
        if (encoded == null || encoded.isEmpty()) return positions;
        for (var entry : encoded.split(";")) {
            int eq = entry.indexOf('=');
            positions.put(entry.substring(0, eq), Long.parseLong(entry.substring(eq + 1)));
        }
        return positions;
    }
}
