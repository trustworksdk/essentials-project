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

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * A {@link HistoryStore} in memory, for tests and shadow runs. Thread-safe; appends are checked against the expected
 * size like the event log's optimistic append.
 */
public final class InMemoryHistoryStore implements HistoryStore {
    private record Key(WorkflowName type, WorkflowId id, int generation) {
    }

    private final ConcurrentHashMap<Key, List<HistoryEvent>> histories;
    private final int                                         generation;

    public InMemoryHistoryStore() {
        this(new ConcurrentHashMap<>(), 0);
    }

    private InMemoryHistoryStore(ConcurrentHashMap<Key, List<HistoryEvent>> histories, int generation) {
        this.histories = histories;
        this.generation = generation;
    }

    /**
     * @return a store over the same histories that reads and writes generation {@code generation} (phase 8)
     */
    @Override
    public InMemoryHistoryStore generation(int generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("Generation " + generation + " is negative");
        }
        return generation == this.generation ? this : new InMemoryHistoryStore(histories, generation);
    }

    @Override
    public List<HistoryEvent> load(WorkflowName type, WorkflowId id) {
        var history = histories.get(new Key(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided"), generation));
        if (history == null) {
            return List.of();
        }
        synchronized (history) {
            return List.copyOf(history);
        }
    }

    @Override
    public void append(WorkflowName type, WorkflowId id, int expectedSize, List<HistoryEvent> events) {
        requireNonNull(events, "No events provided");
        var history = histories.computeIfAbsent(new Key(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided"), generation),
                                                key -> new ArrayList<>());
        synchronized (history) {
            if (history.size() != expectedSize) {
                throw new ConcurrentHistoryAppendException("History of " + type + "/" + id + " has " + history.size() +
                                                           " entries, the transition expected " + expectedSize);
            }
            history.addAll(events);
        }
    }
}
