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

package dk.trustworks.essentials.components.workflows.upgrade;

import com.fasterxml.jackson.annotation.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * One value an upgrade's {@link PayloadConversion} changed, as recorded inside {@code WorkflowUpgraded} (design
 * *Versioning* point 3b, decision G143). The history is read through it: the entry at {@code order} carries
 * {@code value} in place of the payload it stores.
 * <p>
 * Persisted inside {@code WorkflowUpgraded} (stable name {@code wf.WorkflowUpgraded}); {@code value} is wrapped in its
 * class name, as every application object in the history is (G28).
 *
 * @param order        the position in the stored history of the entry whose payload is replaced
 * @param field        which payload of that entry is replaced
 * @param value        the converted value
 * @param activityType for a {@link Field#REQUEST} only: the activity type that handles the converted request, which a
 *                     worker runs the step with; it replaces the type the step was scheduled with, as a converted
 *                     request may belong to another activity. Null, and not written, for every other field
 */
public record ConvertedPayload(int order, Field field,
                               @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object value,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String activityType) {
    public ConvertedPayload {
        requireTrue(order >= 0, "order must be at least 0");
        requireNonNull(field, "No field provided");
        requireNonNull(value, "No value provided");
        if (field == Field.REQUEST) {
            requireNonNull(activityType, "A converted request needs the activity type that handles it");
        } else {
            requireTrue(activityType == null, "Only a converted request has an activity type");
        }
    }

    /** A converted input, result or signal, which has no activity type */
    public ConvertedPayload(int order, Field field, Object value) {
        this(order, field, value, null);
    }

    /**
     * The payload of a history entry that a conversion can replace
     */
    public enum Field {
        /** The workflow's input, in {@code WorkflowStarted} */
        INPUT,
        /** An activity's request, in {@code ActivityScheduled} */
        REQUEST,
        /** An activity's result, in {@code ActivityCompleted} */
        RESULT,
        /** A signal, in {@code SignalReceived} */
        SIGNAL
    }
}
