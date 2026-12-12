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
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.stereotype.Component;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Step 8: succeeds once the account view has caught up with every applied command (its event order for the account
 * is at or past the one the apply recorded); until then it throws {@link AccountViewBehindException} and the step's
 * retry schedule tries again.
 */
@Component
@WorkflowActivity("Reconciliation.AwaitAccountView")
public class AwaitAccountViewActivity implements Activity<AwaitAccountView, ViewCaughtUp> {
    private final JdbcOperations jdbc;

    public AwaitAccountViewActivity(JdbcOperations jdbc) {
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
    }

    @Override
    public ViewCaughtUp execute(AwaitAccountView request, ActivityContext ctx) {
        var progress = ReconciliationSteps.accountViewProgress(jdbc, ctx.workflowId().toString());
        if (progress.behind() > 0) {
            throw new AccountViewBehindException(progress.behind() + " applied account(s) not yet in the account view");
        }
        return new ViewCaughtUp(progress.cashTotal());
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
