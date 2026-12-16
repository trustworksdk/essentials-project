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

import tools.jackson.databind.JsonNode;

import java.time.*;
import java.util.*;

/**
 * A shadow run (dry-run) request. Read-only: nothing is appended, queued or run for real.
 * <ul>
 *     <li>{@code workflowId} set: shadow that live instance from its history; {@code input} must then be absent.
 *     Otherwise {@code input} is required: a fresh run from that input, read as the definition's input type.</li>
 *     <li>Which definition: {@code definitionClass} (the class name of a registered version of the type), or
 *     {@code version}, or neither: the instance's own version for a live shadow, the latest registered one otherwise.</li>
 *     <li>{@code stubs}, {@code signals}: see {@link ApiShadowStub}, {@link ApiShadowSignal}.</li>
 *     <li>{@code mode}: {@code STRICT} (default; an unstubbed activity fails the run) or {@code LENIENT} (it completes
 *     with a placeholder and is listed in {@code unstubbed}).</li>
 *     <li>{@code startingAt}: a live shadow's continuation start (default: its history's last entry), never earlier
 *     than that entry. Only with {@code workflowId}: refused ({@link IllegalArgumentException}) without one.</li>
 * </ul>
 */
public record ApiShadowRequest(String workflowId, Integer version, String definitionClass, JsonNode input, List<ApiShadowStub> stubs,
                               List<ApiShadowSignal> signals, String mode, Instant startingAt) {
}
