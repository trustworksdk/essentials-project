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
 * The name of a workflow type, e.g. {@code OrderFulfilment}. Stable: it names the event-log aggregate type {@code wf_<name>} and the queue {@code wf:<name>}.
 */
public final class WorkflowName extends CharSequenceType<WorkflowName> implements Identifier {
    public WorkflowName(CharSequence value) {
        super(value);
    }

    public WorkflowName(String value) {
        super(value);
    }

    public static WorkflowName of(CharSequence value) {
        return new WorkflowName(value);
    }
}
