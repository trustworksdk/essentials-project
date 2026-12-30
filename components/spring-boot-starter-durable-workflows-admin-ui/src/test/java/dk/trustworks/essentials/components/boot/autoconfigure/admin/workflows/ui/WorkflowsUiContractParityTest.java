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
 * {@code AdminUiContractParityTest} does for the console and the published contract: every operation
 * ({@code METHOD path}) {@code workflows.js} calls is declared by the module's OpenAPI fragment, and every operation the
 * fragment declares is called by the view. Paths are compared as templates: a segment holding a {@code ${...}}
 * expression stands for a path variable. The method is the {@code method: '...'} of the call's options object, GET when
 * there is none (as {@code fetch} does). Every query parameter name a call sends is an {@code in: query} parameter of
 * its operation, so a misspelt name fails here rather than in a browser; and every {@code required: true} query
 * parameter of an operation the view calls is sent by that call, so a dropped one fails here rather than as a 400.
 * <p>
 * Also checks that the script reaches the console only through {@code window.EssentialsAdmin}: every name it takes
 * from it is one {@code admin.js} exports there, so a typo fails here rather than in a browser.
 */
class WorkflowsUiContractParityTest {

    private static final String  FRAGMENT     = "/META-INF/essentials/durable-workflows-admin-openapi.json";
    private static final String  WORKFLOWS_JS = "/static/essentials-admin/contrib/workflows/workflows.js";
    private static final String  ADMIN_JS     = "/static/essentials-admin/admin.js";
    /** The path literal of an {@code api(...)} call and, when its options object names one, the method. */
    private static final Pattern API_CALL     = Pattern.compile("api\\((?:`([^`]+)`|'([^']+)')(?:\\s*,\\s*\\{[^}]*?\\bmethod:\\s*'(\\w+)')?");
    /** A query parameter name in a query string: {@code ?name=} or {@code &name=}. */
    private static final Pattern QUERY_NAME   = Pattern.compile("[?&]([A-Za-z_]\\w*)=");
    /** A bare {@code ${variable}} in a query string, whose value is a query string built elsewhere in the script. */
    private static final Pattern QUERY_PART   = Pattern.compile("\\$\\{(\\w+)}");
    private static final Set<String> HTTP_METHODS = Set.of("get", "put", "post", "delete", "patch", "head", "options");
    private static final Pattern IMPORTED     = Pattern.compile("const \\{([^}]+)} = window\\.EssentialsAdmin;");
    /** The opening of the object literal {@code admin.js} exports; its entries are read by {@link #exportedNames}. */
    private static final Pattern EXPORTED     = Pattern.compile("window\\.EssentialsAdmin = Object\\.freeze\\(\\{");
    private static final Pattern IDENTIFIER   = Pattern.compile("[A-Za-z_$][\\w$]*");
    /** The name an object-literal entry starts with: shorthand {@code name}, {@code name: value} or method {@code name(...) {...}}. */
    private static final Pattern ENTRY_NAME   = Pattern.compile("([A-Za-z_$][\\w$]*)\\s*(?::|\\(|$)", Pattern.DOTALL);
    /** An element's tag and a data-wf-* attribute in its opening tag (no '<' or '>' in between). */
    private static final Pattern CLICK_HOOK   = Pattern.compile("<(\\w+)\\b[^<>]*?\\bdata-wf-([\\w-]+)");
    /** An action button of the instance detail: its action and the first argument of its {@code writeAttrs(...)}. */
    private static final Pattern ACTION_BUTTON = Pattern.compile("data-wf-action=\"(\\w+)\" \\$\\{writeAttrs\\(([^,]+),");

    /** {@code if (s.startingAt && !s.workflowId) {}, operands in either order; the match ends at the block's {@code {}. */
    private static final Pattern SHADOW_GUARD = Pattern.compile(
            "if\\s*\\(\\s*(?:s\\.startingAt\\s*&&\\s*!\\s*s\\.workflowId|!\\s*s\\.workflowId\\s*&&\\s*s\\.startingAt)\\s*\\)\\s*\\{");
    /** The body of the {@code SHADOW_FIELDS} object literal, and one {@code fieldId: 'property'} entry of it. */
    private static final Pattern SHADOW_FIELDS      = Pattern.compile("const SHADOW_FIELDS = \\{([^}]+)};");
    private static final Pattern SHADOW_FIELD_ENTRY = Pattern.compile("(\\w+): '(\\w+)'");
    /** The id of a field of the shadow form. */
    private static final Pattern SHADOW_FIELD_ID    = Pattern.compile("\\bwfSh\\w+");
    private static final String  SHADOW_CALL  = "api(`/workflows/${enc(s.type)}/shadow`";

