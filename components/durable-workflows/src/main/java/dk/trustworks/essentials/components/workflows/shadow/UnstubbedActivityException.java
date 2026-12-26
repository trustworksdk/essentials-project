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

/**
 * A {@link ShadowRun#strict()} run reached an activity with no stub. Thrown by {@link ShadowRun#run()}; the result up
 * to that point is in {@link #partialResult()}, its outcome {@link ShadowOutcome.Waiting} (the instance still waits for
 * the step).
 */
public final class UnstubbedActivityException extends RuntimeException {
    private final StepId          step;
    private final Class<?>        requestType;
    private final ShadowRunResult partialResult;

    public UnstubbedActivityException(StepId step, Class<?> requestType, ShadowRunResult partialResult) {
        super("Shadow run (strict) reached step '" + step + "' with request type " + requestType.getName() +
              ", which has no stub. Add .stub(" + requestType.getSimpleName() + ".class, ...) or run lenient()");
        this.step = step;
        this.requestType = requestType;
        this.partialResult = partialResult;
    }

    public StepId step() {
        return step;
    }

    public Class<?> requestType() {
        return requestType;
    }

    public ShadowRunResult partialResult() {
        return partialResult;
    }
}
