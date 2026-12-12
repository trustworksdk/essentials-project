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
import org.springframework.stereotype.Component;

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
@Component
@WorkflowActivity("Reconciliation.MatchLines")
public class MatchLinesActivity implements Activity<MatchLines, Matched> {
    static final int BATCH_SIZE = ReconciliationSteps.MATCH_BATCH_SIZE;
    static final int FETCH_SIZE = ReconciliationSteps.MATCH_FETCH_SIZE;

    private final Jdbi jdbi;

    public MatchLinesActivity(Jdbi jdbi) {
        this.jdbi = requireNonNull(jdbi, "No jdbi provided");
    }

    @Override
    public Matched execute(MatchLines request, ActivityContext ctx) {
        return ReconciliationSteps.match(jdbi, ctx.workflowId().toString());
    }
}
