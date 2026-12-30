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
 * One workflow instance as {@code status(...)} and the instances view ({@code wf_instances}) report it. Both derive it
 * from the instance's history the same way ({@code HistoryView#toStatus}); {@code status(...)} reads the history itself,
 * so it includes the caller's own writes, while the view follows the history asynchronously.
 *
 * @param type        the type and the version the instance runs
 * @param id          the instance's id
 * @param generation  0, or the number of times it continued as new
 * @param status      the status
 * @param currentStep the first open step in scheduling order, or {@code null}
 * @param attempt     the attempt of {@code currentStep} that runs next or runs now; 0 without a current step
 * @param lastError   the newest recorded error (a failed attempt or step, a {@code Fail} or divergence reason), or
 *                    {@code null}
 * @param nextTimer   the earliest due instant of the pending timers, or {@code null}
 * @param startedAt   when the instance was started
 * @param updatedAt   when the instance's last transition committed
 * @param businessKey the optional business key given to {@code start} ({@link StartOptions}), or {@code null}
 */
public record WorkflowStatus(WorkflowType type,
                             WorkflowId id,
                             int generation,
                             WorkflowInstanceStatus status,
                             StepId currentStep,
                             int attempt,
                             String lastError,
                             Instant nextTimer,
                             Instant startedAt,
                             Instant updatedAt,
                             String businessKey) {
}
