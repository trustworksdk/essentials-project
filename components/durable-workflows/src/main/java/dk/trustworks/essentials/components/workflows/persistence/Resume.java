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

import dk.trustworks.essentials.components.workflows.WorkflowId;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Queue message on {@code wf:<name>}: drive the instance again. In phase 3 it queues a {@link RunActivity} for every
 * open step and a {@link FireTimer} for every pending timer, appending nothing; an operator uses it to restart an
 * instance whose messages were dead-lettered (phase 7 adds divergence resolution). Part of the JSON contract (golden
 * document).
 *
 * @param workflowId the instance
 * @param generation the generation to resume (decision G3)
 */
public record Resume(WorkflowId workflowId, int generation) {
    public Resume {
        requireNonNull(workflowId, "No workflowId provided");
    }
}
