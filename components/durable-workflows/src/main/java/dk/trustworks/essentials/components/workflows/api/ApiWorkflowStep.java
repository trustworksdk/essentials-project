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

import java.time.Instant;
import java.util.List;

/**
 * A step the instance scheduled, its state and its attempts.
 *
 * @param step        the step's id as the instance's current version names it
 * @param state       {@code OPEN}, {@code COMPLETED}, {@code FAILED}, or {@code DROPPED} for a step an upgrade's step id
 *                    map dropped before it finished
 * @param scheduledAs the id the step was scheduled under, when an upgrade has since renamed it; null otherwise. The
 *                    timeline keeps the records as stored, so its scheduling entry carries this id
 */
public record ApiWorkflowStep(String step, String activityType, String requestType, String state, Instant scheduledAt, List<ApiStepAttempt> attempts,
                              String scheduledAs) {
}
