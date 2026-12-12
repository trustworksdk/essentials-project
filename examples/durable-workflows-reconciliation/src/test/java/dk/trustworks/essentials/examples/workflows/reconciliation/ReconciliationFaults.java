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

package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import dk.trustworks.essentials.components.workflows.WorkflowId;

/**
 * A test seam, package-private on purpose: where the fault gate (test sources) places a crash inside a step. The
 * test subclasses in {@link FaultyActivities} call these points after the real activity has run; {@link #NONE}, what the application uses, does nothing. A fault test passes
 * its own implementation through {@link ReconciliationApp.Builder#faults(ReconciliationFaults)} and blocks the calling
 * thread at the point it wants a node to die at. An application has no use for it.
 */
interface ReconciliationFaults {
    ReconciliationFaults NONE = new ReconciliationFaults() {
    };

    /**
     * Step 2: an attempt starts parsing at {@code fromLine} (0 for a first attempt, the last checkpoint for a resumed one)
     */
    default void parseStarted(WorkflowId workflowId, long fromLine) {
    }

    /**
     * Step 2: a batch of lines was committed and checkpointed with a heartbeat; the next attempt resumes at {@code nextLine}
     */
    default void parseCheckpointed(WorkflowId workflowId, long nextLine) {
    }

    /**
     * Step 4: a chunk's dry run has adjusted its accounts, inside the rollback-only unit of work, before it is rolled back
     */
    default void previewed(WorkflowId workflowId, long chunk) {
    }

    /**
     * Step 7: a chunk's commands are applied and marked inside the transactional unit of work, before it commits. The
     * unit of work is passed so a fault test can follow it to its commit or rollback: the appends (and their
     * {@code global_order}) happen at commit, so a crash must not land while one is under way
     */
    default void applied(WorkflowId workflowId, long chunk, UnitOfWork unitOfWork) {
    }
}
