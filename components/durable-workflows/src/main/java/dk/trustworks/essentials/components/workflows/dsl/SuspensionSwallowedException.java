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

/**
 * A {@link StepWorkflow#run} returned, or threw something other than the engine's {@link StepSuspension}, after a step
 * suspended it: the run caught the suspension ({@code catch (Throwable t)}, {@code catch (Error e)}) and went on. The
 * transition fails and nothing is recorded, because the code after the swallowed suspension ran with a step result it
 * did not have.
 */
public final class SuspensionSwallowedException extends IllegalStateException {
    public SuspensionSwallowedException(String message, Throwable cause) {
        super(message, cause);
    }
}
