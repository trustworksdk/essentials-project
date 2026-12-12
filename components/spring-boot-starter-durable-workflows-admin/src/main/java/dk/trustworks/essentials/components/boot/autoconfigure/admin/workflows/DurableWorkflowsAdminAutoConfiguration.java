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
package dk.trustworks.essentials.components.boot.autoconfigure.admin.workflows;

import dk.trustworks.essentials.components.adminapi.rest.AdminApiPrincipalResolver;
import dk.trustworks.essentials.components.adminapi.rest.workflows.*;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.api.EssentialsAdminApiAutoConfiguration;
import dk.trustworks.essentials.components.workflows.WorkflowRegistry;
import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import dk.trustworks.essentials.shared.security.EssentialsSecurityProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the durable workflows admin endpoints ({@link DurableWorkflowsController}) under the Essentials admin API base
 * path, on the same switch ({@code essentials.admin-api.enabled}) as the rest of the admin API.
 * <p>
 * Ordered after {@link EssentialsAdminApiAutoConfiguration}, which defines the {@link AdminApiPrincipalResolver} the
 * controller needs and the shared exception handler. {@code @ConditionalOnBean} sees only beans registered so far, so
 * without that ordering the controller could be skipped silently and its endpoints would answer 404.
 * <p>
 * The {@link DurableWorkflowsApi} comes from the application, or is built here from an {@link EventLogDurableWorkflows}
 * engine, a {@link WorkflowRegistry} and the {@link EssentialsSecurityProvider} when all three are beans. The bean
 * methods are declared in dependency order: a condition on a bean defined in this class only sees it when its method
 * comes first.
 */
@AutoConfiguration(after = EssentialsAdminApiAutoConfiguration.class,
                   // The engine and registry beans of spring-boot-starter-durable-workflows, when it is present
                   afterName = "dk.trustworks.essentials.components.boot.autoconfigure.workflows.DurableWorkflowsAutoConfiguration")
@ConditionalOnClass(RestController.class)
@ConditionalOnWebApplication
@ConditionalOnProperty(prefix = "essentials.admin-api", name = "enabled", matchIfMissing = true)
public class DurableWorkflowsAdminAutoConfiguration {

    @Bean
    @ConditionalOnBean({EventLogDurableWorkflows.class, WorkflowRegistry.class, EssentialsSecurityProvider.class})
    @ConditionalOnMissingBean
    public DurableWorkflowsApi essentialsDurableWorkflowsApi(EssentialsSecurityProvider securityProvider,
                                                             EventLogDurableWorkflows engine,
                                                             WorkflowRegistry registry) {
        return new DefaultDurableWorkflowsApi(securityProvider, engine, engine.queries(), registry);
    }

    @Bean
    @ConditionalOnBean({DurableWorkflowsApi.class, AdminApiPrincipalResolver.class})
    @ConditionalOnMissingBean
    public DurableWorkflowsController essentialsDurableWorkflowsController(DurableWorkflowsApi durableWorkflowsApi,
                                                                          AdminApiPrincipalResolver principalResolver) {
        return new DurableWorkflowsController(durableWorkflowsApi, principalResolver);
    }

    @Bean
    @ConditionalOnBean(DurableWorkflowsController.class)
    @ConditionalOnMissingBean
    public DurableWorkflowsExceptionHandler essentialsDurableWorkflowsExceptionHandler() {
        return new DurableWorkflowsExceptionHandler();
    }
}
