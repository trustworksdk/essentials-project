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

package dk.trustworks.essentials.examples.workflows.reconciliation.web;

import dk.trustworks.essentials.components.workflows.api.DurableWorkflowsRoles;
import dk.trustworks.essentials.shared.security.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DemoAdminSecurity} defines its beans only with {@value DemoAdminSecurity#ENABLED_PROPERTY}{@code =true}, and
 * then grants the demo user every role, and no other principal anything.
 */
class DemoAdminSecurityTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(DemoAdminSecurity.class);

    @Test
    void absent_by_default_and_when_false() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(EssentialsAuthenticatedUser.class).doesNotHaveBean(EssentialsSecurityProvider.class));
        runner.withPropertyValues(DemoAdminSecurity.ENABLED_PROPERTY + "=false")
              .run(ctx -> assertThat(ctx).doesNotHaveBean(EssentialsAuthenticatedUser.class).doesNotHaveBean(EssentialsSecurityProvider.class));
    }

    @Test
    void with_the_property_every_request_is_the_demo_user_holding_every_role() {
        runner.withPropertyValues(DemoAdminSecurity.ENABLED_PROPERTY + "=true").run(ctx -> {
            var user     = ctx.getBean(EssentialsAuthenticatedUser.class);
            var provider = ctx.getBean(EssentialsSecurityProvider.class);
            assertThat(user.isAuthenticated()).isTrue();
            assertThat(user.hasAdminRole()).isTrue();
            assertThat(user.getPrincipalName()).contains(DemoAdminSecurity.DEMO_PRINCIPAL);
            for (var role : new String[]{"essentials_admin", DurableWorkflowsRoles.WORKFLOW_READER, DurableWorkflowsRoles.WORKFLOW_WRITER,
                                         DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER}) {
                assertThat(user.hasRole(role)).as(role).isTrue();
                assertThat(provider.isAllowed(user.getPrincipal(), role)).as(role).isTrue();
                assertThat(provider.isAllowed("someone-else", role)).as(role).isFalse();
            }
        });
    }
}
