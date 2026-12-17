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

import dk.trustworks.essentials.examples.workflows.reconciliation.LineMatcher.AccountCommand;
import org.jdbi.v3.core.Handle;

import java.util.List;

/**
 * Reads and writes {@code recon_staging_commands}
 */
final class StagingCommands {
    private StagingCommands() {
    }

    static List<AccountCommand> chunk(Handle handle, String workflowId, long chunk) {
        long from = chunk * ReconciliationImport.CHUNK_SIZE;
        return handle.createQuery("SELECT command_no, account_id, cash_delta, positions, line_count FROM recon_staging_commands " +
                                  "WHERE workflow_id = :wf AND command_no >= :from AND command_no < :to ORDER BY command_no")
                     .bind("wf", workflowId)
                     .bind("from", from)
                     .bind("to", from + ReconciliationImport.CHUNK_SIZE)
                     .map((rs, ctx) -> new AccountCommand(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3),
                                                          LineMatcher.decodePositions(rs.getString(4)), rs.getInt(5)))
                     .list();
    }

    static void markApplied(Handle handle, String workflowId, long commandNo, long eventOrder) {
        handle.createUpdate("UPDATE recon_staging_commands SET applied_event_order = :order WHERE workflow_id = :wf AND command_no = :no")
              .bind("order", eventOrder)
              .bind("wf", workflowId)
              .bind("no", commandNo)
              .execute();
    }

    static String reference(String workflowId, long commandNo) {
        return workflowId + "#" + commandNo;
    }
}
