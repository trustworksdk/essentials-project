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

package dk.trustworks.essentials.components.workflows.engine;

import dk.trustworks.essentials.components.workflows.*;

import java.util.List;

/**
 * Where the transition loop keeps an instance's history. A workflow id is unique within its workflow type only
 * (decision G7), so every call names both.
 * <p>
 * Phase 1 has {@link InMemoryHistoryStore}, used by tests and shadow runs. Phase 3 adds the implementation over the
 * event log, where {@link #append} is the optimistic append with the expected event order.
 */
public interface HistoryStore {
    /**
     * @return the instance's history in append order; empty when the instance does not exist
     */
    List<HistoryEvent> load(WorkflowName type, WorkflowId id);

    /**
     * Appends one transition's entries, all or none.
     *
     * @param expectedSize the history size the transition was computed from
     * @throws ConcurrentHistoryAppendException when the history has grown since it was loaded
     */
    void append(WorkflowName type, WorkflowId id, int expectedSize, List<HistoryEvent> events);

    /**
     * The store of one stream generation (phase 8, decision G3): its {@code load} and {@code append} address
     * generation {@code generation} of the instance ({@code <workflowId>~<n>} in the event log). Generation 0 is this
     * store itself.
     *
     * @throws UnsupportedOperationException for {@code generation > 0} when the store has no generations
     * @throws IllegalArgumentException      for a negative generation
     */
    default HistoryStore generation(int generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("Generation " + generation + " is negative");
        }
        if (generation == 0) {
            return this;
        }
        throw new UnsupportedOperationException(getClass().getName() + " has no stream generations");
    }
}
