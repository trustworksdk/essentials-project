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

package dk.trustworks.essentials.components.workflows.upgrade;

import dk.trustworks.essentials.components.workflows.StepId;
import dk.trustworks.essentials.components.workflows.TimerId;

import java.util.*;

/**
 * How step ids of an older version map onto a newer one. Ids not listed keep their name.
 * <p>
 * The map names steps and timers alike: a {@link TimerId} with the same name as a renamed or dropped step id is renamed
 * or dropped with it (decision G71), so one map moves a step and the timer that belongs to it.
 * <p>
 * A step cannot be both renamed and dropped, and two steps cannot be renamed to the same id; either is refused with an
 * {@link IllegalArgumentException}. A rename onto the id of a step that keeps its name would merge two steps of a
 * history; the upgrade refuses that against the instance's history, since only the history knows which steps exist.
 * <p>
 * Persisted inside {@code WorkflowUpgraded} (stable name {@code wf.WorkflowUpgraded}); the entries are kept sorted so
 * the stored JSON does not depend on the order of the builder calls.
 */
public record StepIdMap(Map<StepId, StepId> renamed, Set<StepId> dropped) {
    public StepIdMap {
        renamed = Collections.unmodifiableMap(new TreeMap<>(renamed == null ? Map.of() : renamed));
        dropped = Collections.unmodifiableSet(new TreeSet<>(dropped == null ? Set.of() : dropped));
        for (var step : dropped) {
            if (renamed.containsKey(step)) {
                throw new IllegalArgumentException("Step '" + step + "' is both renamed (to '" + renamed.get(step) + "') and dropped");
            }
        }
        var targets = new HashSet<StepId>();
        for (var entry : renamed.entrySet()) {
            if (!targets.add(entry.getValue())) {
                throw new IllegalArgumentException("Two steps are renamed to '" + entry.getValue() + "'");
            }
        }
    }

    /** A map that renames and drops nothing */
    public static StepIdMap identity() {
        return new StepIdMap(Map.of(), Set.of());
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * @return the step's id in the newer version; empty when the step is dropped
     */
    public Optional<StepId> map(StepId step) {
        if (step == null) {
            return Optional.empty();
        }
        if (dropped.contains(step)) {
            return Optional.empty();
        }
        return Optional.of(renamed.getOrDefault(step, step));
    }

    /**
     * @return the timer's id in the newer version, by the same names as the steps; empty when it is dropped
     */
    public Optional<TimerId> map(TimerId timer) {
        if (timer == null) {
            return Optional.empty();
        }
        return map(StepId.of(timer.toString())).map(step -> TimerId.of(step.toString()));
    }

    /** @return true when the map renames and drops nothing */
    public boolean isIdentity() {
        return renamed.isEmpty() && dropped.isEmpty();
    }

    public static final class Builder {
        private final Map<StepId, StepId> renamed = new LinkedHashMap<>();
        private final Set<StepId>         dropped = new LinkedHashSet<>();

        public Builder rename(String from, String to) {
            renamed.put(StepId.of(from), StepId.of(to));
            return this;
        }

        public Builder drop(String step) {
            dropped.add(StepId.of(step));
            return this;
        }

        public StepIdMap build() {
            return new StepIdMap(renamed, dropped);
        }
    }
}
