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
 * The placeholder result of an unstubbed activity in a {@link ShadowRun#lenient()} run. A definition's patterns on its
 * own result types do not match it, so the run usually takes the definition's default branch from there.
 *
 * @param step    the step that had no stub
 * @param request the request it was scheduled with
 */
public record UnstubbedResult(StepId step, Object request) {
}
