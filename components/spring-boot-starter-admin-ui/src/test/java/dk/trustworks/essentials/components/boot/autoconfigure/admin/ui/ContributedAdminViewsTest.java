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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Validation and ordering of contributed views. A rejected view fails the application context at startup.
 */
class ContributedAdminViewsTest {

    record View(String id, String navLabel, Set<String> requiredRoles, List<String> scriptUrls,
                List<String> stylesheetUrls, int order, Map<String, Set<String>> capabilities) implements ContributedAdminView {
        static View valid(String id) {
            return new View(id, "Label", Set.of("role"), List.of("/essentials-admin/contrib/" + id + "/view.js"),
                            List.of(), 0, Map.of());
        }

        View withScript(String url) {
            return new View(id, navLabel, requiredRoles, List.of(url), stylesheetUrls, order, capabilities);
        }

        View withOrder(int newOrder) {
            return new View(id, navLabel, requiredRoles, scriptUrls, stylesheetUrls, newOrder, capabilities);
        }
    }

    @Test
    void a_valid_view_is_accepted() {
        var view = new View("workflows", "Workflows", Set.of("r"),
                            List.of("/essentials-admin/contrib/workflows/js/workflows.min.js"),
                            List.of("/essentials-admin/contrib/workflows/workflows.css"), 0, Map.of("write", Set.of("w")));
        assertThat(new ContributedAdminViews(List.of(view)).all()).containsExactly(view);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://cdn.example.com/x.js",
            "//evil.example.com/essentials-admin/contrib/v/x.js",
            "/essentials-admin/contrib/other/x.js",
            "/essentials-admin/contrib/v/../admin.js",
            "/essentials-admin/contrib/v/./x.js",
            "/essentials-admin/contrib/v//x.js",
            "/essentials-admin/contrib/v/x.js?v=1",
            "/essentials-admin/contrib/v/x.js#f",
            "/essentials-admin/contrib/v/x.css",
            "/essentials-admin/contrib/v/.js",
            "essentials-admin/contrib/v/x.js",
            "javascript:alert(1)//.js"
    })
    void a_script_url_outside_the_view_s_own_static_folder_is_rejected(String url) {
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(View.valid("v").withScript(url))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same-origin");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Upper", "1st", "has space", "a\"b", "queues", "overview"})
    void an_invalid_or_built_in_id_is_rejected(String id) {
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(View.valid(id))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void two_views_with_one_id_are_rejected() {
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(View.valid("dup"), View.valid("dup"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dup");
    }

    @Test
    void a_view_without_required_roles_is_rejected() {
        var view = new View("v", "Label", Set.of(), List.of("/essentials-admin/contrib/v/x.js"), List.of(), 0, Map.of());
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(view))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_view_without_a_label_or_script_is_rejected() {
        var noLabel  = new View("v", " ", Set.of("r"), List.of("/essentials-admin/contrib/v/x.js"), List.of(), 0, Map.of());
        var noScript = new View("v", "Label", Set.of("r"), List.of(), List.of(), 0, Map.of());
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(noLabel))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(noScript))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_capability_with_a_bad_name_or_no_roles_is_rejected() {
        var badName = new View("v", "L", Set.of("r"), List.of("/essentials-admin/contrib/v/x.js"), List.of(), 0, Map.of("a b", Set.of("w")));
        var noRoles = new View("v", "L", Set.of("r"), List.of("/essentials-admin/contrib/v/x.js"), List.of(), 0, Map.of("write", Set.of()));
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(badName))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ContributedAdminViews(List.of(noRoles))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void views_are_ordered_by_order_then_id() {
        var b = View.valid("b");
        var a = View.valid("a");
        var first = View.valid("z").withOrder(-1);
        assertThat(new ContributedAdminViews(List.of(b, a, first)).all()).containsExactly(first, a, b);
    }

    @Test
    void visibility_needs_any_required_role_or_the_admin_role() {
        var view  = new View("v", "L", Set.of("r1", "r2"), List.of("/essentials-admin/contrib/v/x.js"), List.of(), 0, Map.of());
        var views = new ContributedAdminViews(List.of(view));
        assertThat(views.visibleTo(new ContributedAdminViewRenderTest.User(Set.of("r2")))).hasSize(1);
        assertThat(views.visibleTo(new ContributedAdminViewRenderTest.User(Set.of("essentials_admin")))).hasSize(1);
        assertThat(views.visibleTo(new ContributedAdminViewRenderTest.User(Set.of("other")))).isEmpty();
    }
}
