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

import dk.trustworks.essentials.components.boot.autoconfigure.admin.api.EssentialsAdminApiAutoConfiguration;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.ui.*;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.workflows.DurableWorkflowsAdminAutoConfiguration;
import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.shared.security.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Wiring: the Workflows view is a {@link ContributedAdminView} bean only when both the durable workflows endpoints and
 * the console exist, and the console's {@link ContributedAdminViews} accepts it. The console's own controller is never
 * replaced. The auto-configurations are listed in an order the ordering annotations must fix.
 */
class DurableWorkflowsAdminUiAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner =
            new WebApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(DurableWorkflowsAdminUiAutoConfiguration.class,
                                                             EssentialsAdminUiAutoConfiguration.class,
                                                             DurableWorkflowsAdminAutoConfiguration.class,
                                                             EssentialsAdminApiAutoConfiguration.class))
                    .withBean(EssentialsAuthenticatedUser.class, EssentialsAuthenticatedUser.NoAccessAuthenticatedUser::new)
                    .withBean(EssentialsSecurityProvider.class, EssentialsSecurityProvider.NoAccessSecurityProvider::new);

    @Test
    void the_console_gets_the_workflows_view_when_the_workflows_api_is_served() {
        contextRunner.withBean(DurableWorkflowsApi.class, () -> mock(DurableWorkflowsApi.class))
                     .run(context -> {
                         assertThat(context).hasNotFailed()
                                            .hasSingleBean(WorkflowsAdminView.class)
                                            .hasSingleBean(AdminUiController.class);
                         assertThat(context.getBean(AdminUiController.class).getClass()).isEqualTo(AdminUiController.class);
                         assertThat(context.getBean(ContributedAdminViews.class).all())
                                 .as("validated and collected by the console")
                                 .singleElement()
                                 .isInstanceOf(WorkflowsAdminView.class);
                     });
    }

    @Test
    void the_view_is_absent_without_the_workflows_api() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed()
                               .doesNotHaveBean(WorkflowsAdminView.class)
                               .hasSingleBean(AdminUiController.class);
            assertThat(context.getBean(ContributedAdminViews.class).all()).isEmpty();
        });
    }

    @Test
    void the_view_goes_with_the_console_when_the_ui_is_switched_off() {
        contextRunner.withBean(DurableWorkflowsApi.class, () -> mock(DurableWorkflowsApi.class))
                     .withPropertyValues("essentials.admin-ui.enabled=false")
                     .run(context -> assertThat(context).hasNotFailed()
                                                        .doesNotHaveBean(AdminUiController.class)
                                                        .doesNotHaveBean(WorkflowsAdminView.class));
    }

    @Test
    void the_view_goes_with_the_console_when_the_api_is_switched_off() {
        contextRunner.withBean(DurableWorkflowsApi.class, () -> mock(DurableWorkflowsApi.class))
                     .withPropertyValues("essentials.admin-api.enabled=false")
                     .run(context -> assertThat(context).hasNotFailed()
                                                        .doesNotHaveBean(AdminUiController.class)
                                                        .doesNotHaveBean(WorkflowsAdminView.class));
    }

    @Test
    void the_view_is_gated_on_the_workflow_roles() {
        var view = new WorkflowsAdminView();

        assertThat(view.id()).isEqualTo("workflows");
        assertThat(view.requiredRoles()).containsExactly(DurableWorkflowsRoles.WORKFLOW_READER);
        assertThat(view.capabilities()).isEqualTo(Map.of("write", Set.of(DurableWorkflowsRoles.WORKFLOW_WRITER)));
        assertThat(new ContributedAdminViews(List.of(view)).all()).containsExactly(view);
    }

    @Test
    void the_view_s_assets_are_packaged_where_its_urls_point() {
        var view = new WorkflowsAdminView();
        assertThat(view.scriptUrls()).containsExactly("/essentials-admin/contrib/workflows/workflows.js");
        assertThat(view.stylesheetUrls()).containsExactly("/essentials-admin/contrib/workflows/workflows.css");
        for (var url : concat(view.scriptUrls(), view.stylesheetUrls())) {
            assertThat(getClass().getResource("/static" + url)).as("packaged asset for %s", url).isNotNull();
        }
    }

    @Test
    void the_auto_configuration_is_registered() throws Exception {
        var imports   = new StringBuilder();
        var resources = getClass().getClassLoader().getResources("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        while (resources.hasMoreElements()) {
            try (var in = resources.nextElement().openStream()) {
                imports.append(new String(in.readAllBytes(), StandardCharsets.UTF_8)).append('\n');
            }
        }
        assertThat(imports.toString()).contains(DurableWorkflowsAdminUiAutoConfiguration.class.getName());
    }

    private static List<String> concat(List<String> a, List<String> b) {
        var all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }
}
