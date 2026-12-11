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

package dk.trustworks.essentials.components.workflows.dsl;

import dk.trustworks.essentials.components.workflows.*;

import java.time.Instant;
import java.util.List;

/**
 * A workflow written as one method, {@link #run}. The engine calls {@code run} again from the top on every
 * transition; each call ends at the first step that has no result yet, or returns the workflow's result. Only the
 * code between steps must be deterministic: read time with {@link StepContext#now()}, never call services directly.
 *
 * @param <INPUT>  the input the workflow is started with
 * @param <RESULT> the workflow's result
 */
public abstract class StepWorkflow<INPUT, RESULT> implements WorkflowDefinition<INPUT, StepJournal> {
    /**
     * Called by the engine on every transition, never by application code.
     */
    protected abstract RESULT run(INPUT input, StepContext ctx);

    @Override
    public final StepJournal initialState(INPUT input) {
        throw new UnsupportedOperationException("Built in phase 2");
    }

    @Override
    public final StepJournal evolve(StepJournal journal, Fact fact, Instant at) {
        throw new UnsupportedOperationException("Built in phase 2");
    }

    @Override
    public final List<Effect> decide(StepJournal journal, Fact fact, Instant at) {
        throw new UnsupportedOperationException("Built in phase 2");
    }
}
