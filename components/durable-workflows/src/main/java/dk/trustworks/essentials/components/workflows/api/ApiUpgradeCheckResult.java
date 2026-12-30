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
 * The read-only dry run of an upgrade of a range of a version's running instances ({@code DurableWorkflows.checkUpgradeAll}):
 * what {@link ApiUpgradeAllResult} would report if the upgrade ran now for the same instances, except a broken engine
 * limit or a failure of the upgrade itself, which the dry run does not see. Nothing is written. The counts cover every
 * instance the request examined; each outcome lists at most {@code UpgradeSummary.MAX_LISTED_IDS} ids, the first in id order.
 *
 * @param wouldUpgradeCount the number of instances whose upgrade would succeed
 * @param wouldRefuseCount  the number of instances whose upgrade would be refused
 * @param retryLaterCount   the number of instances refused only because an activity attempt is running
 * @param wouldUpgrade      the first instances whose upgrade would succeed
 * @param wouldRefuse       by workflow id, the reason the upgrade would be refused; the first instances
 * @param retryLater        the first instances refused only because an activity attempt is running
 * @param continueAfter     the {@code startAfter} of the next request; {@code null} when no instance was left to examine
 */
public record ApiUpgradeCheckResult(String type, int fromVersion, int toVersion, int wouldUpgradeCount, int wouldRefuseCount, int retryLaterCount,
                                    List<String> wouldUpgrade, Map<String, String> wouldRefuse, List<String> retryLater, String continueAfter) {
    public ApiUpgradeCheckResult {
        wouldUpgrade = List.copyOf(wouldUpgrade);
        wouldRefuse = Collections.unmodifiableMap(new LinkedHashMap<>(wouldRefuse)); // keeps the id order, which Map.copyOf loses
        retryLater = List.copyOf(retryLater);
    }
}
