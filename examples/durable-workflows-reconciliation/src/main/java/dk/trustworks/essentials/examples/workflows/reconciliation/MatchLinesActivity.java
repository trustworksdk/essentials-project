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

import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.LineMatcher.*;
import org.jdbi.v3.core.*;

import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 3: matches the staged lines to accounts through {@code recon_account_directory} and writes one command per
 * matched account to {@code recon_staging_commands}, in one transaction (a retry starts over). Unmatched lines are
 * breaks.
 * <p>
 * Memory stays bounded whatever the file's size: the lines are read through a server-side cursor ({@link #FETCH_SIZE}
 * rows at a time) on a connection of their own, and the commands are inserted {@link #BATCH_SIZE} at a time on the
 * writing transaction's connection. No statement ever runs on the connection whose cursor is open. The staged lines
 * were committed by step 2, so the reading connection sees all of them.
 */
@WorkflowActivity("Reconciliation.MatchLines")
public final class MatchLinesActivity implements Activity<MatchLines, Matched> {
    static final int BATCH_SIZE = 1_000;
    static final int FETCH_SIZE = 10_000;

    private final Jdbi jdbi;

    public MatchLinesActivity(Jdbi jdbi) {
        this.jdbi = requireNonNull(jdbi, "No jdbi provided");
    }

    @Override
    public Matched execute(MatchLines request, ActivityContext ctx) {
        var workflowId = ctx.workflowId().toString();
        // Jdbi.open() always takes a new connection, unlike a nested inTransaction, which reuses the thread's handle
        try (var reader = jdbi.open()) {
            return jdbi.inTransaction(writer -> {
                writer.createUpdate("DELETE FROM recon_staging_commands WHERE workflow_id = :wf").bind("wf", workflowId).execute();
                var pending = new ArrayList<AccountCommand>(BATCH_SIZE);
                // A PostgreSQL cursor needs a transaction; without one the driver reads the whole result into memory
                return reader.inTransaction(r -> {
                    try (var lines = r.createQuery("SELECT l.line_no, d.account_id, l.cash, l.instrument, l.quantity FROM recon_staging_lines l " +
                                                   "LEFT JOIN recon_account_directory d ON d.external_ref = l.external_ref " +
                                                   "WHERE l.workflow_id = :wf ORDER BY d.account_id NULLS LAST, l.line_no")
                                      .bind("wf", workflowId)
                                      .setFetchSize(FETCH_SIZE)
                                      .map((rs, c) -> new MatchedLine(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4), rs.getLong(5)))
                                      .iterator()) {
                        var result = LineMatcher.match(lines, command -> {
                            pending.add(command);
                            if (pending.size() == BATCH_SIZE) insert(writer, workflowId, pending);
                        });
                        insert(writer, workflowId, pending);
                        return new Matched(result.commandCount(), result.breakCount());
                    }
                });
            });
        }
    }

    /**
     * Inserts the pending commands as one batch and empties the list
     */
    static void insert(Handle writer, String workflowId, List<AccountCommand> pending) {
        if (pending.isEmpty()) return;
        var insert = writer.prepareBatch("INSERT INTO recon_staging_commands (workflow_id, command_no, account_id, cash_delta, positions, line_count) " +
                                         "VALUES (:wf, :no, :account, :cash, :positions, :count)");
        for (var command : pending) {
            insert.bind("wf", workflowId)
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
}
