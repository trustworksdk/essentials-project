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

import org.junit.jupiter.api.*;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parity gate between the UI and the contract, in both directions.
 * <p>
 * The UI's whole reason for existing is to demonstrate that the published contract is sufficient to build
 * an admin console on. That claim decays silently: an endpoint gets added and nothing surfaces it, or the
 * UI starts calling a path that was renamed. Both are build failures here.
 * <p>
 * Paths are compared as templates. The UI interpolates real values, so
 * {@code /durable-queues/messages/${id}} is normalised back to the contract's
 * {@code /durable-queues/messages/{queueEntryId}} shape by replacing every path segment that contains an
 * expression with a placeholder, then comparing structure rather than literal text.
 */
class AdminUiContractParityTest {

    private static final String CONTRACT_RESOURCE = "/openapi/essentials-admin-api.yaml";
    private static final String ADMIN_JS          = "/static/essentials-admin/admin.js";

    /** Matches a quoted path passed to api(...), template expressions included. */
    private static final Pattern API_CALL = Pattern.compile("api\\(`([^`]+)`|api\\('([^']+)'");

    private static Set<String> contractPaths;
    private static String      adminJs;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void load() throws Exception {
        try (InputStream contract = AdminUiContractParityTest.class.getResourceAsStream(CONTRACT_RESOURCE)) {
            assertThat(contract).as("contract must be on the test classpath at %s", CONTRACT_RESOURCE).isNotNull();
            var document = (Map<String, Object>) new Yaml().load(contract);
            contractPaths = new TreeSet<>(((Map<String, Object>) document.get("paths")).keySet());
        }
        try (InputStream js = AdminUiContractParityTest.class.getResourceAsStream(ADMIN_JS)) {
            assertThat(js).as("admin.js must be packaged at %s", ADMIN_JS).isNotNull();
            adminJs = new String(js.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Keeps the comparisons below from passing vacuously. */
    @Test
    void both_sides_are_discovered() {
        // 38 before the shard-owned queue engine was published; its paths bring it to 48 — nine, plus
        // resurrecting a whole ordered key, which is how a key stopped behind a dead letter is
        // recovered. A literal rather than a computed figure on purpose: it is a tripwire for the
        // contract silently losing paths, which the two parity assertions below cannot see. The ranked
        // slow-query and the table statistics paths bring it to 50, running a scheduler job on demand to 51,
        // the four event-causation lookups to 55, resuming a subscription stopped by its error policy to 56, and
        // releasing a shard-owned ordered unit a stop kept behind a hung handler to 57, and the new event store
        // engine's seven event-log subscription paths to 64, and retrying or discarding every parked head of an
        // event-log subscription at once to 66.
        assertThat(contractPaths).hasSize(48 + 18);
        assertThat(calledPaths()).isNotEmpty();
    }

    @Test
    void superseded_paths_are_still_in_the_contract_and_no_longer_called() {
        assertThat(contractPaths).containsAll(SUPERSEDED_PATHS);
        assertThat(calledPaths()).doesNotContainAnyElementsOf(SUPERSEDED_PATHS);
    }

    @Test
    void every_path_the_ui_calls_is_declared_by_the_contract() {
        assertThat(contractPaths)
                .as("""
                    admin.js calls a path the contract does not declare. Either the call is wrong, or the \
                    contract needs regenerating from the SPIs.""")
                .containsAll(calledPaths());
    }

    /**
     * Contract paths the console deliberately does not call, because a newer operation covers the same ground and the
     * console uses that one. They stay in the contract for existing API clients.
     */
    private static final Set<String> SUPERSEDED_PATHS = Set.of(
            // Covered by /postgresql/query-statistics/slowest, which the console calls with a selectable ranking
            "/postgresql/query-statistics/top-ten-slowest",
            // Covered by /postgresql/table-statistics, which reports every Essentials table rather than only the
            // event-stream tables, in one call
            "/event-store/statistics/table-sizes",
            "/event-store/statistics/table-activity",
            "/event-store/statistics/table-cache-hit-ratio");

    /**
     * The new event store engine's subscription admin operations (tag {@code event-log-subscriptions}), surfaced by the
     * console's event-log subscriptions view (phase 10 of the event-store redesign). Named here as well as covered by
     * {@link #every_contract_path_is_surfaced_by_the_ui()}, so a view that stops calling one fails with the path named.
     */
    private static final Set<String> EVENT_LOG_SUBSCRIPTION_PATHS = Set.of(
            "/event-log/subscriptions",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/parked-events",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/parked-events/{globalOrder}/retry",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/parked-events/{globalOrder}/discard",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/parked-events/retry-all",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/parked-events/discard-all",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/reset",
            "/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/instances/{instanceName}");

    @Test
    void every_event_log_subscription_path_is_called_by_the_ui() {
        assertThat(contractPaths).containsAll(EVENT_LOG_SUBSCRIPTION_PATHS);
        assertThat(calledPaths()).containsAll(EVENT_LOG_SUBSCRIPTION_PATHS);
    }

    @Test
    void every_contract_path_is_surfaced_by_the_ui() {
        var uncovered = new TreeSet<>(contractPaths);
        uncovered.removeAll(calledPaths());
        uncovered.removeAll(SUPERSEDED_PATHS);

        assertThat(uncovered)
                .as("""
                    The contract declares paths the UI never calls, so the API has grown a capability the \
                    default console does not expose. Add it to a view, or record a deliberate exclusion here.""")
                .isEmpty();
    }

    /**
     * The UI must not reach the SPI beans directly — its only data source is the HTTP contract. A server-side
     * shortcut would create a second path to the same state that could drift from the contract.
     */
    @Test
    void the_ui_module_talks_only_to_the_api() {
        assertThat(adminJs).doesNotContain("DurableQueuesApi", "DBFencedLockApi", "EventStoreApi");
        assertThat(Arrays.stream(AdminUiController.class.getDeclaredFields()).map(f -> f.getType().getSimpleName()))
                .as("the shell controller holds only properties, the authenticated user and the contributed views")
                .containsExactlyInAnyOrder("EssentialsAdminUiProperties", "EssentialsAdminApiProperties",
                                           "EssentialsAuthenticatedUser", "ContributedAdminViews");
    }

    /** Normalises every {@code api(...)} call in the UI to the contract's path-template form. */
    private static SortedSet<String> calledPaths() {
        var paths   = new TreeSet<String>();
        var matcher = API_CALL.matcher(adminJs);
        while (matcher.find()) {
            var raw = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            paths.add(templatise(raw));
        }
        return paths;
    }

    private static String templatise(String rawPath) {
        var path = rawPath.split("\\?")[0];                         // drop the query string
        var segments = new ArrayList<String>();
        for (String segment : path.split("/", -1)) {
            // A segment carrying an interpolated value stands in for a contract path variable.
            segments.add(segment.contains("${") ? "{}" : segment);
        }
        var templated = String.join("/", segments);
        // Re-attach the contract's variable names positionally, so comparison is structural.
        for (String contractPath : contractPaths) {
            if (contractPath.replaceAll("\\{[^}]+}", "{}").equals(templated)) {
                return contractPath;
            }
        }
        return templated;
    }
}
