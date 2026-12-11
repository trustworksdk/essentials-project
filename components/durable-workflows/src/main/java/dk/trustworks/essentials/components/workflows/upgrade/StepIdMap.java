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

import java.util.*;

/**
 * How step ids of an older version map onto a newer one. Ids not listed keep their name.
 */
public record StepIdMap(Map<StepId, StepId> renamed, Set<StepId> dropped) {
    public StepIdMap {
        renamed = Map.copyOf(renamed);
        dropped = Set.copyOf(dropped);
    }

    public static Builder builder() {
        return new Builder();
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
