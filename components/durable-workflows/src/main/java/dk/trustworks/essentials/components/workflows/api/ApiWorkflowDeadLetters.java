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

import dk.trustworks.essentials.components.workflows.WorkflowDeadLetters;
import dk.trustworks.essentials.shared.Exceptions;

import java.util.regex.Pattern;

/**
 * The dead-lettered queue messages of an instance's current generation: work that was given up without a record in the
 * history, so the instance's status does not show it
 *
 * @param count         see {@link WorkflowDeadLetters#count()}
 * @param lastErrorType the exception type of the last error, given to every reader; {@code null} unless the error's text
 *                      starts (after the root-cause prefix the queues may write) with a package-qualified class name
 *                      ending in {@code Exception} or {@code Error}
 * @param lastError     see {@link WorkflowDeadLetters#lastError()}; {@code null} unless the caller holds
 *                      {@link DurableWorkflowsRoles#WORKFLOW_PAYLOAD_READER}, as an exception's message may hold payload values
 * @param truncated     see {@link WorkflowDeadLetters#truncated()}
 */
public record ApiWorkflowDeadLetters(int count, String lastErrorType, String lastError, boolean truncated) {
    private static final Pattern ERROR_TYPE = Pattern.compile("^(?:" + Pattern.quote(Exceptions.ROOT_CAUSE_PREFIX) + ")?" +
                                                              "((?:[A-Za-z_$][\\w$]*\\.)+[\\w$]*(?:Exception|Error))(?=:|\\s|$)");

    /**
     * @param payloads false leaves {@code lastError} out; {@code lastErrorType} is the same either way
     */
    static ApiWorkflowDeadLetters from(WorkflowDeadLetters deadLetters, boolean payloads) {
        return new ApiWorkflowDeadLetters(deadLetters.count(), errorType(deadLetters.lastError()), payloads ? deadLetters.lastError() : null, deadLetters.truncated());
    }

    private static String errorType(String error) {
        if (error == null) {
            return null;
        }
        var type = ERROR_TYPE.matcher(error);
        return type.find() ? type.group(1) : null;
    }
}
