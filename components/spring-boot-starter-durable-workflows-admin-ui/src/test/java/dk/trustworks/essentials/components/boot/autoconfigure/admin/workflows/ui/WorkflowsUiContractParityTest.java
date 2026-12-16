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

import org.junit.jupiter.api.*;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parity between the Workflows view and the durable workflows admin contract, in both directions, as
 * {@code AdminUiContractParityTest} does for the console and the published contract: every path {@code workflows.js}
 * calls is declared by the module's OpenAPI fragment, and every path the fragment declares is called by the view.
 * Paths are compared as templates: a segment holding a {@code ${...}} expression stands for a path variable.
 * <p>
 * Also checks that the script reaches the console only through {@code window.EssentialsAdmin}: every name it takes
 * from it is one {@code admin.js} exports there, so a typo fails here rather than in a browser.
 */
class WorkflowsUiContractParityTest {

    private static final String  FRAGMENT     = "/META-INF/essentials/durable-workflows-admin-openapi.json";
    private static final String  WORKFLOWS_JS = "/static/essentials-admin/contrib/workflows/workflows.js";
    private static final String  ADMIN_JS     = "/static/essentials-admin/admin.js";
    private static final Pattern API_CALL     = Pattern.compile("api\\(`([^`]+)`|api\\('([^']+)'");
    private static final Pattern IMPORTED     = Pattern.compile("const \\{([^}]+)} = window\\.EssentialsAdmin;");
    private static final Pattern EXPORTED     = Pattern.compile("window\\.EssentialsAdmin = Object\\.freeze\\(\\{(.*?)}\\);", Pattern.DOTALL);
    /** An element's tag and a data-wf-* attribute in its opening tag (no '<' or '>' in between). */
    private static final Pattern CLICK_HOOK   = Pattern.compile("<(\\w+)\\b[^<>]*?\\bdata-wf-([\\w-]+)");

    private static Set<String> contractPaths;
    private static String      workflowsJs;
    private static String      adminJs;

    @BeforeAll
    static void load() throws Exception {
        try (InputStream fragment = WorkflowsUiContractParityTest.class.getResourceAsStream(FRAGMENT)) {
            assertThat(fragment).as("the fragment must be on the classpath at %s", FRAGMENT).isNotNull();
            contractPaths = new TreeSet<>();
            new ObjectMapper().readTree(fragment).get("paths").propertyNames().forEach(contractPaths::add);
        }
        workflowsJs = read(WORKFLOWS_JS);
        adminJs = read(ADMIN_JS);
    }

