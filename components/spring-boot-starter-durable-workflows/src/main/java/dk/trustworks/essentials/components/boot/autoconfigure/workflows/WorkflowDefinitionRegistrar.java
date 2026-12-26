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

import dk.trustworks.essentials.components.workflows.WorkflowDefinition;

/**
 * Registers workflow definitions with the durable workflows starter, as a {@code @Bean} callback (registration layer
 * 1). Definitions are not Spring beans: a definition decides from its history alone, so it must not hold injected
 * services. Use the {@code essentials.workflows.definitions} property for definitions with a no-argument constructor,
 * and a registrar for the rest, e.g. one built from configuration values:
 * <pre>{@code
 * @Bean
 * WorkflowDefinitionRegistrar orderWorkflows() {
 *     return definitions -> definitions.register(OrderFlowV1.class)
 *                                      .register(new OrderFlowV2(Duration.ofDays(2)));
 * }
 * }</pre>
 * The registry still checks every definition (its fields, its type and version); a definition holding a service
 * fails there.
 */
@FunctionalInterface
public interface WorkflowDefinitionRegistrar {
    void registerDefinitions(Definitions definitions);

    /**
     * The definitions being registered
     */
    interface Definitions {
        /**
         * Instantiates the class through its no-argument constructor and registers it
         */
        Definitions register(Class<? extends WorkflowDefinition<?, ?>> definitionClass);

        /**
         * Registers an instance the registrar built itself
         */
        Definitions register(WorkflowDefinition<?, ?> definition);
    }
}
