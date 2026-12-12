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
package dk.trustworks.essentials.components.boot.autoconfigure.workflows;

import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;

/**
 * Hands the engine builder its meters; declared only when Micrometer is on the class path, so the auto-configuration
 * never loads a Micrometer class without it.
 */
@FunctionalInterface
interface DurableWorkflowsMeters {
    void apply(EventLogDurableWorkflows.Builder builder);
}
