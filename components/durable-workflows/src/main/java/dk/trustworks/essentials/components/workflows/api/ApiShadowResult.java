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

import java.util.List;

/**
 * The outcome of a shadow run: {@code outcome} ({@code COMPLETED}, {@code FAILED}, {@code WAITING}, {@code DIVERGED},
 * {@code TERMINATED}), its reason or result, the trace, the steps that had no stub ({@code LENIENT}) and how many
 * trace entries replayed a live instance's history. {@code resultType} is the class name of a completed run's
 * result, shown also when {@code result} is redacted. {@code upgradeFromVersion} is the version a previewed upgrade
 * started from (a live shadow under another version with a registered upgrade); null when no upgrade was previewed
 */
public record ApiShadowResult(String outcome, String reason, String resultType, JsonNode result, List<ApiShadowTraceEntry> trace, List<String> unstubbed, int replayed,
                              Integer upgradeFromVersion) {
}
