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
package dk.trustworks.essentials.components.adminapi.rest.workflows;

/**
 * Answer to a durable workflows operator action (signal, cancel, terminate, retry, resume) that reached an existing
 * instance. An action on an unknown instance answers {@code 404} instead, so {@code accepted} is always {@code true} in
 * a {@code 200} response; it is an object rather than an empty body so the action can grow fields without breaking
 * clients.
 *
 * @param accepted the instance existed and the action was handed to the engine
 */
public record DurableWorkflowsActionResult(boolean accepted) {
}
