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

package dk.trustworks.essentials.components.workflows.activity;

import dk.trustworks.essentials.components.workflows.*;

import java.util.Optional;

/**
 * What an activity attempt knows about itself.
 */
public interface ActivityContext {
    WorkflowType workflowType();

    WorkflowId workflowId();

    StepId stepId();

    /**
     * The attempt number, starting at 1. It is the attempt's fencing token.
     */
    int attempt();

    /**
     * {@code <type name>:<workflowId>:<stepId>}, with {@code <workflowId>~<n>} for the workflow id in generation n > 0
     * (after a {@code continueAsNew}). The same on every attempt of the step, also after an upgrade renamed the step (it
     * keeps the id the step was scheduled under). The same step in another generation, or in a workflow of another type
     * with the same id, has another key. So does a step scheduled under the id of an earlier step that an upgrade dropped
     * or renamed: from the second scheduling under an id on, the key ends with {@code :<scheduling>}, e.g. {@code :2}.
     * <p>
     * In the type name, workflow id and step id, {@code %} is written {@code %25} and {@code :} is written {@code %3A}.
     * Use the key as it is; do not take it apart to read an id.
     */
    String idempotencyKey();

    /**
     * The attempt's {@link ActivityToken}: type, id, generation, step and attempt. An {@link AsyncActivity} hands its
     * {@link ActivityToken#toString()} to the other system, and the result is delivered with it (G105).
     */
    ActivityToken token();

    /**
     * Extends the attempt's lease and stores an optional progress checkpoint. Throttled: at most one write per
     * heartbeat interval.
     *
     * @throws ActivityLeaseLostException when another attempt has started
     */
    void heartbeat(Object checkpoint);

    /**
     * The last checkpoint stored by an earlier attempt of this step, so a retried attempt can resume.
     */
    <T> Optional<T> lastCheckpoint(Class<T> checkpointType);
}
