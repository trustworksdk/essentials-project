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

import dk.trustworks.essentials.components.workflows.*;

import java.util.*;

/**
 * What an upgrade of every running instance of a version did: the instances it upgraded, and for each one it could not
 * upgrade, why. Each instance is upgraded in its own transaction, so one refusal does not undo the others.
 *
 * @param from      the version the instances ran
 * @param to        the version they were upgraded to
 * @param upgraded  the upgraded instances
 * @param refused   per instance refused for good (until something changes: a missing upgrade, a diverged history), the
 *                  reason ({@link WorkflowUpgradeRefusedException#getMessage()})
 * @param retryLater the instances refused only because an activity attempt was running: upgrade them again later. They
 *                  are not also listed in {@code refused}
 */
public record UpgradeSummary(WorkflowType from, WorkflowType to, List<WorkflowId> upgraded, Map<WorkflowId, String> refused, Set<WorkflowId> retryLater) {
    public UpgradeSummary {
        upgraded = List.copyOf(upgraded);
        refused = Collections.unmodifiableMap(new LinkedHashMap<>(refused));
        retryLater = Set.copyOf(retryLater);
    }
}
