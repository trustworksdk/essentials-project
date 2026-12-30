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

import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;

import java.util.List;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The history of an instance's current generation and the status derived from that same read
 * ({@link DurableWorkflows#instanceHistory})
 *
 * @param status  the status, as {@link DurableWorkflows#status(WorkflowName, WorkflowId)} returns it
 * @param history the records as stored, as {@link DurableWorkflows#history} returns them
 */
public record WorkflowInstanceHistory(WorkflowStatus status, List<HistoryEvent> history) {
    public WorkflowInstanceHistory {
        requireNonNull(status, "No status provided");
        history = List.copyOf(requireNonNull(history, "No history provided"));
    }
}
