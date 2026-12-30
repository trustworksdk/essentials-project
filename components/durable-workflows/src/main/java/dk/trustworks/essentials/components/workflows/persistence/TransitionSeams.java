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

/**
 * Test seam: called between the statements of a transition, so a test can kill the transition at every point by
 * throwing. Package-private; production uses {@link #NONE}.
 */
@FunctionalInterface
interface TransitionSeams {
    TransitionSeams NONE = point -> {
    };

    enum Point {
        /** The instance's {@code wf_instance_heads} row is locked (or inserted, by a start) */
        HEAD_LOCKED,
        /** The history is loaded */
        HISTORY_LOADED,
        /** A transactional activity has run and its writes are in the transaction */
        ACTIVITY_EXECUTED,
        /** The transition's history entries are appended */
        HISTORY_APPENDED,
        /** The claim of an external or asynchronous attempt has written its {@code wf_activity_leases} row */
        LEASE_WRITTEN,
        /** The transition's queue messages are enqueued; next comes the queue acknowledgement and the commit */
        MESSAGES_ENQUEUED,
        /**
         * After the claim of an external or asynchronous attempt has committed, before the attempt is handed to the
         * executor. Throwing here is a worker that dies after its claim: the attempt never runs and times out.
         */
        CLAIM_COMMITTED
    }

    void reached(Point point);
}
