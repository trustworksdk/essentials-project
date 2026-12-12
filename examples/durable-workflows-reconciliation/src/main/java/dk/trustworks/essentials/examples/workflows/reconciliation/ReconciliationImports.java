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
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * E1's entry point: opens accounts, stores a counterparty file and starts its import, and passes on the approver's
 * decision. Everything after step 1 is {@link ReconciliationImport}'s. The JDBC calls run in the unit of work's Spring
 * transaction, so a file and the start of its import commit together.
 */
@Service
public class ReconciliationImports {
    private final DurableWorkflows                                             workflows;
    private final StatefulAggregateRepository<String, AccountEvent, Account>   accounts;
    private final EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory;
    private final JdbcTemplate                                                 jdbc;

    public ReconciliationImports(DurableWorkflows workflows,
                                 StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                                 EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory,
                                 JdbcTemplate jdbc) {
        this.workflows = requireNonNull(workflows, "No workflows provided");
        this.accounts = requireNonNull(accounts, "No accounts provided");
        this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
    }

    /** An account to open with {@link #openAccounts(List)} */
    public record OpeningBalance(String accountId, String externalRef, BigDecimal openingCash) {}

    /** Opens several accounts, and maps each counterparty's {@code externalRef} to its account, in one unit of work */
    public void openAccounts(List<OpeningBalance> openings) {
        requireNonNull(openings, "No openings provided");
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            openings.forEach(opening -> accounts.save(new Account(opening.accountId(), opening.openingCash())));
            jdbc.batchUpdate("INSERT INTO recon_account_directory (external_ref, account_id) VALUES (?, ?)",
                             openings.stream().map(o -> new Object[]{o.externalRef(), o.accountId()}).toList());
        });
    }

    /**
     * Step 1: stores the file and starts its import, in one unit of work. The file's sha256 is its id and the workflow
     * id's suffix, so uploading the same file twice starts one import.
     */
    public WorkflowId importFile(byte[] content) {
        requireNonNull(content, "No content provided");
        var sha256     = ReconciliationFile.sha256(content);
        var trailer    = ReconciliationFile.readTrailer(content);
        var workflowId = WorkflowId.of("recon-" + sha256);
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            int inserted = jdbc.update("INSERT INTO recon_files (file_id, size_bytes, sha256, content) VALUES (?, ?, ?, ?) ON CONFLICT (file_id) DO NOTHING",
                                       sha256, (long) content.length, sha256, content);
            if (inserted == 1) {
                workflows.start(ReconciliationImport.class, workflowId, new ImportFile(sha256, content.length, sha256, trailer));
            }
        });
        return workflowId;
    }

    public void approve(WorkflowId id, String by) {
        workflows.signal(ReconciliationImport.class, id, new Approved(by));
    }

    public void reject(WorkflowId id, String by, String reason) {
        workflows.signal(ReconciliationImport.class, id, new Rejected(by, reason));
    }

    public Optional<WorkflowStatus> status(WorkflowId id) {
        return workflows.status(ReconciliationImport.class, id);
    }

    public record Report(String reportId, String workflowId, Outcome outcome, long chunksApplied, String chunksNotApplied, String note) {}

    public Optional<Report> report(String reportId) {
        return jdbc.query("SELECT report_id, workflow_id, outcome, chunks_applied, chunks_not_applied, note FROM recon_reports WHERE report_id = ?",
                          (rs, n) -> new Report(rs.getString(1), rs.getString(2), Outcome.valueOf(rs.getString(3)), rs.getLong(4), rs.getString(5), rs.getString(6)),
                          reportId)
                   .stream()
                   .findFirst();
    }

    /** True when an account is already mapped to the counterparty's {@code externalRef} */
    public boolean hasAccountFor(String externalRef) {
        requireNonNull(externalRef, "No externalRef provided");
        return !jdbc.queryForList("SELECT account_id FROM recon_account_directory WHERE external_ref = ?", String.class, externalRef).isEmpty();
    }

    /**
     * One uploaded file and its import. {@code status} is null while the engine has no instance for the workflow id
     * (the file row and the start of its import commit together, so this is only seen for an instance cleaned up later)
     */
    public record ImportSummary(WorkflowId workflowId, long sizeBytes, Instant uploadedAt, WorkflowStatus status) {
        /**
         * Step 6: the checks failed and the import waits for {@link #approve} or {@link #reject}. A {@link WorkflowStatus}
         * names no signal: while an instance waits for one it has no open step, and it reports {@code WAITING_TIMER}
         * while the wait's timeout is pending ({@code WAITING_SIGNAL} once none is). The two waits of step 6
         * ({@code approval} and {@code approval-escalated}) are the only places {@link ReconciliationImport} waits
         * with no step open, so a waiting status here means a decision is due. A workflow with other waits would have
         * to record which one it is in (a table row, say) for this to stay true.
         */
        public boolean waitingForApproval() {
            return status != null
                    && (status.status() == WorkflowInstanceStatus.WAITING_TIMER || status.status() == WorkflowInstanceStatus.WAITING_SIGNAL)
                    && status.currentStep() == null;
        }
    }

    /**
     * The most recently uploaded files, newest first, each with its import's status. There is no import table: every
     * row in {@code recon_files} started exactly one import, whose id is {@code recon-<sha256>} (see {@link #importFile}).
     * The status is read per row from the engine, so keep {@code limit} small.
     */
    public List<ImportSummary> recentImports(int limit) {
        record FileRow(WorkflowId workflowId, long sizeBytes, Instant uploadedAt) {}
        var files = jdbc.query("SELECT sha256, size_bytes, uploaded_at FROM recon_files ORDER BY uploaded_at DESC, file_id LIMIT ?",
                               (rs, n) -> new FileRow(WorkflowId.of("recon-" + rs.getString(1)), rs.getLong(2), rs.getTimestamp(3).toInstant()),
                               limit);
        return files.stream()
                    .map(f -> new ImportSummary(f.workflowId(), f.sizeBytes(), f.uploadedAt(), status(f.workflowId()).orElse(null)))
                    .toList();
    }

    /** The import's report ids, written by its last step */
    public List<String> reportIds(WorkflowId id) {
        return jdbc.queryForList("SELECT report_id FROM recon_reports WHERE workflow_id = ?", String.class, id.toString());
    }
}
