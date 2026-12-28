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
 * The outcome of upgrading every instance of a version that has not stopped: the ids upgraded, the ids refused with
 * why, and the ids to try again later: an attempt was running, or the upgrade failed for a reason that may pass (a lost
 * race with other appends, the database), which the engine logs
 */
public record ApiUpgradeAllResult(String type, int fromVersion, int toVersion, List<String> upgraded, Map<String, String> refused, List<String> retryLater) {
}
