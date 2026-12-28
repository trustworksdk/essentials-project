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

package dk.trustworks.essentials.components.workflows.api;

import java.util.List;

/**
 * An instance with its history: the status read from the history (never behind it), one page of the timeline of its
 * current generation, every step of that generation with all its attempts, and the dead letters that address that
 * generation. Only this detail shows the dead letters: {@link DurableWorkflowsApi#getInstances} does not return them
 *
 * @param timeline       the page's entries, oldest first; an entry's {@code position} counts from the start of the history
 * @param timelineTotal  how many entries the whole timeline has
 * @param timelineOffset how many entries come before the page; beyond {@code timelineTotal} when the caller asked for that
 * @param timelineLimit  the page size applied, after clamping
 * @param deadLetters    {@code null} when the queue's dead letters could not be read
 */
public record ApiWorkflowInstanceDetail(ApiWorkflowInstance instance, List<ApiTimelineEntry> timeline, int timelineTotal, long timelineOffset, int timelineLimit,
                                        List<ApiWorkflowStep> steps, ApiWorkflowDeadLetters deadLetters) {
    public ApiWorkflowInstanceDetail {
        timeline = List.copyOf(timeline);
        steps = List.copyOf(steps);
    }
}
