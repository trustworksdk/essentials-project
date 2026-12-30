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
 * A bean of this type adjusts the engine's builder for what {@code essentials.workflows.*} does not cover, such as the
 * queue's {@code RedeliveryPolicy}. Every such bean is applied, in {@code @Order}, after the properties and the meters
 * and just before the engine is built, so a customizer wins over a property.
 */
@FunctionalInterface
public interface DurableWorkflowsCustomizer {
    void customize(EventLogDurableWorkflows.Builder builder);
}
