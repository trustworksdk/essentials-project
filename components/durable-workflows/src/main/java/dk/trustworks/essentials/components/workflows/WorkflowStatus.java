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

import java.time.Instant;

/**
 * One workflow instance as the instances view reports it.
 *
 * @param type        the type and the version the instance runs
 * @param id          the instance's id
 * @param generation  0, or the number of times it continued as new
 * @param status      the status
 * @param currentStep the step it waits for, or {@code null}
 * @param startedAt   when the instance was started
 * @param updatedAt   when the instance's last transition committed
 */
public record WorkflowStatus(WorkflowType type,
                             WorkflowId id,
                             int generation,
                             WorkflowInstanceStatus status,
                             StepId currentStep,
                             Instant startedAt,
                             Instant updatedAt) {
}
