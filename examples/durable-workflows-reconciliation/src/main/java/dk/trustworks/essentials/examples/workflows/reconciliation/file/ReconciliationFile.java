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
import java.security.*;
import java.util.HexFormat;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The reconciliation file format: UTF-8 text, one record per line, fields separated by {@code |}.
 * <pre>
 * L|&lt;externalRef&gt;|&lt;cashAmount&gt;|&lt;instrument or empty&gt;|&lt;quantity&gt;
 * ...
 * T|&lt;lineCount&gt;|&lt;cashTotal&gt;
 * </pre>
 * Every {@code L} line is one correction for the account the counterparty knows as {@code externalRef}: a signed cash
 * amount and a signed position change (quantity 0 and an empty instrument when there is none). The single {@code T}
 * trailer is the control total: the number of {@code L} lines and the sum of their cash amounts. Line numbers are the
 * 0-based index of the {@code L} line.
 */
public final class ReconciliationFile {
    public static final String LINE    = "L";
    public static final String TRAILER = "T";

    private ReconciliationFile() {
    }

    /**
     * One parsed {@code L} line
     */
    public record Line(long lineNo, String externalRef, BigDecimal cash, String instrument, long quantity) {
        public Line {
            requireNonNull(externalRef, "No externalRef provided");
            requireNonNull(cash, "No cash provided");
            requireNonNull(instrument, "No instrument provided");
        }

        public String format() {
            return LINE + "|" + externalRef + "|" + cash.toPlainString() + "|" + instrument + "|" + quantity;
        }
    }

    @FunctionalInterface
    public interface LineConsumer {
        void accept(Line line) throws Exception;
    }

    public static String formatTrailer(Trailer trailer) {
        return TRAILER + "|" + trailer.lineCount() + "|" + trailer.cashTotal().toPlainString();
    }

    public static Line parseLine(String text, long lineNo) {
        var fields = text.split("\\|", -1);
        if (fields.length != 5 || !LINE.equals(fields[0])) {
            throw new MalformedReconciliationFileException("Line " + lineNo + " is not an L record: '" + text + "'");
        }
        try {
            var instrument = fields[3];
            var quantity   = Long.parseLong(fields[4]);
            if (instrument.isEmpty() && quantity != 0) {
                throw new MalformedReconciliationFileException("Line " + lineNo + " has a quantity but no instrument");
            }
            return new Line(lineNo, fields[1], new BigDecimal(fields[2]), instrument, quantity);
        } catch (NumberFormatException e) {
            throw new MalformedReconciliationFileException("Line " + lineNo + " has a malformed number: '" + text + "'");
        }
    }

    public static Trailer parseTrailer(String text) {
        var fields = text.split("\\|", -1);
        if (fields.length != 3 || !TRAILER.equals(fields[0])) {
            throw new MalformedReconciliationFileException("Not a T record: '" + text + "'");
        }
        try {
            return new Trailer(Long.parseLong(fields[1]), new BigDecimal(fields[2]));
        } catch (NumberFormatException e) {
            throw new MalformedReconciliationFileException("Malformed trailer: '" + text + "'");
        }
    }

    /**
     * Reads the trailer from the end of the file, without parsing the lines
     */
    public static Trailer readTrailer(byte[] content) {
        requireNonNull(content, "No content provided");
        int end = content.length;
        while (end > 0 && (content[end - 1] == '\n' || content[end - 1] == '\r')) end--;
        int start = end;
        while (start > 0 && content[start - 1] != '\n') start--;
        if (start == end) throw new MalformedReconciliationFileException("The file has no trailer");
        return parseTrailer(new String(content, start, end - start, StandardCharsets.UTF_8));
    }

    /**
     * Hands every {@code L} line at or after {@code fromLineNo} to {@code consumer}, in file order; the lines before are
     * skipped without being parsed
     *
     * @return the trailer
     */
    public static Trailer forEachLine(InputStream content, long fromLineNo, LineConsumer consumer) throws Exception {
        var reader  = new BufferedReader(new InputStreamReader(content, StandardCharsets.UTF_8), 1 << 16);
        long lineNo = 0;
        Trailer trailer = null;
        String text;
        while ((text = reader.readLine()) != null) {
            if (text.isEmpty()) continue;
            if (trailer != null) throw new MalformedReconciliationFileException("Content after the trailer");
            if (text.startsWith(TRAILER + "|")) {
                trailer = parseTrailer(text);
                continue;
            }
            if (lineNo >= fromLineNo) {
                consumer.accept(parseLine(text, lineNo));
            }
            lineNo++;
        }
        if (trailer == null) throw new MalformedReconciliationFileException("The file has no trailer");
        return trailer;
    }

    public static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
