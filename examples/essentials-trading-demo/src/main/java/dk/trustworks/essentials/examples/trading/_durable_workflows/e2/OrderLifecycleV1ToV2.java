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

package dk.trustworks.essentials.examples.trading._durable_workflows.e2;

import dk.trustworks.essentials.components.workflows.WorkflowType;
import dk.trustworks.essentials.components.workflows.upgrade.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.WorkflowGate;
import org.springframework.stereotype.Component;

/**
 * Moves a running {@link OrderLifecycle} version 1 instance onto {@link OrderLifecycleV2}: renames step {@code submit}
 * to {@code submit-to-exchange} and timer {@code day-close} to {@code business-day-close}. The state and every payload
 * are unchanged, so no payload conversion is needed.
 * <p>
 * A copy of the durable-workflows module's E2 specification (its test sources, package
 * {@code dk.trustworks.essentials.components.workflows.examples.trading}), run here so the demo can show an upgrade. The
 * module must not depend on the demo, so the two are kept in step by hand: change the specification first.
 * <p>
 * In the demo a Spring bean, which the durable-workflows starter registers with the engine.
 */
@WorkflowGate
@Component
public final class OrderLifecycleV1ToV2 implements WorkflowUpgrade {
    public static final StepIdMap STEP_IDS = StepIdMap.builder()
                                                      .rename("submit", OrderLifecycleV2.SUBMIT_STEP)
                                                      .rename("day-close", OrderLifecycleV2.DAY_CLOSE_TIMER)
                                                      .build();

    @Override
    public WorkflowType from() {
        return WorkflowType.of("OrderLifecycle", 1);
    }

    @Override
    public WorkflowType to() {
        return WorkflowType.of("OrderLifecycle", 2);
    }

    @Override
    public StepIdMap stepIds() {
        return STEP_IDS;
    }
}
