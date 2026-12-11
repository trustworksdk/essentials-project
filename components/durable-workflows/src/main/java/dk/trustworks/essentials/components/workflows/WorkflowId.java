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

import dk.trustworks.essentials.types.*;

/**
 * Identifies one workflow instance within its workflow type. Chosen by the caller, usually the business key (decision P2).
 * <p>
 * A workflow id never contains {@value #GENERATION_SEPARATOR}: the engine names the stream of a later generation
 * {@code <id>~<n>} (decision G3), so an id with it could be mistaken for another instance's generation.
 */
public final class WorkflowId extends CharSequenceType<WorkflowId> implements Identifier {
    /** Separates a workflow id from its generation in a stream id ({@code <id>~<n>}); refused in a workflow id */
    public static final char GENERATION_SEPARATOR = '~';

    public WorkflowId(CharSequence value) {
        super(requireNoSeparator(value));
    }

    public WorkflowId(String value) {
        super(requireNoSeparator(value));
    }

    private static <T extends CharSequence> T requireNoSeparator(T value) {
        if (value != null && value.toString().indexOf(GENERATION_SEPARATOR) >= 0) {
            throw new IllegalArgumentException("A WorkflowId cannot contain '" + GENERATION_SEPARATOR + "', which separates an id from its generation: " + value);
        }
        return value;
    }

    public static WorkflowId of(CharSequence value) {
        return new WorkflowId(value);
    }
}