    private static Set<String>              contractPaths;
    /** Each operation of the fragment ({@code METHOD path}) and the names of its {@code in: query} parameters. */
    private static Map<String, Set<String>> contractOperations;
    /** Each operation of the fragment ({@code METHOD path}) and the names of its {@code required: true} {@code in: query} parameters. */
    private static Map<String, Set<String>> contractRequiredQuery;
    private static String                   workflowsJs;
    private static String                   adminJs;

    @BeforeAll
    static void load() throws Exception {
        try (InputStream fragment = WorkflowsUiContractParityTest.class.getResourceAsStream(FRAGMENT)) {
            assertThat(fragment).as("the fragment must be on the classpath at %s", FRAGMENT).isNotNull();
            contractPaths = new TreeSet<>();
            contractOperations = new TreeMap<>();
            contractRequiredQuery = new TreeMap<>();
            var paths = new ObjectMapper().readTree(fragment).get("paths");
            for (var path : paths.propertyNames()) {
                contractPaths.add(path);
                var operations = paths.get(path);
                for (var method : operations.propertyNames()) {
                    if (!HTTP_METHODS.contains(method)) {
                        continue; // a path-level key such as parameters or summary
                    }
                    var queryNames    = new TreeSet<String>();
                    var requiredNames = new TreeSet<String>();
                    var parameters    = operations.get(method).get("parameters");
                    if (parameters != null) {
                        parameters.forEach(parameter -> {
                            if ("query".equals(parameter.path("in").asString())) {
                                queryNames.add(parameter.get("name").asString());
                                if (parameter.path("required").asBoolean(false)) {
                                    requiredNames.add(parameter.get("name").asString());
                                }
                            }
                        });
                    }
                    var operation = method.toUpperCase(Locale.ROOT) + " " + path;
                    contractOperations.put(operation, queryNames);
                    contractRequiredQuery.put(operation, requiredNames);
                }
            }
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

    /**
     * Keeps the comparisons from passing vacuously: the controller has thirteen endpoints on thirteen paths, and both the
     * method and the query names (one of them built outside the call) are read from the calls.
     */
    @Test
    void both_sides_are_discovered() {
        assertThat(contractPaths).hasSize(13);
        assertThat(contractOperations).hasSize(13);
        assertThat(calledPaths()).hasSize(13);
        var calls = calls(workflowsJs);
        assertThat(calls.keySet()).hasSize(13)
                                  .contains("POST /workflows/instances/{type}/{workflowId}/retry", "GET /workflows/running-per-version", "GET /workflows/upgrades");
        assertThat(calls.get("GET /workflows/instances")).containsExactlyInAnyOrder("type", "version", "offset", "limit", "status");
        assertThat(calls.get("GET /workflows/instances/{type}/{workflowId}")).containsExactlyInAnyOrder("offset", "limit");
        assertThat(calls.get("POST /workflows/instances/{type}/{workflowId}/upgrade")).containsExactly("toVersion");
        assertThat(calls.get("GET /workflows/types/{type}/versions/{version}/upgrade-check")).containsExactlyInAnyOrder("toVersion", "startAfter");
        assertThat(calls.get("POST /workflows/types/{type}/versions/{version}/upgrade")).containsExactlyInAnyOrder("toVersion", "startAfter");
    }

    @Test
    void every_operation_the_page_calls_is_declared_by_the_contract() {
        assertThat(contractOperations.keySet()).as("workflows.js calls an operation (method and path) the durable workflows fragment does not declare")
                                               .containsAll(calls(workflowsJs).keySet());
    }

    @Test
    void every_contract_operation_is_surfaced_by_the_page() {
        var uncovered = new TreeSet<>(contractOperations.keySet());
        uncovered.removeAll(calls(workflowsJs).keySet());
        assertThat(uncovered).as("the durable workflows API has an operation the Workflows view does not offer").isEmpty();
    }

    @Test
    void every_query_parameter_the_page_sends_is_declared_by_its_operation() {
        calls(workflowsJs).forEach((operation, queryNames) -> {
            if (contractOperations.containsKey(operation)) {
                assertThat(contractOperations.get(operation)).as("query parameters of %s in the fragment", operation).containsAll(queryNames);
            }
        });
    }

    /**
     * The other direction: every {@code required: true} {@code in: query} parameter of an operation is sent by the
     * page's call to it, so a dropped required name fails here rather than as a 400 in a browser.
     */
    @Test
    void every_required_query_parameter_is_sent_by_the_page() {
        assertThat(contractRequiredQuery).as("operations with a required query parameter in the fragment")
                                         .containsEntry("POST /workflows/instances/{type}/{workflowId}/upgrade", Set.of("toVersion"))
                                         .containsEntry("POST /workflows/types/{type}/versions/{version}/upgrade", Set.of("toVersion"));
        assertThat(unsentRequiredQueryNames(workflowsJs)).as("required query parameters workflows.js does not send, per operation").isEmpty();
    }

    /**
     * The gate sees what a path-only comparison missed: a POST sent without its method, a misspelt query name, and a
     * required query name the call no longer sends.
     */
    @Test
    void a_missing_method_or_a_misspelt_query_name_fails_the_comparison() {
        var withoutMethod = workflowsJs.replace("/retry`, { method: 'POST' })", "/retry`)");
        assertThat(withoutMethod).isNotEqualTo(workflowsJs);
        assertThat(calls(withoutMethod)).containsKey("GET /workflows/instances/{type}/{workflowId}/retry");
        assertThat(contractOperations).doesNotContainKey("GET /workflows/instances/{type}/{workflowId}/retry");

        var misspelt = workflowsJs.replace("/upgrade?toVersion=", "/upgrade?to_version=");
        assertThat(misspelt).isNotEqualTo(workflowsJs);
        assertThat(calls(misspelt).get("POST /workflows/instances/{type}/{workflowId}/upgrade")).containsExactly("to_version");
        assertThat(contractOperations.get("POST /workflows/instances/{type}/{workflowId}/upgrade")).contains("toVersion")
                                                                                                 .doesNotContain("to_version");

        var withoutRequired = workflowsJs.replace("/upgrade?toVersion=${enc(toVersion)}&startAfter=", "/upgrade?startAfter=");
        assertThat(withoutRequired).isNotEqualTo(workflowsJs);
        assertThat(unsentRequiredQueryNames(withoutRequired))
                .containsExactly(Map.entry("POST /workflows/types/{type}/versions/{version}/upgrade", Set.of("toVersion")));
    }

    /**
     * A result lists only the first ids of each outcome, for one range of instances: the page takes the numbers from the
     * counts and offers the next range from {@code continueAfter}, for the upgrade and for its check.
     */
    @Test
    void the_upgrade_dialogs_use_the_returned_counts_and_offer_the_next_range() {
        assertThat(workflowsJs).contains("upgrade: r.upgradedCount, refuse: r.refusedCount, retry: r.retryLaterCount")
                               .contains("upgrade: r.wouldUpgradeCount, refuse: r.wouldRefuseCount, retry: r.retryLaterCount")
                               .contains("upgradeRange(type, version, toVersion, r.continueAfter, total)")
                               .contains("checkRange(type, version, toVersion, r.continueAfter, total)")
                               .doesNotContain("pgraded.length", "wouldUpgrade.length", "retryLater.length");
    }

    /**
     * The detail holds one page of the timeline: the page offers the others, starts at the last one again for every
     * instance opened, and says which entries the Flow card is drawn from and that a page's last transition may continue
     * on the next page.
     */
    @Test
    void the_instance_detail_pages_its_timeline() {
        assertThat(workflowsJs).contains("data-wf-timeline=\"${Math.max(0, offset - limit)}\"")
                               .contains("data-wf-timeline=\"${next}\"")
                               .contains("wf.selected = same ? null : picked;\n                wf.timelineOffset = null;")
                               .contains("Drawn from timeline entries ${timelineRange(detail)}")
                               .contains("const more = detail.timelineOffset + detail.timeline.length < detail.timelineTotal;")
                               .contains("const cut = more && i === columns.length - 1;")
                               .contains("${drawn}<div class=\"wf-flow-none nil\">may continue on the next timeline page</div>");
    }

    /**
     * Each operation {@code script} calls that the fragment declares, with the names of its required query parameters
     * the call does not send; an operation that sends them all is left out.
     */
    private static SortedMap<String, Set<String>> unsentRequiredQueryNames(String script) {
        var unsent = new TreeMap<String, Set<String>>();
        calls(script).forEach((operation, queryNames) -> {
            var missing = new TreeSet<>(contractRequiredQuery.getOrDefault(operation, Set.of()));
            missing.removeAll(queryNames);
            if (!missing.isEmpty()) {
                unsent.put(operation, missing);
            }
        });
        return unsent;
    }

    /**
     * {@code DefaultDurableWorkflowsApi.shadow} refuses {@code startingAt} without a {@code workflowId}: the contract says
     * so, the shadow form labels its field that way, and {@code runShadow} has a guard for the combination whose block
     * throws or returns, placed before its call to the shadow endpoint.
     */
    @Test
    void the_shadow_form_and_the_contract_state_that_starting_at_needs_a_workflow_id() throws Exception {
        try (InputStream fragment = WorkflowsUiContractParityTest.class.getResourceAsStream(FRAGMENT)) {
            var startingAt = new ObjectMapper().readTree(fragment).at("/components/schemas/ApiShadowRequest/properties/startingAt/description");
            assertThat(startingAt.isMissingNode()).as("ApiShadowRequest.startingAt has a description").isFalse();
            assertThat(startingAt.asString()).contains("Refused (400) without workflowId");
        }
        assertThat(workflowsJs).contains("Clock start (live instance only");
        assertThat(startingAtGuardProblem(workflowsJs)).as("runShadow's startingAt-without-workflowId guard").isNull();
    }

    /**
     * The gate catches a guard moved after the call or one that no longer leaves the function, and accepts the
     * operands in either order.
     */
    @Test
    void a_moved_or_non_exiting_starting_at_guard_fails_the_check() {
        var guard = SHADOW_GUARD.matcher(workflowsJs);
        assertThat(guard.find()).as("the guard is found").isTrue();
        var block = workflowsJs.substring(guard.end() - 1, blockEnd(workflowsJs, guard.end() - 1) + 1);

        var swapped = workflowsJs.replace("if (s.startingAt && !s.workflowId)", "if (!s.workflowId && s.startingAt)");
        assertThat(swapped).isNotEqualTo(workflowsJs);
        assertThat(startingAtGuardProblem(swapped)).isNull();

        var nonExiting = workflowsJs.replace(block, "{ console.warn('startingAt without workflowId'); }");
        assertThat(nonExiting).isNotEqualTo(workflowsJs);
        assertThat(startingAtGuardProblem(nonExiting)).contains("neither throws nor returns");

        var withoutGuard = workflowsJs.substring(0, guard.start()) + workflowsJs.substring(guard.end() - 1 + block.length());
        var call = withoutGuard.indexOf(SHADOW_CALL);
        assertThat(call).isPositive();
        var moved = withoutGuard.substring(0, call) + withoutGuard.substring(call, withoutGuard.indexOf(';', call) + 1)
                    + "\n            " + workflowsJs.substring(guard.start(), guard.end() - 1) + block
                    + withoutGuard.substring(withoutGuard.indexOf(';', call) + 1);
        assertThat(startingAtGuardProblem(moved)).contains("not before");
    }

    /**
     * Checks that {@code runShadow} has a guard for {@code startingAt} without {@code workflowId}, that the guard's
     * block throws or returns, and that it comes before the call to the shadow endpoint in the same function.
     *
     * @return a description of what is wrong, or {@code null} when the guard is in place
     */
    private static String startingAtGuardProblem(String script) {
        var start = script.indexOf("async function runShadow()");
        if (start < 0) return "no runShadow function";
        var bodyStart = script.indexOf('{', start);
        var body = script.substring(bodyStart, blockEnd(script, bodyStart) + 1);
        var guard = SHADOW_GUARD.matcher(body);
        if (!guard.find()) return "no guard for startingAt without workflowId in runShadow";
        var call = body.indexOf(SHADOW_CALL);
        if (call < 0) return "no call to the shadow endpoint in runShadow";
        var guardBlock = body.substring(guard.end() - 1, blockEnd(body, guard.end() - 1) + 1);
        if (!guardBlock.matches("(?s).*\\b(?:throw|return)\\b.*")) return "guard block neither throws nor returns";
        if (guard.start() > call) return "guard is not before the shadow call";
        return null;
    }

    /** The index of the {@code }} that closes the block opened by the {@code {} at {@code open}. */
    private static int blockEnd(String script, int open) {
        var depth = 0;
        for (var i = open; i < script.length(); i++) {
            var c = script.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        throw new IllegalStateException("unclosed block at " + open);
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
        var exportedNames = exportedNames(adminJs);
        var importedNames = names(imported.group(1));
        assertThat(importedNames).as("names workflows.js destructures from window.EssentialsAdmin")
                                 .allMatch(name -> IDENTIFIER.matcher(name).matches())
                                 .contains("registerView", "api", "esc");
        assertThat(exportedNames).contains("apiVersion", "registerView", "apiBasePath", "openDialog", "closeDialog");
        assertThat(exportedNames).as("names workflows.js takes from window.EssentialsAdmin").containsAll(importedNames);
    }

    /**
     * The export names are read per top-level entry of the object literal, so an entry whose value holds a comma or a
     * nested brace ({@code name: (a, b) => ...}, {@code name: fn({ x: 1 })}) neither adds a fragment nor ends the
     * object early.
     */
    @Test
    void export_names_are_read_from_each_top_level_entry() {
        var script = """
                window.EssentialsAdmin = Object.freeze({
                    /** A doc comment, with a comma: and a colon. */
                    apiVersion: 1,
                    pair: (a, b) => ({ a, b }),
                    call: fn(x, { y: 1 }),
                    text: 'a, b: c',
                    method(a, b) { return a; },
                    api, esc, // trailing comment, with a comma
                    last
                });
                window.Other = Object.freeze({ notExported });
                """;
        assertThat(exportedNames(script)).containsExactlyInAnyOrder("apiVersion", "pair", "call", "text", "method", "api", "esc", "last");
    }

    @Test
    void an_export_entry_that_does_not_start_with_a_name_fails_loudly() {
        var script = "window.EssentialsAdmin = Object.freeze({ api, ...rest });";
        Assertions.assertThrows(AssertionError.class, () -> exportedNames(script));
    }

    /**
     * The names of the {@code window.EssentialsAdmin = Object.freeze({...})} object literal in {@code script}: the leading
     * identifier of each top-level entry ({@code name}, {@code name: value} or {@code name(...) {...}}). Commas and
     * braces inside a value, a string or a comment do not split or end the literal; an entry that does not start with an
     * identifier fails the test rather than being skipped.
     */
    private static Set<String> exportedNames(String script) {
        var start = EXPORTED.matcher(script);
        assertThat(start.find()).as("admin.js exports window.EssentialsAdmin").isTrue();
        var names   = new TreeSet<String>();
        var entry   = new StringBuilder();
        var depth   = 0;
        var i       = start.end();
        for (; i < script.length(); i++) {
            char c = script.charAt(i);
            if (c == '/' && i + 1 < script.length() && (script.charAt(i + 1) == '*' || script.charAt(i + 1) == '/')) {
                var end = script.charAt(i + 1) == '*' ? script.indexOf("*/", i + 2) + 1 : script.indexOf('\n', i);
                assertThat(end).as("comment in window.EssentialsAdmin is closed").isPositive();
                i = end;
                entry.append(' ');
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                var end = i + 1;
                while (end < script.length() && script.charAt(end) != c) {
                    end += script.charAt(end) == '\\' ? 2 : 1;
                }
                entry.append(script, i, Math.min(end + 1, script.length()));
                i = end;
                continue;
            }
            if (depth == 0 && (c == ',' || c == '}')) {
                addEntryName(names, entry.toString());
                entry.setLength(0);
                if (c == '}') {
                    return names;
                }
                continue;
            }
            if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
            }
            entry.append(c);
        }
        throw new AssertionError("the window.EssentialsAdmin object literal is not closed");
    }

    private static void addEntryName(Set<String> names, String entry) {
        if (entry.isBlank()) {
            return; // a trailing comma
        }
        var name = ENTRY_NAME.matcher(entry.strip());
        assertThat(name.lookingAt()).as("window.EssentialsAdmin entry starts with a name: %s", entry.strip()).isTrue();
        names.add(name.group(1));
    }

    @Test
    void the_page_reaches_into_none_of_the_console_s_markup() {
        assertThat(consoleInternalsUsedBy(workflowsJs)).as("console internals workflows.js uses").isEmpty();
    }

    /**
     * The identifier-shaped internals match only as whole names, so a view's own {@code previews.}, {@code subtitles.},
     * {@code wfRender('} or {@code toggleShow('} does not trip the check, while the console's own names still do.
     */
    @Test
    void console_internals_match_only_as_whole_names() {
        assertThat(consoleInternalsUsedBy("previews.x; subtitles.y; wfRender('a'); toggleShow('b'); ctx.render('c'); s.pageTitles; wfpageTitle; domain.main"))
                .isEmpty();
        assertThat(consoleInternalsUsedBy("views.x; titles.y; render('a'); show('b'); pageTitle; main.main; getElementById('nav'); #modal; data-section"))
                .containsExactlyInAnyOrder("views.", "titles.", "render('", "show('", "pageTitle", "main.main", "getElementById('nav')", "#modal",
                                           "data-section");
    }

    /**
     * The console's own DOM ids and globals that {@code script} names; a contributed view only gets its section through
     * {@code ctx.host}. An identifier-shaped internal counts only when no identifier character, {@code $} or {@code .}
     * precedes it, and, when it ends in an identifier character, no identifier character or {@code $} follows it; the
     * others are matched literally.
     */
    private static List<String> consoleInternalsUsedBy(String script) {
        var used = new ArrayList<String>();
        for (var literal : List.of("getElementById('nav')", "#modal", "data-section")) {
            if (script.contains(literal)) {
                used.add(literal);
            }
        }
        for (var name : List.of("main.main", "views.", "titles.", "render('", "show('", "pageTitle")) {
            var trailing = Character.isJavaIdentifierPart(name.charAt(name.length() - 1)) ? "(?![\\w$])" : "";
            if (Pattern.compile("(?<![\\w$.])" + Pattern.quote(name) + trailing).matcher(script).find()) {
                used.add(name);
            }
        }
        return used;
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
                         .containsKeys("status", "apply", "clear", "close", "page", "select", "action", "upgrade-all", "upgrade-info", "shadow");
        hooks.forEach((hook, tags) -> assertThat(tags).as("elements carrying data-wf-%s", hook).containsExactly("button"));
    }

    /**
     * The engine refuses or ignores a signal, retry, cancel and terminate of a {@code DIVERGED} instance, so the detail
     * disables those four for it as well as for an ended one; it accepts a resume and an upgrade, so those two stay enabled.
     */
    @Test
    void a_diverged_instance_offers_only_resume_and_upgrade() {
        assertThat(workflowsJs).contains("const ENDED = new Set(['COMPLETED', 'FAILED', 'TERMINATED']);",
                                         "const ended = ENDED.has(i.status);",
                                         "const diverged = i.status === 'DIVERGED';",
                                         "const stopped = ended || diverged;");
        var applicable = new TreeMap<String, String>();
        var matcher    = ACTION_BUTTON.matcher(workflowsJs);
        while (matcher.find()) {
            applicable.put(matcher.group(1), matcher.group(2));
        }
        assertThat(applicable).as("the condition each action button of the detail is enabled under")
                              .containsOnly(Map.entry("signal", "!stopped"),
                                            Map.entry("retry", "!stopped && hasOpenWork(i)"),
                                            Map.entry("resume", "diverged"),
                                            Map.entry("upgrade", "!ended"),
                                            Map.entry("cancel", "!stopped"),
                                            Map.entry("terminate", "!stopped"));
    }

    /**
     * {@code DefaultDurableWorkflowsApi.getInstances} refuses a version without a type, so the toolbar disables its Version
     * field while Type is "any", and {@code readFilters} drops the version when no type is chosen.
     */
    @Test
    void the_version_filter_needs_a_type() {
        assertThat(workflowsJs).as("the Version field is disabled without a type")
                               .containsPattern("<input type=\"number\" id=\"wfVersion\"[^>]*\\$\\{wf\\.type \\? '' : 'disabled title=\"[^\"]+\"'}>");
        assertThat(workflowsJs).as("readFilters keeps the version only with a type")
                               .contains("wf.version = wf.type ? field('wfVersion').trim() : '';")
                               .doesNotContain("wf.version = field('wfVersion')");
    }

    /**
     * A re-render rebuilds the shadow form from {@code wf.shadow}, so each of its fields is in {@code SHADOW_FIELDS} and the
     * view's {@code input} listener copies the field there as the operator edits it. The result names the version its own
     * run asked for, not the one now in the form.
     */
    @Test
    void a_re_render_keeps_what_was_typed_in_the_shadow_form() {
        var formStart = workflowsJs.indexOf("function shadowCard()");
        assertThat(formStart).as("shadowCard is found").isNotNegative();
        var form     = workflowsJs.substring(formStart, workflowsJs.indexOf("function shadowResult()", formStart));
        var rendered = new TreeSet<String>();
        SHADOW_FIELD_ID.matcher(form).results().forEach(match -> rendered.add(match.group()));

        var declaration = SHADOW_FIELDS.matcher(workflowsJs);
        assertThat(declaration.find()).as("SHADOW_FIELDS is declared").isTrue();
        var kept = new TreeMap<String, String>();
        SHADOW_FIELD_ENTRY.matcher(declaration.group(1)).results().forEach(match -> kept.put(match.group(1), match.group(2)));

        assertThat(kept).as("the wf.shadow property each field is kept in")
                        .containsOnly(Map.entry("wfShType", "type"),
                                      Map.entry("wfShVersion", "version"),
                                      Map.entry("wfShId", "workflowId"),
                                      Map.entry("wfShMode", "mode"),
                                      Map.entry("wfShStart", "startingAt"),
                                      Map.entry("wfShInput", "input"),
                                      Map.entry("wfShStubs", "stubs"),
                                      Map.entry("wfShSignals", "signals"));
        assertThat(rendered).as("the fields the shadow form renders").isEqualTo(kept.keySet());
        assertThat(workflowsJs).as("the input listener keeps wf.shadow current")
                               .containsPattern("host\\.addEventListener\\('input', \\(e\\) => \\{\\s*"
                                                + "const key = SHADOW_FIELDS\\[e\\.target\\.id];\\s*"
                                                + "if \\(key\\) wf\\.shadow\\[key] = e\\.target\\.value;");
        assertThat(workflowsJs).as("the previewed upgrade names the version the run asked for")
                               .contains("s.resultVersion = request.version;", "${s.resultVersion ? `version ${esc(s.resultVersion)}`");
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

    /**
     * Each operation ({@code METHOD path}) the script calls, with the query parameter names it sends there: those in the
     * literal, and those of a query string a bare {@code ${variable}} in it inserts, read from that variable's
     * {@code const} declaration in the script.
     */
    private static SortedMap<String, Set<String>> calls(String script) {
        var calls   = new TreeMap<String, Set<String>>();
        var matcher = API_CALL.matcher(script);
        while (matcher.find()) {
            var rawPath    = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            var method     = matcher.group(3) != null ? matcher.group(3).toUpperCase(Locale.ROOT) : "GET";
            var queryNames = calls.computeIfAbsent(method + " " + templatise(rawPath), operation -> new TreeSet<>());
            var query      = rawPath.contains("?") ? rawPath.substring(rawPath.indexOf('?')) : "";
            queryNames.addAll(queryNames(query));
            var parts = QUERY_PART.matcher(query);
            while (parts.find()) {
                var declaration = Pattern.compile("const " + parts.group(1) + " = ([^;]+);").matcher(script);
                assertThat(declaration.find()).as("the query string %s inserts is declared with const in workflows.js", parts.group()).isTrue();
                queryNames.addAll(queryNames(declaration.group(1)));
            }
        }
        return calls;
    }

    private static Set<String> queryNames(String query) {
        var names   = new TreeSet<String>();
        var matcher = QUERY_NAME.matcher(query);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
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
