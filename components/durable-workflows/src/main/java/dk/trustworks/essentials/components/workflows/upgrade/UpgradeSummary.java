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
 * What one call of {@code DurableWorkflows.upgradeAll} did to the running instances of a version it examined: how many it
 * upgraded, and for the ones it could not upgrade, why. The counts cover every instance the call examined; the ids of
 * each outcome are its first {@value #MAX_LISTED_IDS}, in id order, so a call with a limit of at most that many lists them
 * all. Each instance is upgraded in its own transaction, so one that is refused or fails does not undo the others. In a
 * caller's unit of work all instances share the caller's transaction instead, and a failure other than a refusal, a
 * running attempt or a lost race is thrown to the caller rather than reported here.
 *
 * @param from            the version the instances ran
 * @param to              the version they were upgraded to
 * @param upgradedCount   the number of instances upgraded
 * @param refusedCount    the number of instances refused
 * @param retryLaterCount the number of instances to upgrade again later
 * @param upgraded        the first upgraded instances
 * @param refused         per instance refused for good (until something changes: a missing upgrade, a diverged history, a
 *                        broken limit such as {@code maxHistoryEvents}, a history that cannot be read), the reason; the
 *                        first ones
 * @param retryLater      the first instances to upgrade again later: an activity attempt was running, the upgrade lost its
 *                        race with other appends, or it failed for another reason (the database, the commit). The last two
 *                        are logged as a WARN. They are not also counted or listed as refused
 * @param continueAfter   the last instance examined when the instances view listed more after it: pass it as
 *                        {@code startAfter} to go on. {@code null} when none was left
 */
public record UpgradeSummary(WorkflowType from, WorkflowType to, int upgradedCount, int refusedCount, int retryLaterCount,
                             List<WorkflowId> upgraded, Map<WorkflowId, String> refused, Set<WorkflowId> retryLater, WorkflowId continueAfter) {
    /** The most ids listed per outcome, here and in {@link UpgradeCheck}; the counts are never cut */
    public static final int MAX_LISTED_IDS = 100;

    public UpgradeSummary {
        upgraded = List.copyOf(upgraded);
        refused = Collections.unmodifiableMap(new LinkedHashMap<>(refused));
        retryLater = Set.copyOf(retryLater);
    }
}
