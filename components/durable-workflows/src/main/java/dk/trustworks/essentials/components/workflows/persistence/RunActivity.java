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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Queue message on {@code wf:<name>}: run attempt {@code attempt} of step {@code stepId}. A message whose generation,
 * step or attempt is no longer current is acknowledged and ignored. Part of the JSON contract (golden document).
 *
 * @param workflowId the instance
 * @param generation the generation the step was scheduled in (decision G3)
 * @param stepId     the step
 * @param attempt    the attempt, starting at 1
 */
public record RunActivity(WorkflowId workflowId, int generation, StepId stepId, int attempt) {
    public RunActivity {
        requireNonNull(workflowId, "No workflowId provided");
        requireNonNull(stepId, "No stepId provided");
        requireTrue(attempt >= 1, "attempt must be 1 or higher");
    }
}
