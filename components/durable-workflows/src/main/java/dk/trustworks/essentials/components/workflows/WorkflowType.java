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

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.FailFast.requireTrue;

/**
 * A workflow type's name and one of its versions. Each version is its own definition class (decision D4).
 *
 * @param name    the workflow type's name
 * @param version the version, 1 or higher
 */
public record WorkflowType(WorkflowName name, int version) {
    public WorkflowType {
        requireNonNull(name, "No name provided");
        requireTrue(version >= 1, "version must be 1 or higher");
    }

    public static WorkflowType of(String name, int version) {
        return new WorkflowType(WorkflowName.of(name), version);
    }
}
