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

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Which instances {@link DurableWorkflowsQueries} lists or counts. Every criterion is optional; the default is every
 * instance, first page of 100.
 *
 * @param type     only instances of this workflow type, or {@code null} for every type
 * @param version  only instances running this version, or {@code null} for every version
 * @param statuses only instances in one of these statuses; empty for every status
 * @param offset   rows to skip (listing only)
 * @param limit    rows to return at most (listing only)
 */
public record WorkflowInstanceFilter(WorkflowName type, Integer version, Set<WorkflowInstanceStatus> statuses, long offset, int limit) {
    public static final int DEFAULT_LIMIT = 100;

    public WorkflowInstanceFilter {
        statuses = statuses == null || statuses.isEmpty() ? Set.of() : Set.copyOf(statuses);
        requireTrue(version == null || version >= 1, "version must be 1 or higher");
        requireTrue(offset >= 0, "offset must be 0 or higher");
        requireTrue(limit >= 1, "limit must be 1 or higher");
    }

    /** @return every instance, first page of {@value #DEFAULT_LIMIT} */
    public static WorkflowInstanceFilter all() {
        return new WorkflowInstanceFilter(null, null, Set.of(), 0, DEFAULT_LIMIT);
    }

    public WorkflowInstanceFilter withType(WorkflowName type) {
        return new WorkflowInstanceFilter(requireNonNull(type, "No type provided"), version, statuses, offset, limit);
    }

    /** @return the filter narrowed to {@code type}'s name and version */
    public WorkflowInstanceFilter withType(WorkflowType type) {
        requireNonNull(type, "No type provided");
        return new WorkflowInstanceFilter(type.name(), type.version(), statuses, offset, limit);
    }

    public WorkflowInstanceFilter withVersion(int version) {
        return new WorkflowInstanceFilter(type, version, statuses, offset, limit);
    }

    public WorkflowInstanceFilter withStatuses(WorkflowInstanceStatus... statuses) {
        requireNonNull(statuses, "No statuses provided");
        return withStatuses(Set.of(statuses));
    }

    public WorkflowInstanceFilter withStatuses(Set<WorkflowInstanceStatus> statuses) {
        return new WorkflowInstanceFilter(type, version, requireNonNull(statuses, "No statuses provided"), offset, limit);
    }

    public WorkflowInstanceFilter page(long offset, int limit) {
        return new WorkflowInstanceFilter(type, version, statuses, offset, limit);
    }
}
