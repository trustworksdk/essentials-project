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

package dk.trustworks.essentials.components.workflows.architecture.bad;

import dk.trustworks.essentials.components.workflows.WorkflowType;
import dk.trustworks.essentials.components.workflows.dsl.*;

import java.time.*;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Deliberately bad: reads the clock and makes a random UUID in run, and a clock call hides in a lambda. Only for
 * DurableWorkflowRulesTest; never registered or run.
 */
public final class ClockReadingWorkflow extends StepWorkflow<String, String> {
    record Stamp(Instant at, String id) {}

    @Override
    public WorkflowType type() {
        return WorkflowType.of("ClockReading", 1);
    }

    @Override
    protected String run(String input, StepContext ctx) {
        Supplier<LocalDate> today = () -> LocalDate.now(Clock.systemUTC());
        ctx.step("stamp", new Stamp(Instant.now(), UUID.randomUUID().toString()), String.class);
        return today.get().toString();
    }
}
