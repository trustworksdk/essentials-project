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
import dk.trustworks.essentials.examples.workflows.reconciliation.file.*;
import org.jdbi.v3.core.Jdbi;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 2: parses the stored file into {@code recon_staging_lines}. Not transactional: every batch of lines is
 * inserted in its own short transaction and then checkpointed with a heartbeat, so a retried attempt resumes at the
 * line after the last checkpoint instead of at line 0. Inserts are idempotent, so lines written after the last
 * checkpoint by a lost attempt are skipped.
 * <p>
 * A file that does not follow the format fails with {@link MalformedReconciliationFileException}, which the step's
 * retry schedule lists as non-retryable.
 */
@WorkflowActivity("Reconciliation.ParseFile")
public final class ParseFileActivity implements Activity<ParseFile, Parsed> {
    static final int BATCH_SIZE = 10_000;

    private final Jdbi                 jdbi;
    private final ReconciliationFaults faults;

    public ParseFileActivity(Jdbi jdbi) {
        this(jdbi, ReconciliationFaults.NONE);
    }

    /** For the fault gate (test sources), which places crashes through {@link ReconciliationFaults} */
    ParseFileActivity(Jdbi jdbi, ReconciliationFaults faults) {
        this.jdbi = requireNonNull(jdbi, "No jdbi provided");
        this.faults = requireNonNull(faults, "No faults provided");
    }

    @Override
    public Parsed execute(ParseFile request, ActivityContext ctx) throws Exception {
        var  workflowId = ctx.workflowId().toString();
        long from       = ctx.lastCheckpoint(ParseCheckpoint.class).map(ParseCheckpoint::lineOffset).orElse(0L);
        faults.parseStarted(ctx.workflowId(), from);
        var content = jdbi.withHandle(h -> h.createQuery("SELECT content FROM recon_files WHERE file_id = :id")
                                            .bind("id", request.fileId())
                                            .map((rs, c) -> rs.getBytes(1))
                                            .findOne())
                          .orElseThrow(() -> new IllegalStateException("No stored file '" + request.fileId() + "'"));
        if (!ReconciliationFile.sha256(content).equals(request.sha256())) {
            throw new MalformedReconciliationFileException("The stored file '" + request.fileId() + "' does not match its sha256");
        }

        var batch = new ArrayList<ReconciliationFile.Line>(BATCH_SIZE);
        ReconciliationFile.forEachLine(new ByteArrayInputStream(content), from, line -> {
            batch.add(line);
            if (batch.size() == BATCH_SIZE) {
                flush(workflowId, batch, ctx);
            }
        });
        flush(workflowId, batch, ctx);

        return jdbi.withHandle(h -> h.createQuery("SELECT count(*), coalesce(sum(cash), 0) FROM recon_staging_lines WHERE workflow_id = :wf")
                                     .bind("wf", workflowId)
                                     .map((rs, c) -> new Parsed(rs.getLong(1), rs.getBigDecimal(2)))
                                     .one());
    }

    private void flush(String workflowId, List<ReconciliationFile.Line> batch, ActivityContext ctx) {
        if (batch.isEmpty()) return;
        jdbi.useTransaction(h -> {
            var insert = h.prepareBatch("INSERT INTO recon_staging_lines (workflow_id, line_no, external_ref, cash, instrument, quantity) " +
                                        "VALUES (:wf, :no, :ref, :cash, :instrument, :quantity) ON CONFLICT DO NOTHING");
            for (var line : batch) {
                insert.bind("wf", workflowId)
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
        ctx.heartbeat(new ParseCheckpoint(next));
        batch.clear();
        faults.parseCheckpointed(ctx.workflowId(), next);
    }
}
