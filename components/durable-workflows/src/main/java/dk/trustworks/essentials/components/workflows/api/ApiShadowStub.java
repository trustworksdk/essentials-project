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

/**
 * The stubbed answer of every activity whose request is of {@code requestType} (a registered activity's request type):
 * either {@code result} read as {@code resultType} (a registered activity's result type, or one the application allowed),
 * or, when {@code failure} is set, a failed attempt with that message.
 * <p>
 * {@code exceptionType} (only with {@code failure}) is written as-is into the failure's {@code Failure.exceptionType},
 * so a definition that branches on the failure's type can be shadowed; no class is loaded from it. Absent, the failure's
 * type is {@link DefaultDurableWorkflowsApi.ShadowStubFailure}.
 */
public record ApiShadowStub(String requestType, String resultType, JsonNode result, String failure, String exceptionType) {
    public ApiShadowStub(String requestType, String resultType, JsonNode result, String failure) {
        this(requestType, resultType, result, failure, null);
    }
}
