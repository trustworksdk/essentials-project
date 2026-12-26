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

import dk.trustworks.essentials.components.foundation.schema.*;

import java.util.List;

/**
 * Every table of the example, described as {@link SchemaChange}s for the schema harness. No other class runs DDL.
 * <p>
 * Large data stays here, keyed by workflow id; the workflow's history holds only references, counts and totals.
 */
public final class ReconciliationSchema implements EssentialsSchemaContributor {
    public static final String MODULE_ID = "durable-workflows-reconciliation";

    @Override
    public String moduleId() {
        return MODULE_ID;
    }

    @Override
    public int order() {
        return SchemaOrder.ORDER_APPLICATION;
    }

    @Override
    public List<SchemaChange> contribute(SchemaContext context) {
        return List.of(
                SchemaChange.once("recon-files-v1", "recon_files",
                                  "CREATE TABLE IF NOT EXISTS recon_files (file_id TEXT PRIMARY KEY, size_bytes BIGINT NOT NULL, " +
                                  "sha256 TEXT NOT NULL, content BYTEA NOT NULL, uploaded_at TIMESTAMPTZ NOT NULL DEFAULT now())")
                            .describedAs("Uploaded reconciliation files, by reference"),
                SchemaChange.once("recon-account-directory-v1", "recon_account_directory",
                                  "CREATE TABLE IF NOT EXISTS recon_account_directory (external_ref TEXT PRIMARY KEY, account_id TEXT NOT NULL)")
                            .describedAs("The counterparty's account references, mapped to account ids"),
                SchemaChange.once("recon-staging-lines-v1", "recon_staging_lines",
                                  "CREATE TABLE IF NOT EXISTS recon_staging_lines (workflow_id TEXT NOT NULL, line_no BIGINT NOT NULL, " +
                                  "external_ref TEXT NOT NULL, cash NUMERIC(20, 2) NOT NULL, instrument TEXT NOT NULL, quantity BIGINT NOT NULL, " +
                                  "PRIMARY KEY (workflow_id, line_no))")
                            .describedAs("Parsed file lines, per workflow"),
                SchemaChange.once("recon-staging-commands-v1", "recon_staging_commands",
                                  "CREATE TABLE IF NOT EXISTS recon_staging_commands (workflow_id TEXT NOT NULL, command_no BIGINT NOT NULL, " +
                                  "account_id TEXT NOT NULL, cash_delta NUMERIC(20, 2) NOT NULL, positions TEXT NOT NULL, line_count INT NOT NULL, " +
                                  "applied_event_order BIGINT, PRIMARY KEY (workflow_id, command_no))")
                            .describedAs("One account command per matched account, per workflow; applied_event_order is set by the apply"),
                SchemaChange.once("recon-account-view-v1", "recon_account_view",
                                  "CREATE TABLE IF NOT EXISTS recon_account_view (account_id TEXT PRIMARY KEY, cash NUMERIC(20, 2) NOT NULL, " +
                                  "last_event_order BIGINT NOT NULL, last_global_order BIGINT NOT NULL)")
                            .describedAs("The account view: cash balance per account, from a CONTIGUOUS event-log subscription"),
                SchemaChange.once("recon-account-view-positions-v1", "recon_account_view_positions",
                                  "CREATE TABLE IF NOT EXISTS recon_account_view_positions (account_id TEXT NOT NULL, instrument TEXT NOT NULL, " +
                                  "quantity BIGINT NOT NULL, PRIMARY KEY (account_id, instrument))")
                            .describedAs("The account view: positions per account"),
                SchemaChange.once("recon-escalations-v1", "recon_escalations",
                                  "CREATE TABLE IF NOT EXISTS recon_escalations (idempotency_key TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, " +
                                  "reason TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now())")
                            .describedAs("Escalations sent for imports waiting on approval"),
                SchemaChange.once("recon-reports-v1", "recon_reports",
                                  "CREATE TABLE IF NOT EXISTS recon_reports (report_id TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, outcome TEXT NOT NULL, " +
                                  "chunks_applied BIGINT NOT NULL, chunks_not_applied TEXT NOT NULL, note TEXT NOT NULL, " +
                                  "created_at TIMESTAMPTZ NOT NULL DEFAULT now())")
                            .describedAs("Import reports"));
    }
}