    private static String read(String path) throws Exception {
        try (InputStream js = WorkflowsUiContractParityTest.class.getResourceAsStream(path)) {
            assertThat(js).as("%s must be on the classpath", path).isNotNull();
            return new String(js.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Keeps the comparisons from passing vacuously: the controller has eleven endpoints on eleven paths. */
    @Test
    void both_sides_are_discovered() {
        assertThat(contractPaths).hasSize(11);
        assertThat(calledPaths()).hasSize(11);
    }

    @Test
    void every_path_the_page_calls_is_declared_by_the_contract() {
        assertThat(contractPaths).as("workflows.js calls a path the durable workflows fragment does not declare")
                                 .containsAll(calledPaths());
    }

    @Test
    void every_contract_path_is_surfaced_by_the_page() {
        var uncovered = new TreeSet<>(contractPaths);
        uncovered.removeAll(calledPaths());
        assertThat(uncovered).as("the durable workflows API has an operation the Workflows view does not offer").isEmpty();
    }

    /**
     * {@code DefaultDurableWorkflowsApi.shadow} refuses {@code startingAt} without a {@code workflowId}: the contract says
     * so, the shadow form labels its field that way and refuses the combination before it calls the API.
     */
    @Test
    void the_shadow_form_and_the_contract_state_that_starting_at_needs_a_workflow_id() throws Exception {
        try (InputStream fragment = WorkflowsUiContractParityTest.class.getResourceAsStream(FRAGMENT)) {
            var startingAt = new ObjectMapper().readTree(fragment).at("/components/schemas/ApiShadowRequest/properties/startingAt/description");
            assertThat(startingAt.isMissingNode()).as("ApiShadowRequest.startingAt has a description").isFalse();
            assertThat(startingAt.asString()).contains("workflowId").contains("Refused (400) without workflowId");
        }
        assertThat(workflowsJs).contains("Starting at (live instance only)")
                               .contains("if (s.startingAt && !s.workflowId)");
    }

    @Test
    void the_page_talks_only_to_the_api() {
        assertThat(workflowsJs).doesNotContain("DurableWorkflowsApi")
                               .doesNotContain("fetch(");
    }

    @Test
    void the_page_uses_only_names_the_console_exports_on_window_EssentialsAdmin() {
        var imported = IMPORTED.matcher(workflowsJs);
        assertThat(imported.find()).as("workflows.js destructures its helpers from window.EssentialsAdmin").isTrue();
        var exported = EXPORTED.matcher(adminJs);
        assertThat(exported.find()).as("admin.js exports window.EssentialsAdmin").isTrue();

        var exportedNames = names(exported.group(1).replaceAll("/\\*\\*?.*?\\*/", "").replaceAll(":[^,]+", ""));
        var importedNames = names(imported.group(1));
        assertThat(importedNames).contains("registerView", "api", "esc");
        assertThat(exportedNames).as("names workflows.js takes from window.EssentialsAdmin").containsAll(importedNames);
    }

    @Test
    void the_page_reaches_into_none_of_the_console_s_markup() {
        // The console's own DOM ids and globals; a contributed view only gets its section through ctx.host
        for (var internal : List.of("getElementById('nav')", "main.main", "views.", "titles.", "render('", "show('",
                                    "#modal", "pageTitle", "data-section")) {
            assertThat(workflowsJs).as("workflows.js uses the console internal %s", internal).doesNotContain(internal);
        }
    }

    /**
     * Every element the view's click listener reacts to ({@code data-wf-*} hooks) is a {@code <button>}, so a keyboard
     * or screen-reader user reaches it and Enter or Space activates it; a row or cell click alone is not reachable.
     */
    @Test
    void every_click_target_is_a_button_so_the_keyboard_reaches_it() {
        var matcher = CLICK_HOOK.matcher(workflowsJs);
        var hooks   = new TreeMap<String, Set<String>>();
        while (matcher.find()) {
            hooks.computeIfAbsent(matcher.group(2), hook -> new TreeSet<>()).add(matcher.group(1));
        }
        assertThat(hooks).as("the data-wf-* hooks workflows.js renders")
                         .containsKeys("status", "apply", "clear", "close", "page", "select", "action", "upgrade-all", "shadow");
        hooks.forEach((hook, tags) -> assertThat(tags).as("elements carrying data-wf-%s", hook).containsExactly("button"));
    }

    private static Set<String> names(String list) {
        var names = new TreeSet<String>();
        for (var name : list.split(",")) {
            if (!name.isBlank()) {
                names.add(name.trim());
            }
        }
        return names;
    }

    private static SortedSet<String> calledPaths() {
        var paths   = new TreeSet<String>();
        var matcher = API_CALL.matcher(workflowsJs);
        while (matcher.find()) {
            paths.add(templatise(matcher.group(1) != null ? matcher.group(1) : matcher.group(2)));
        }
        return paths;
    }

    private static String templatise(String rawPath) {
        var segments = new ArrayList<String>();
        for (String segment : rawPath.split("\\?")[0].split("/", -1)) {
            segments.add(segment.contains("${") ? "{}" : segment);
        }
        var templated = String.join("/", segments);
        for (String contractPath : contractPaths) {
            if (contractPath.replaceAll("\\{[^}]+}", "{}").equals(templated)) {
                return contractPath;
            }
        }
        return templated;
    }
}
