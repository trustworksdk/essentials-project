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

import dk.trustworks.essentials.components.workflows.StepId;

/**
 * The engine's signal that a {@link StepWorkflow#run} reached a step with no result yet. It extends {@link Error} so
 * that an ordinary {@code catch (Exception e)} in {@code run} does not swallow it. Never catch it: a
 * {@code catch (Throwable t)} or {@code catch (Error e)} around a step that does not rethrow it fails the transition
 * with {@link SuspensionSwallowedException}.
 */
public final class StepSuspension extends Error {
    private final StepId step;

    StepSuspension(StepId step) {
        super("Run suspended at step '" + step + "'. This is the engine's control flow: never catch it", null, false, false);
        this.step = step;
    }

    /**
     * @return the step id the run suspended at
     */
    public StepId step() {
        return step;
    }
}
