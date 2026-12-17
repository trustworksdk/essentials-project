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
 * A workflow definition or an activity was refused at registration (enforcement layer 1). The message names the
 * class and the rule it broke.
 */
public final class WorkflowRegistrationException extends RuntimeException {
    public WorkflowRegistrationException(String message) {
        super(message);
    }

    public WorkflowRegistrationException(String message, Throwable cause) {
        super(message, cause);
    }
}
