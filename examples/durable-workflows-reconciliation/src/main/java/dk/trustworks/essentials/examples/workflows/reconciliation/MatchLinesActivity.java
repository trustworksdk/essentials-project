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
import org.jdbi.v3.core.Jdbi;

import java.util.ArrayList;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 3: matches the staged lines to accounts through {@code recon_account_directory} and writes one command per
 * matched account to {@code recon_staging_commands}, in one transaction (a retry starts over). Unmatched lines are
 * breaks.
 */
@WorkflowActivity("Reconciliation.MatchLines")
public final class MatchLinesActivity implements Activity<MatchLines, Matched> {
    static final int BATCH_SIZE = 1_000;

    private final Jdbi jdbi;

    public MatchLinesActivity(Jdbi jdbi) {
        this.jdbi = requireNonNull(jdbi, "No jdbi provided");
    }

    @Override
    public Matched execute(MatchLines request, ActivityContext ctx) {
        var workflowId = ctx.workflowId().toString();
        return jdbi.inTransaction(h -> {
            h.createUpdate("DELETE FROM recon_staging_commands WHERE workflow_id = :wf").bind("wf", workflowId).execute();
            var pending = new ArrayList<AccountCommand>(BATCH_SIZE);
            Runnable flush = () -> {
                if (pending.isEmpty()) return;
                var insert = h.prepareBatch("INSERT INTO recon_staging_commands (workflow_id, command_no, account_id, cash_delta, positions, line_count) " +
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
            };
            // Buffer every line before inserting, so no statement runs on the connection while the cursor is open
            var lines = h.createQuery("SELECT l.line_no, d.account_id, l.cash, l.instrument, l.quantity FROM recon_staging_lines l " +
                                      "LEFT JOIN recon_account_directory d ON d.external_ref = l.external_ref " +
                                      "WHERE l.workflow_id = :wf ORDER BY d.account_id NULLS LAST, l.line_no")
                         .bind("wf", workflowId)
                         .setFetchSize(10_000)
                         .map((rs, c) -> new MatchedLine(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4), rs.getLong(5)))
                         .list();
            var result = LineMatcher.match(lines.iterator(), command -> {
                pending.add(command);
                if (pending.size() == BATCH_SIZE) flush.run();
            });
            flush.run();
            return new Matched(result.commandCount(), result.breakCount());
        });
    }
}
