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

import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;
import dk.trustworks.essentials.examples.workflows.reconciliation.LineMatcher.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.*;
import org.jdbi.v3.core.*;
import org.springframework.jdbc.core.JdbcOperations;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;

/**
 * E1's domain work, one method per step, free of any orchestration: no workflow, activity or queue type. The
 * durable-workflows activities and the hand-built baseline ({@code reconciliation.baseline}) both call these, so the two
 * versions differ only in how they drive the steps. Everything is keyed by the import's id (the workflow id in the
 * workflow version, the process id in the baseline), which keys the {@code recon_*} staging tables.
 */
public final class ReconciliationSteps {
    static final int PARSE_BATCH_SIZE = 10_000;
    static final int MATCH_BATCH_SIZE = 1_000;
    static final int MATCH_FETCH_SIZE = 10_000;

    private ReconciliationSteps() {
    }

    /**
     * Step 2: parses the stored file into {@code recon_staging_lines} from {@code fromLine} on. Every batch of lines is
     * inserted in its own short transaction (on a connection of its own) and then reported to {@code checkpointed} with
     * the next line to parse. Inserts are idempotent, so lines a lost attempt wrote past its last checkpoint are skipped.
     *
     * @throws MalformedReconciliationFileException when the file does not follow the format or its sha256
     */
    // Raw SQL on Jdbi on purpose: bulk staging inserts, batched and checkpointed per batch on a short transaction of
    // their own, which a per-row JdbcTemplate update would make far slower on a large file
    public static Parsed parse(Jdbi jdbi, String importId, String fileId, String sha256, long fromLine, LongConsumer checkpointed) throws Exception {
        var content = jdbi.withHandle(h -> h.createQuery("SELECT content FROM recon_files WHERE file_id = :id")
                                            .bind("id", fileId)
                                            .map((rs, c) -> rs.getBytes(1))
                                            .findOne())
                          .orElseThrow(() -> new IllegalStateException("No stored file '" + fileId + "'"));
        if (!ReconciliationFile.sha256(content).equals(sha256)) {
            throw new MalformedReconciliationFileException("The stored file '" + fileId + "' does not match its sha256");
        }
        var batch = new ArrayList<ReconciliationFile.Line>(PARSE_BATCH_SIZE);
        ReconciliationFile.forEachLine(new ByteArrayInputStream(content), fromLine, line -> {
            batch.add(line);
            if (batch.size() == PARSE_BATCH_SIZE) flushLines(jdbi, importId, batch, checkpointed);
        });
        flushLines(jdbi, importId, batch, checkpointed);
        return jdbi.withHandle(h -> h.createQuery("SELECT count(*), coalesce(sum(cash), 0) FROM recon_staging_lines WHERE workflow_id = :wf")
                                     .bind("wf", importId)
                                     .map((rs, c) -> new Parsed(rs.getLong(1), rs.getBigDecimal(2)))
                                     .one());
    }

    private static void flushLines(Jdbi jdbi, String importId, List<ReconciliationFile.Line> batch, LongConsumer checkpointed) {
        if (batch.isEmpty()) return;
        jdbi.useTransaction(h -> {
            var insert = h.prepareBatch("INSERT INTO recon_staging_lines (workflow_id, line_no, external_ref, cash, instrument, quantity) " +
                                        "VALUES (:wf, :no, :ref, :cash, :instrument, :quantity) ON CONFLICT DO NOTHING");
            for (var line : batch) {
                insert.bind("wf", importId)
                      .bind("no", line.lineNo())
                      .bind("ref", line.externalRef())
                      .bind("cash", line.cash())
                      .bind("instrument", line.instrument())
                      .bind("quantity", line.quantity())
                      .add();
            }
            insert.execute();
        });
        long next = batch.getLast().lineNo() + 1;
        batch.clear();
        checkpointed.accept(next);
    }

