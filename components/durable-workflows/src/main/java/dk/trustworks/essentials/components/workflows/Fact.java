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

import com.fasterxml.jackson.annotation.*;

/**
 * Something that happened to a workflow. Facts are engine types; the application's own objects travel inside them.
 * <p>
 * A fact is persisted inside the engine's {@code FactIgnored} history record, so its JSON is part of the history's
 * contract (golden documents in the module's tests): the kind under the stable names below, an application object
 * wrapped in its class name. The Jackson annotations are from the annotation package Jackson 2 and 3 share.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
@JsonSubTypes({@JsonSubTypes.Type(value = Fact.Started.class, name = "Started"),
               @JsonSubTypes.Type(value = Fact.ActivityCompleted.class, name = "ActivityCompleted"),
               @JsonSubTypes.Type(value = Fact.ActivityFailed.class, name = "ActivityFailed"),
               @JsonSubTypes.Type(value = Fact.TimerFired.class, name = "TimerFired"),
               @JsonSubTypes.Type(value = Fact.SignalReceived.class, name = "SignalReceived"),
               @JsonSubTypes.Type(value = Fact.CancelRequested.class, name = "CancelRequested"),
               @JsonSubTypes.Type(value = Fact.Upgraded.class, name = "Upgraded")})
public sealed interface Fact {
    record Started(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object input) implements Fact {}

    record ActivityCompleted(StepId step,
                             @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object result) implements Fact {}

    /**
     * The step's retries are exhausted, or it failed with a non-retryable exception.
     */
    record ActivityFailed(StepId step, Failure failure) implements Fact {}

    record TimerFired(TimerId timer) implements Fact {}

    record SignalReceived(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object signal) implements Fact {}

    record CancelRequested(String reason) implements Fact {}

    /**
     * The instance was just upgraded from {@code from} to {@code to}; delivered once to the newer version, after the
     * upgrade has been checked against the history (design *Versioning* point 3b, G145). A version that has nothing to
     * do on an upgrade returns no effects. A version that needs data the older one never held schedules the step that
     * fetches it here. Replayed at the same point of the history like every other fact, so a later version must ask for
     * the same effects at it.
     */
    record Upgraded(WorkflowType from, WorkflowType to) implements Fact {
        public Upgraded {
            dk.trustworks.essentials.shared.FailFast.requireNonNull(from, "No from provided");
            dk.trustworks.essentials.shared.FailFast.requireNonNull(to, "No to provided");
        }
    }
}
