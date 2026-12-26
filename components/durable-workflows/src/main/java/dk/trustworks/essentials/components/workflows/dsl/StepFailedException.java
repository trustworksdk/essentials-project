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

package dk.trustworks.essentials.components.workflows.dsl;

import dk.trustworks.essentials.components.workflows.*;

/**
 * Thrown by {@link StepContext#step} when the history records the step as failed.
 */
public final class StepFailedException extends RuntimeException {
    private final StepId   step;
    private final Failure  failure;

    public StepFailedException(StepId step, Failure failure) {
        super("Step '" + step + "' failed: " + failure.message());
        this.step = step;
        this.failure = failure;
    }

    public StepId step() {
        return step;
    }

    public Failure failure() {
        return failure;
    }
}
