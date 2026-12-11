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

package dk.trustworks.essentials.components.workflows;

import dk.trustworks.essentials.components.workflows.shadow.ShadowRun;

import java.util.Optional;

/**
 * Starts, signals and cancels workflow instances. Each call is a transition and joins the caller's unit of work when
 * there is one. Every call that addresses an existing instance names its workflow type, because a workflow id is
 * unique only within its type.
 */
public interface DurableWorkflows {
    /**
     * Starts an instance with the highest registered version of the definition's type. Idempotent by id: an equal
     * input returns the existing instance, a different one is refused.
     */
    default WorkflowType start(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object input) {
        return start(definition, id, input, StartOptions.none());
    }

    /**
     * {@link #start(Class, WorkflowId, Object)} with options, such as a business key recorded with the instance.
     * Idempotent by id, input and the business key when one is given.
     */
    WorkflowType start(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object input, StartOptions options);

    /**
     * Starts an instance with the given type and version.
     */
    default WorkflowType start(WorkflowType type, WorkflowId id, Object input) {
        return start(type, id, input, StartOptions.none());
    }

    /**
     * {@link #start(WorkflowType, WorkflowId, Object)} with options, such as a business key recorded with the instance.
     */
    WorkflowType start(WorkflowType type, WorkflowId id, Object input, StartOptions options);

    /**
     * Delivers a signal. Refused for an unknown or completed instance.
     */
    void signal(WorkflowName type, WorkflowId id, Object signal);

    void signal(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object signal);

    /**
     * Requests cancellation: the instance runs its compensations, then fails.
     */
    void cancel(WorkflowName type, WorkflowId id, String reason);

    void cancel(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, String reason);

    /**
     * Stops the instance at once, with no compensation.
     */
    void terminate(WorkflowName type, WorkflowId id, String reason);

    /**
     * Reads the instance's history in the caller's unit of work (or a new one), so the result includes the caller's own
     * writes; lists and counts come from the instances view instead, which follows the history asynchronously.
     *
     * @return the instance's current status; empty when it does not exist
     */
    Optional<WorkflowStatus> status(WorkflowName type, WorkflowId id);

    Optional<WorkflowStatus> status(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id);

    /**
     * Delivers the result of an {@code AsyncActivity} attempt. A result for an attempt that is no longer current is
     * recorded as ignored.
     */
    void completeActivity(WorkflowName type, WorkflowId id, StepId step, int attempt, Object result);

    void failActivity(WorkflowName type, WorkflowId id, StepId step, int attempt, Failure failure);

    /**
     * A shadow run (dry-run) of a definition: nothing is persisted.
     */
    ShadowRun shadow(Class<? extends WorkflowDefinition<?, ?>> definition);

    /**
     * A shadow run continuing from a live instance's history, read-only.
     */
    ShadowRun shadow(WorkflowName type, WorkflowId id);
}
