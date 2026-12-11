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
package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.WorkflowName;

/**
 * The engine's meters, behind an interface so the engine never loads a Micrometer class when no {@code MeterRegistry}
 * is given ({@code micrometer-core} is {@code provided}). {@link #NONE} records nothing; {@link MicrometerWorkflowMeters}
 * is the Micrometer implementation. An implementation never throws: a meter failure must not fail a transition.
 */
interface WorkflowMetrics {
    WorkflowMetrics NONE = new WorkflowMetrics() {
    };

    /** One committed or failed transition, {@code outcome} one of the {@code TRANSITION_*} outcomes */
    default void transition(WorkflowName type, String outcome) {
    }

    /** One recorded activity attempt, {@code outcome} one of the {@code ATTEMPT_*} outcomes */
    default void activityAttempt(WorkflowName type, String activityType, String outcome) {
    }

    /** A transition that lost its optimistic append and runs again */
    default void transitionRetry(WorkflowName type) {
    }

    /** Starts what runs in the background, such as the instances gauge's refresh */
    /** A transition found a snapshot row; {@code used}: false when it could not be used and the full history was folded */
    default void snapshotLoaded(WorkflowName type, boolean used) {
    }

    /** A transition wrote a snapshot */
    default void snapshotWritten(WorkflowName type) {
    }

    default void start() {
    }

    default void stop() {
    }
}
