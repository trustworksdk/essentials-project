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
 * The outcome of one call of {@code DurableWorkflows.checkUpgradeAll}, the read-only dry run of {@code upgradeAll}: what
 * {@link UpgradeSummary} would report if the upgrade ran now for the same instances, except a broken engine limit or a
 * failure of the upgrade itself, which the dry run does not see. As there, the counts cover every instance the call
 * examined and each outcome lists its first {@value UpgradeSummary#MAX_LISTED_IDS} ids, in id order
 *
 * @param from              the version checked
 * @param to                the version the upgrade leads to
 * @param wouldUpgradeCount the number of instances whose upgrade would succeed
 * @param wouldRefuseCount  the number of instances whose upgrade would be refused
 * @param retryLaterCount   the number of instances whose upgrade would be refused only because an activity attempt is running
 * @param wouldUpgrade      the first instances whose upgrade would succeed
 * @param wouldRefuse       the first instances whose upgrade would be refused, with the refusal's reason
 * @param retryLater        the first instances whose upgrade would be refused only because an activity attempt is running
 * @param continueAfter     the last instance examined when the instances view listed more after it: pass it as
 *                          {@code startAfter} to go on. {@code null} when none was left
 */
public record UpgradeCheck(WorkflowType from, WorkflowType to, int wouldUpgradeCount, int wouldRefuseCount, int retryLaterCount,
                           List<WorkflowId> wouldUpgrade, Map<WorkflowId, String> wouldRefuse, Set<WorkflowId> retryLater, WorkflowId continueAfter) {
    public UpgradeCheck {
        wouldUpgrade = List.copyOf(wouldUpgrade);
        wouldRefuse = Collections.unmodifiableMap(new LinkedHashMap<>(wouldRefuse));
        retryLater = Set.copyOf(retryLater);
    }
}
