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

/**
 * The dead-lettered queue messages of one instance's current generation ({@link DurableWorkflows#deadLetters}). A
 * dead-lettered transition rolled back and recorded nothing, so the instance's status does not show it (decision G155).
 *
 * @param count     how many of the examined dead letters address the instance's current generation. A dead letter counts
 *                  until it is resurrected or deleted, also when its work has been done since through a {@code Resume}
 * @param lastError the error stored with the counted dead letter that was queued at the latest position in the
 *                  history (of several at that position, the one added last), as the queue stored it (it may hold payload
 *                  values); {@code null} when none is counted or that one has no stored error
 * @param truncated true when the workflow type's queue holds more dead letters than one read examines, so {@code count}
 *                  may be too low, 0 included
 */
public record WorkflowDeadLetters(int count, String lastError, boolean truncated) {
}