    /**
     * Step 3: matches the staged lines to accounts through {@code recon_account_directory} and writes one command per
     * matched account to {@code recon_staging_commands}, in one transaction (a retry starts over). Unmatched lines are
     * breaks. The lines are read through a server-side cursor on a connection of their own and the commands inserted
     * {@link #MATCH_BATCH_SIZE} at a time on the writing transaction's connection, so memory stays bounded; no statement
     * ever runs on the connection whose cursor is open.
     */
    // Raw SQL on Jdbi on purpose: a server-side cursor over the staged lines on one connection plus batched inserts on
    // another, which keeps memory bounded for any file size
    public static Matched match(Jdbi jdbi, String importId) {
        // Jdbi.open() always takes a new connection, unlike a nested inTransaction, which reuses the thread's handle
        try (var reader = jdbi.open()) {
            return jdbi.inTransaction(writer -> {
                writer.createUpdate("DELETE FROM recon_staging_commands WHERE workflow_id = :wf").bind("wf", importId).execute();
                var pending = new ArrayList<AccountCommand>(MATCH_BATCH_SIZE);
                // A PostgreSQL cursor needs a transaction; without one the driver reads the whole result into memory
                return reader.inTransaction(r -> {
                    try (var lines = r.createQuery("SELECT l.line_no, d.account_id, l.cash, l.instrument, l.quantity FROM recon_staging_lines l " +
                                                   "LEFT JOIN recon_account_directory d ON d.external_ref = l.external_ref " +
                                                   "WHERE l.workflow_id = :wf ORDER BY d.account_id NULLS LAST, l.line_no")
                                      .bind("wf", importId)
                                      .setFetchSize(MATCH_FETCH_SIZE)
                                      .map((rs, c) -> new MatchedLine(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4), rs.getLong(5)))
                                      .iterator()) {
                        var result = LineMatcher.match(lines, command -> {
                            pending.add(command);
                            if (pending.size() == MATCH_BATCH_SIZE) insertCommands(writer, importId, pending);
                        });
                        insertCommands(writer, importId, pending);
                        return new Matched(result.commandCount(), result.breakCount());
                    }
                });
            });
        }
    }

    /**
     * Inserts the pending commands as one batch and empties the list
     */
    static void insertCommands(Handle writer, String importId, List<AccountCommand> pending) {
        if (pending.isEmpty()) return;
        var insert = writer.prepareBatch("INSERT INTO recon_staging_commands (workflow_id, command_no, account_id, cash_delta, positions, line_count) " +
                                         "VALUES (:wf, :no, :account, :cash, :positions, :count)");
        for (var command : pending) {
            insert.bind("wf", importId)
                  .bind("no", command.commandNo())
                  .bind("account", command.accountId())
                  .bind("cash", command.cashDelta())
                  .bind("positions", LineMatcher.encodePositions(command.positionDeltas()))
                  .bind("count", command.lineCount())
                  .add();
        }
        insert.execute();
        pending.clear();
    }

    /**
     * Step 4: a dry run of one chunk's commands against the accounts. Must run in a unit of work that is rolled back
     * afterwards: the adjusted accounts are discarded with it, and nothing may be appended. Records the event order each
     * account was at, so the apply can tell when an account changed in between (drift).
     */
    public static ChunkPreview preview(StatefulAggregateRepository<String, AccountEvent, Account> accounts, Handle handle, String importId, long chunk) {
        var commands  = StagingCommands.chunk(handle, importId, chunk);
        var cashDelta = BigDecimal.ZERO;
        var negative  = false;
        var orders    = new TreeMap<String, Long>();
        for (var command : commands) {
            var account = accounts.load(command.accountId());
            orders.put(command.accountId(), account.eventOrderOfLastRehydratedEvent().longValue());
            account.adjust(command.cashDelta(), command.positionDeltas(), StagingCommands.reference(importId, command.commandNo()));
            cashDelta = cashDelta.add(command.cashDelta());
            if (account.cash().signum() < 0) negative = true;
        }
        return new ChunkPreview(chunk, cashDelta, negative, orders);
    }

    /**
     * The statement that locks the event log's stream head row of every account in a chunk, in account order
     *
     * @param accountHeadTable the event log's stream head table of {@link Account#AGGREGATE_TYPE}
     */
    // Raw SQL on purpose: the event log has no API to lock several stream heads at once, and the drift check needs the
    // head rows locked (SELECT ... FOR UPDATE) until the applying transaction commits
    public static String lockAccountHeadsSql(String accountHeadTable) {
        PostgresqlUtil.checkIsValidTableOrColumnName(accountHeadTable);
        return "SELECT aggregate_id, version FROM " + accountHeadTable + " WHERE aggregate_id = ANY(:ids) ORDER BY aggregate_id FOR UPDATE";
    }

    /**
     * Step 7: applies one chunk's commands in the caller's transaction (its appends happen at the caller's commit).
     * Drift is checked before anything is appended: {@code lockAccountHeadsSql} locks every account's stream head row
     * and its event order is compared with the one the preview saw. When any account moved nothing is changed. The locks
     * are held until the caller commits, so no other writer can move one of these accounts in between.
     *
     * @return true when applied, false when the chunk drifted (nothing changed)
     */
    public static boolean apply(StatefulAggregateRepository<String, AccountEvent, Account> accounts, Handle handle, String lockAccountHeadsSql,
                                String importId, long chunk, Map<String, Long> expectedEventOrders) {
        var commands = StagingCommands.chunk(handle, importId, chunk);
        var ids      = commands.stream().map(AccountCommand::accountId).distinct().toArray(String[]::new);
        // The head row's version is the stream's last event order; locked in account order, so two applies never deadlock
        var heads = new HashMap<String, Long>(ids.length * 2);
        handle.createQuery(lockAccountHeadsSql)
              .bindArray("ids", String.class, (Object[]) ids)
              .map((rs, c) -> Map.entry(rs.getString(1), rs.getLong(2)))
              .forEach(e -> heads.put(e.getKey(), e.getValue()));
        for (var id : ids) {
            var expected = expectedEventOrders.get(id);
            if (expected == null || !expected.equals(heads.get(id))) return false;
        }
        for (var command : commands) {
            var account = accounts.load(command.accountId());
            if (account.eventOrderOfLastRehydratedEvent().longValue() != expectedEventOrders.get(command.accountId())) {
                // Cannot happen while the head rows are locked; reported as drift rather than appended over
                return false;
            }
            account.adjust(command.cashDelta(), command.positionDeltas(), StagingCommands.reference(importId, command.commandNo()));
            StagingCommands.markApplied(handle, importId, command.commandNo(), account.eventOrderOfLastAppliedEvent().longValue());
        }
        return true;
    }

    /**
     * Step 6: records an escalation for an import waiting on approval, once per {@code idempotencyKey}
     */
    public static void escalate(JdbcOperations jdbc, String idempotencyKey, String importId, String reason) {
        jdbc.update("INSERT INTO recon_escalations (idempotency_key, workflow_id, reason) VALUES (?, ?, ?) " +
                    "ON CONFLICT (idempotency_key) DO NOTHING",
                    idempotencyKey, importId, reason);
    }

    /**
     * Step 8: how far the account view is behind the applied commands of an import
     *
     * @param behind     applied accounts not yet in the view at their applied event order
     * @param cashTotal  the view's cash total over the import's applied accounts (meaningful once {@code behind} is 0)
     */
    public record ViewProgress(long behind, BigDecimal cashTotal) {}

    public static ViewProgress accountViewProgress(JdbcOperations jdbc, String importId) {
        Long behind = jdbc.queryForObject("SELECT count(*) FROM recon_staging_commands c LEFT JOIN recon_account_view v ON v.account_id = c.account_id " +
                                          "WHERE c.workflow_id = ? AND c.applied_event_order IS NOT NULL " +
                                          "AND (v.account_id IS NULL OR v.last_event_order < c.applied_event_order)",
                                          Long.class, importId);
        var total = jdbc.queryForObject("SELECT coalesce(sum(v.cash), 0) FROM recon_staging_commands c " +
                                        "JOIN recon_account_view v ON v.account_id = c.account_id " +
                                        "WHERE c.workflow_id = ? AND c.applied_event_order IS NOT NULL",
                                        BigDecimal.class, importId);
        return new ViewProgress(behind == null ? 0 : behind, total);
    }

    /**
     * Step 9: writes the import report in the caller's transaction, once per {@code reportId}
     */
    public static void writeReport(JdbcOperations jdbc, String reportId, String importId, WriteReport request) {
        jdbc.update("INSERT INTO recon_reports (report_id, workflow_id, outcome, chunks_applied, chunks_not_applied, note) " +
                    "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (report_id) DO NOTHING",
                    reportId, importId, request.outcome().name(), request.chunksApplied(),
                    request.chunksNotApplied().stream().map(String::valueOf).collect(Collectors.joining(",")), request.note());
    }

    /**
     * The chunk size both versions apply in
     */
    public static long chunkCount(long commandCount) {
        return (commandCount + ReconciliationImport.CHUNK_SIZE - 1) / ReconciliationImport.CHUNK_SIZE;
    }
}
