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

package dk.trustworks.essentials.components.workflows;

/**
 * Options of {@link DurableWorkflows#start(WorkflowType, WorkflowId, Object, StartOptions)}.
 * <p>
 * The business key is recorded in the instance's {@code WorkflowStarted} and shown by the instances view
 * ({@code wf_instances.business_key}); it is not indexed and not unique (decision P2), as the {@link WorkflowId} is
 * usually the business key already. It is part of the start's idempotency: a repeated start that gives a business key
 * is refused when the instance was started with another one.
 *
 * @param businessKey the optional business key, or {@code null}; not blank when given
 */
public record StartOptions(String businessKey) {
    private static final StartOptions NONE = new StartOptions(null);

    public StartOptions {
        if (businessKey != null && businessKey.isBlank()) {
            throw new IllegalArgumentException("A business key cannot be blank");
        }
    }

    /**
     * @return no options: no business key
     */
    public static StartOptions none() {
        return NONE;
    }

    /**
     * @return options carrying {@code businessKey}
     */
    public static StartOptions withBusinessKey(String businessKey) {
        if (businessKey == null) {
            throw new IllegalArgumentException("No businessKey provided");
        }
        return new StartOptions(businessKey);
    }
}
