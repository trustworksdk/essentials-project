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

import dk.trustworks.essentials.components.boot.autoconfigure.admin.api.EssentialsAdminApiProperties;
import dk.trustworks.essentials.components.boot.autoconfigure.admin.ui.*;
import dk.trustworks.essentials.components.workflows.api.DurableWorkflowsRoles;
import dk.trustworks.essentials.shared.security.EssentialsAuthenticatedUser;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Renders the console's real, unchanged {@code index.html} with {@link WorkflowsAdminView} contributed, and checks
 * what reaches the browser for viewers with and without the workflow roles.
 */
class WorkflowsAdminViewRenderTest {

    private static final String SCRIPT     = "<script src=\"/essentials-admin/contrib/workflows/workflows.js\"></script>";
    private static final String STYLESHEET = "<link rel=\"stylesheet\" href=\"/essentials-admin/contrib/workflows/workflows.css\">";

    record User(Set<String> roles) implements EssentialsAuthenticatedUser {
        @Override
        public Object getPrincipal() {
            return "tester";
        }

        @Override
        public Optional<String> getPrincipalName() {
            return Optional.of("tester");
        }

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public boolean hasRole(String role) {
            return roles.contains(role);
        }

        @Override
        public boolean hasAdminRole() {
            return roles.contains("essentials_admin");
        }

        @Override
        public void logout() {
        }
    }

    private static String render(Set<String> roles) throws Exception {
        var templateResolver = new ClassLoaderTemplateResolver();
        templateResolver.setPrefix("templates/");
        templateResolver.setSuffix(".html");
        templateResolver.setTemplateMode(TemplateMode.HTML);
        templateResolver.setCharacterEncoding("UTF-8");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templateResolver);
        var viewResolver = new ThymeleafViewResolver();
        viewResolver.setTemplateEngine(engine);
        viewResolver.setCharacterEncoding("UTF-8");

        var controller = new AdminUiController(new EssentialsAdminUiProperties(), new EssentialsAdminApiProperties(),
                                               new User(roles), new ContributedAdminViews(List.of(new WorkflowsAdminView())));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setViewResolvers(viewResolver).build();
        return mvc.perform(get("/essentials/admin"))
                  .andExpect(status().isOk())
                  .andReturn().getResponse().getContentAsString();
    }

    @Test
    void a_workflow_reader_gets_the_nav_entry_section_stylesheet_and_script() throws Exception {
        var html = render(Set.of(DurableWorkflowsRoles.WORKFLOW_READER));

        assertThat(html).contains("data-view=\"workflows\"")
                        .contains(">Workflows<")
                        .contains("data-section=\"workflows\">")
                        .contains(STYLESHEET)
                        .contains(SCRIPT);
        assertThat(html.indexOf(SCRIPT)).isGreaterThan(html.indexOf("/essentials-admin/admin.js"));
    }

    @Test
    void a_reader_who_is_also_a_writer_is_granted_write() throws Exception {
        assertThat(render(Set.of(DurableWorkflowsRoles.WORKFLOW_READER, DurableWorkflowsRoles.WORKFLOW_WRITER)))
                .contains("data-section=\"workflows\" data-granted=\"write\"");
    }

    @Test
    void the_admin_role_sees_the_view_with_write() throws Exception {
        assertThat(render(Set.of("essentials_admin"))).contains("data-view=\"workflows\"")
                                                      .contains("data-section=\"workflows\" data-granted=\"write\"")
                                                      .contains(SCRIPT);
    }

    @Test
    void a_viewer_without_the_reader_role_gets_none_of_it() throws Exception {
        for (var roles : List.of(Set.<String>of(),
                                 Set.of(DurableWorkflowsRoles.WORKFLOW_WRITER),
                                 Set.of(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER))) {
            var html = render(roles);
            assertThat(html).as("roles %s", roles)
                            .doesNotContain("data-view=\"workflows\"")
                            .doesNotContain("data-section=\"workflows\"")
                            .doesNotContain("/essentials-admin/contrib/workflows/")
                            .contains("<script src=\"/essentials-admin/admin.js\"></script>");
        }
    }
}
