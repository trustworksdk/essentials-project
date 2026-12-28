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
 * The outcome of upgrading a range of a version's instances that have not stopped. The counts cover every instance the
 * request examined; each outcome lists at most {@code UpgradeSummary.MAX_LISTED_IDS} ids, the first in id order.
 *
 * @param upgradedCount   the number of instances upgraded
 * @param refusedCount    the number of instances refused
 * @param retryLaterCount the number of instances to try again later
 * @param upgraded        the first ids upgraded
 * @param refused         the first ids refused, with why
 * @param retryLater      the first ids to try again later: an attempt was running, or the upgrade failed for a reason that
 *                        may pass (a lost race with other appends, the database), which the engine logs
 * @param continueAfter   the {@code startAfter} of the next request; {@code null} when no instance was left to examine
 */
public record ApiUpgradeAllResult(String type, int fromVersion, int toVersion, int upgradedCount, int refusedCount, int retryLaterCount,
                                  List<String> upgraded, Map<String, String> refused, List<String> retryLater, String continueAfter) {
    public ApiUpgradeAllResult {
        upgraded = List.copyOf(upgraded);
        refused = Collections.unmodifiableMap(new LinkedHashMap<>(refused)); // keeps the id order, which Map.copyOf loses
        retryLater = List.copyOf(retryLater);
    }
}
