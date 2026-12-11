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
 * Step 8: succeeds once the account view has caught up with every applied command (its event order for the account
 * is at or past the one the apply recorded); until then it throws {@link AccountViewBehindException} and the step's
 * retry schedule tries again.
 */
@WorkflowActivity("Reconciliation.AwaitAccountView")
public final class AwaitAccountViewActivity implements Activity<AwaitAccountView, ViewCaughtUp> {
    private final Jdbi jdbi;

    public AwaitAccountViewActivity(Jdbi jdbi) {
        this.jdbi = requireNonNull(jdbi, "No jdbi provided");
    }

    @Override
    public ViewCaughtUp execute(AwaitAccountView request, ActivityContext ctx) {
        var workflowId = ctx.workflowId().toString();
        return jdbi.withHandle(h -> {
            long behind = h.createQuery("SELECT count(*) FROM recon_staging_commands c LEFT JOIN recon_account_view v ON v.account_id = c.account_id " +
                                        "WHERE c.workflow_id = :wf AND c.applied_event_order IS NOT NULL " +
                                        "AND (v.account_id IS NULL OR v.last_event_order < c.applied_event_order)")
                           .bind("wf", workflowId)
                           .mapTo(Long.class)
                           .one();
            if (behind > 0) {
                throw new AccountViewBehindException(behind + " applied account(s) not yet in the account view");
            }
            return new ViewCaughtUp(h.createQuery("SELECT coalesce(sum(v.cash), 0) FROM recon_staging_commands c " +
                                                  "JOIN recon_account_view v ON v.account_id = c.account_id " +
                                                  "WHERE c.workflow_id = :wf AND c.applied_event_order IS NOT NULL")
                                     .bind("wf", workflowId)
                                     .mapTo(java.math.BigDecimal.class)
                                     .one());
        });
    }

    /**
     * Retryable: the view is still catching up
     */
    public static final class AccountViewBehindException extends RuntimeException {
        public AccountViewBehindException(String message) {
            super(message);
        }
    }
}
