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

import java.time.Instant;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Queue message on {@code wf:<name>}, queued with the timer's duration as delivery delay: fire timer {@code timerId}.
 * Ignored unless the history shows the timer pending with this very due time, so a cancelled timer, or one cancelled
 * and started again under the same id, is never fired by a stale message. Part of the JSON contract (golden document).
 *
 * @param workflowId the instance
 * @param generation the generation the timer was started in (decision G3)
 * @param timerId    the timer
 * @param dueAt      the due time recorded by {@code TimerStarted}
 */
public record FireTimer(WorkflowId workflowId, int generation, TimerId timerId, Instant dueAt) {
    public FireTimer {
        requireNonNull(workflowId, "No workflowId provided");
        requireNonNull(timerId, "No timerId provided");
        requireNonNull(dueAt, "No dueAt provided");
    }
}
