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
 * Queue message on {@code wf:<name>}, queued by the claim of an external or asynchronous activity attempt with the
 * attempt's deadline as delivery delay (decision G33): check whether attempt {@code attempt} of step {@code stepId} has
 * run out of lease or start-to-close time. A heartbeat moves the deadline on, so a message that arrives early is queued
 * again for the new deadline; one whose generation, step or attempt is no longer current is acknowledged and ignored.
 * It is not a {@link FireTimer}: a {@code FireTimer} names a workflow timer the history shows pending (G27), an attempt
 * deadline is the engine's own. Part of the JSON contract (golden document).
 *
 * @param workflowId the instance
 * @param generation the generation the attempt was claimed in (decision G3)
 * @param stepId     the step
 * @param attempt    the attempt the deadline belongs to
 */
public record ActivityDeadline(WorkflowId workflowId, int generation, StepId stepId, int attempt) {
    public ActivityDeadline {
        requireNonNull(workflowId, "No workflowId provided");
        requireNonNull(stepId, "No stepId provided");
        requireTrue(attempt >= 1, "attempt must be 1 or higher");
    }
}
