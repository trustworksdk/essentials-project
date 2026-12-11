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
import org.jdbi.v3.core.Jdbi;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 6: records an escalation for an import waiting on approval. Idempotent by the attempt's idempotency key, so a
 * retried attempt does not escalate twice.
 */
@WorkflowActivity("Reconciliation.Escalate")
public final class EscalateActivity implements Activity<Escalate, Escalated> {
    private final Jdbi jdbi;

    public EscalateActivity(Jdbi jdbi) {
        this.jdbi = requireNonNull(jdbi, "No jdbi provided");
    }

    @Override
    public Escalated execute(Escalate request, ActivityContext ctx) {
        jdbi.useHandle(h -> h.createUpdate("INSERT INTO recon_escalations (idempotency_key, workflow_id, reason) VALUES (:key, :wf, :reason) " +
                                           "ON CONFLICT (idempotency_key) DO NOTHING")
                             .bind("key", ctx.idempotencyKey())
                             .bind("wf", ctx.workflowId().toString())
                             .bind("reason", request.reason())
                             .execute());
        return new Escalated();
    }
}
