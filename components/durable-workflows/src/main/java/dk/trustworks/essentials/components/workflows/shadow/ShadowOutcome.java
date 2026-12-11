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

/**
 * How a shadow run ended.
 */
public sealed interface ShadowOutcome {
    record Completed(Object result) implements ShadowOutcome {}

    record Failed(String reason) implements ShadowOutcome {}

    /**
     * Nothing scripted is left and the workflow still waits.
     */
    record Waiting() implements ShadowOutcome {}

    record Diverged(String reason) implements ShadowOutcome {}

    /**
     * A live shadow of an instance that was terminated (G110): the history replayed up to the termination, and the
     * shadow stops there, as the instance did.
     */
    record Terminated(String reason) implements ShadowOutcome {}
}
