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
 * The read-only dry run of an upgrade of every running instance of a version ({@code DurableWorkflows.checkUpgradeAll}):
 * what {@link ApiUpgradeAllResult} would report if the upgrade ran now, except a broken engine limit or a failure of the
 * upgrade itself, which the dry run does not see. Nothing is written.
 *
 * @param wouldUpgrade the instances whose upgrade would succeed
 * @param wouldRefuse  by workflow id, the reason the upgrade would be refused
 * @param retryLater   the instances refused only because an activity attempt is running
 */
public record ApiUpgradeCheckResult(String type, int fromVersion, int toVersion, List<String> wouldUpgrade, Map<String, String> wouldRefuse, List<String> retryLater) {
}
