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
package dk.trustworks.essentials.components.boot.autoconfigure.admin.workflows.ui;

import dk.trustworks.essentials.components.adminapi.rest.workflows.DurableWorkflowsController;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.ui.*;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.workflows.DurableWorkflowsAdminAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.context.annotation.Bean;

/**
 * Adds the <em>Workflows</em> view to the Essentials admin console as a {@link ContributedAdminView} bean
 * ({@link WorkflowsAdminView}). The console's {@link ContributedAdminViews} collects and validates it; the console's
 * controller and template stay exactly as published.
 * <p>
 * Ordered after {@link DurableWorkflowsAdminAutoConfiguration} and {@link EssentialsAdminUiAutoConfiguration}, because
 * the view is only offered when both exist: the endpoints it calls ({@link DurableWorkflowsController} is a bean) and
 * the console that shows it ({@link ContributedAdminViews} is a bean, so {@code essentials.admin-ui.enabled} and
 * {@code essentials.admin-api.enabled} apply as they do to the console).
 */
@AutoConfiguration(after = {DurableWorkflowsAdminAutoConfiguration.class, EssentialsAdminUiAutoConfiguration.class})
@ConditionalOnClass({ContributedAdminView.class, DurableWorkflowsController.class})
@ConditionalOnWebApplication
public class DurableWorkflowsAdminUiAutoConfiguration {

    @Bean
    @ConditionalOnBean({DurableWorkflowsController.class, ContributedAdminViews.class})
    @ConditionalOnMissingBean(WorkflowsAdminView.class)
    public WorkflowsAdminView essentialsWorkflowsAdminView() {
        return new WorkflowsAdminView();
    }
}
