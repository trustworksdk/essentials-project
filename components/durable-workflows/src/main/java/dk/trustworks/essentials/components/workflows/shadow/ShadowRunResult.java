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

package dk.trustworks.essentials.components.workflows.shadow;

import dk.trustworks.essentials.components.workflows.StepId;

import java.util.List;

/**
 * The result of a shadow run.
 *
 * @param replayed how many of the first {@code trace} entries replayed a live instance's recorded facts (phase 8); 0
 *                 for a shadow run from an input
 */
public record ShadowRunResult(ShadowOutcome outcome, List<TraceEntry> trace, List<StepId> unstubbed, Object finalState, int replayed) {
    public ShadowRunResult {
        trace = List.copyOf(trace);
        unstubbed = List.copyOf(unstubbed);
    }

    /** A result of a shadow run from an input: nothing replayed */
    public ShadowRunResult(ShadowOutcome outcome, List<TraceEntry> trace, List<StepId> unstubbed, Object finalState) {
        this(outcome, trace, unstubbed, finalState, 0);
    }
}
