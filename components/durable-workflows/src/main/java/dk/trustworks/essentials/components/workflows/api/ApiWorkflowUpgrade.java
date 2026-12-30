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

import java.util.*;

/**
 * A registered {@code WorkflowUpgrade}, read-only: what {@link DurableWorkflowsApi#checkUpgradeAll} and
 * {@link DurableWorkflowsApi#upgradeAll} apply to an instance of {@code type} version {@code fromVersion}.
 *
 * @param type               the workflow type
 * @param fromVersion        the version the upgrade starts from
 * @param toVersion          the version it moves an instance to
 * @param upgradeClass       the fully qualified class name of the upgrade in the application
 * @param renamed            the step ids renamed, older id to newer id, ordered by the older id; a timer with the same name
 *                           is renamed with its step
 * @param dropped            the step ids dropped, sorted; a timer with the same name is dropped with its step
 * @param payloadConversions one human-readable line per payload conversion rule, in registration order; empty when the
 *                           upgrade converts no payload
 */
public record ApiWorkflowUpgrade(String type, int fromVersion, int toVersion, String upgradeClass, Map<String, String> renamed, List<String> dropped,
                                 List<String> payloadConversions) {
    public ApiWorkflowUpgrade {
        renamed = Collections.unmodifiableMap(new LinkedHashMap<>(renamed == null ? Map.of() : renamed));
        dropped = dropped == null ? List.of() : List.copyOf(dropped);
        payloadConversions = payloadConversions == null ? List.of() : List.copyOf(payloadConversions);
    }
}
