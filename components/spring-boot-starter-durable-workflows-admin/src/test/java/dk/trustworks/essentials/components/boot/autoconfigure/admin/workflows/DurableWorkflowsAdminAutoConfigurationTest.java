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

import dk.trustworks.essentials.components.adminapi.rest.workflows.*;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.api.EssentialsAdminApiAutoConfiguration;
import dk.trustworks.essentials.components.workflows.api.DurableWorkflowsApi;
import dk.trustworks.essentials.shared.security.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class DurableWorkflowsAdminAutoConfigurationTest {
    private final WebApplicationContextRunner contextRunner =
            new WebApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(EssentialsAdminApiAutoConfiguration.class, DurableWorkflowsAdminAutoConfiguration.class))
                    .withBean(EssentialsAuthenticatedUser.class, EssentialsAuthenticatedUser.NoAccessAuthenticatedUser::new)
                    .withBean(EssentialsSecurityProvider.class, EssentialsSecurityProvider.NoAccessSecurityProvider::new);

    @Test
    void registers_the_controller_and_its_advice_when_the_spi_is_a_bean() {
        contextRunner.withBean(DurableWorkflowsApi.class, () -> mock(DurableWorkflowsApi.class))
                     .run(context -> assertThat(context).hasSingleBean(DurableWorkflowsController.class)
                                                        .hasSingleBean(DurableWorkflowsExceptionHandler.class));
    }

    @Test
    void registers_nothing_without_the_spi_or_an_engine() {
        contextRunner.run(context -> assertThat(context).doesNotHaveBean(DurableWorkflowsApi.class)
                                                        .doesNotHaveBean(DurableWorkflowsController.class)
                                                        .doesNotHaveBean(DurableWorkflowsExceptionHandler.class));
    }

    @Test
    void is_switched_off_with_the_admin_api() {
        contextRunner.withBean(DurableWorkflowsApi.class, () -> mock(DurableWorkflowsApi.class))
                     .withPropertyValues("essentials.admin-api.enabled=false")
                     .run(context -> assertThat(context).doesNotHaveBean(DurableWorkflowsController.class));
    }

    @Test
    void is_registered_as_an_auto_configuration() throws Exception {
        var imports = new StringBuilder();
        var resources = getClass().getClassLoader().getResources("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        while (resources.hasMoreElements()) {
            try (var in = resources.nextElement().openStream()) {
                imports.append(new String(in.readAllBytes(), StandardCharsets.UTF_8)).append('\n');
            }
        }
        assertThat(imports.toString()).contains(DurableWorkflowsAdminAutoConfiguration.class.getName());
    }
}
