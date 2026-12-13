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

package dk.trustworks.essentials.components.boot.autoconfigure.admin.ui;

import dk.trustworks.essentials.components.boot.autoconfigure.admin.api.EssentialsAdminApiProperties;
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
 * Renders the real {@code index.html} through Thymeleaf with one contributed view, and checks what reaches the
 * browser for viewers with and without the view's role.
 */
class ContributedAdminViewRenderTest {

    static final String VIEWER_ROLE = "test_view_reader";
    static final String WRITER_ROLE = "test_view_writer";

    static class TestView implements ContributedAdminView {
        @Override
        public String id() {
            return "testView";
        }

        @Override
        public String navLabel() {
            return "Test <b>view</b> & co";
        }

        @Override
        public Set<String> requiredRoles() {
            return Set.of(VIEWER_ROLE);
        }

        @Override
        public List<String> scriptUrls() {
            return List.of("/essentials-admin/contrib/testView/test-view.js");
        }

        @Override
        public List<String> stylesheetUrls() {
            return List.of("/essentials-admin/contrib/testView/test-view.css");
        }

        @Override
        public Map<String, Set<String>> capabilities() {
            return Map.of("write", Set.of(WRITER_ROLE));
        }
    }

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
        return render(roles, "");
    }

    private static String render(Set<String> roles, String contextPath) throws Exception {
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
                                               new User(roles), new ContributedAdminViews(List.of(new TestView())));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setViewResolvers(viewResolver).build();
        return mvc.perform(get(contextPath + "/essentials/admin").contextPath(contextPath))
                  .andExpect(status().isOk())
                  .andReturn().getResponse().getContentAsString();
    }

    @Test
    void a_viewer_with_the_role_gets_the_nav_entry_section_stylesheet_and_script_after_admin_js() throws Exception {
        var html = render(Set.of(VIEWER_ROLE));

        assertThat(html).contains("data-view=\"testView\"")
                        .contains("data-section=\"testView\"")
                        .contains(">Extensions<")
                        .contains("<link rel=\"stylesheet\" href=\"/essentials-admin/contrib/testView/test-view.css\">")
                        .contains("<script src=\"/essentials-admin/contrib/testView/test-view.js\"></script>");
        assertThat(html.indexOf("/essentials-admin/contrib/testView/test-view.js"))
                .isGreaterThan(html.indexOf("/essentials-admin/admin.js"));
        assertThat(html.indexOf("/essentials-admin/contrib/testView/test-view.css"))
                .isGreaterThan(html.indexOf("/essentials-admin/admin.css"));
    }

    @Test
    void the_contributed_label_is_escaped() throws Exception {
        var html = render(Set.of(VIEWER_ROLE));

        assertThat(html).contains("Test &lt;b&gt;view&lt;/b&gt; &amp; co")
                        .doesNotContain("<b>view</b>");
    }

    @Test
    void a_viewer_without_the_role_gets_none_of_it() throws Exception {
        var html = render(Set.of("some_other_role"));

        assertThat(html).doesNotContain("testView")
                        .doesNotContain("/essentials-admin/contrib/")
                        .doesNotContain(">Extensions<");
    }

    @Test
    void the_admin_role_sees_the_view_and_every_capability() throws Exception {
        var html = render(Set.of("essentials_admin"));

        assertThat(html).contains("data-view=\"testView\"")
                        .contains("data-granted=\"write\"");
    }

    @Test
    void a_capability_is_granted_only_with_its_role() throws Exception {
        // Thymeleaf drops an attribute whose value is empty; admin.js reads a missing data-granted as no capability.
        assertThat(render(Set.of(VIEWER_ROLE))).contains("data-section=\"testView\">");
        assertThat(render(Set.of(VIEWER_ROLE, WRITER_ROLE))).contains("data-section=\"testView\" data-granted=\"write\"");
    }

    @Test
    void the_existing_views_still_render() throws Exception {
        for (var roles : List.of(Set.of(VIEWER_ROLE), Set.<String>of())) {
            var html = render(roles);
            for (var view : ContributedAdminViews.BUILT_IN_VIEW_IDS) {
                assertThat(html).contains("data-view=\"" + view + "\"")
                                .contains("data-section=\"" + view + "\"");
            }
            assertThat(html).contains("<script src=\"/essentials-admin/admin.js\"></script>")
                            .contains("<link rel=\"stylesheet\" href=\"/essentials-admin/admin.css\">");
        }
    }

    @Test
    void contributed_assets_follow_the_context_path_like_the_console_s_own() throws Exception {
        var html = render(Set.of(VIEWER_ROLE), "/app");

        assertThat(html).contains("<script src=\"/app/essentials-admin/admin.js\"></script>")
                        .contains("<script src=\"/app/essentials-admin/contrib/testView/test-view.js\"></script>");
    }
}
