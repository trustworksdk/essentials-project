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
 * One record of an instance's history, readable: its position, time and kind ({@code FACT} for what happened to the
 * instance, {@code EFFECT} for what {@code decide} asked for, {@code ENGINE} for the engine's own bookkeeping), the
 * record name, the step or timer it concerns, the attempt, a one-line summary and the payload it carries (an input,
 * request, result or signal) with its type, or null
 */
public record ApiTimelineEntry(int position, Instant at, String kind, String event, String step, Integer attempt, String summary,
                               String payloadType, JsonNode payload) {
}
