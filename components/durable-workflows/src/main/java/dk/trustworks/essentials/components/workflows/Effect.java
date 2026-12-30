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

import java.time.Duration;

/**
 * Something a workflow asks for. Returned by {@link WorkflowDefinition#decide}.
 */
public sealed interface Effect {
    record ScheduleActivity(StepId step, Object request, ActivityOptions options) implements Effect {}

    record StartTimer(TimerId timer, Duration after) implements Effect {}

    record CancelTimer(TimerId timer) implements Effect {}

    record Complete(Object result) implements Effect {}

    record Fail(String reason) implements Effect {}

    /**
     * Completes this generation of the instance and starts a fresh one with the same id and the given input.
     * The signals {@link WorkflowDefinition#unconsumedSignals} returns are delivered to the fresh one after its start;
     * open steps and pending timers are abandoned.
     */
    record ContinueAsNew(Object input) implements Effect {}
}
