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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.shared.security.EssentialsSecurityProvider;
import org.junit.jupiter.api.*;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.persistence.UpgradeFlow.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Phase 9 (A): the admin SPI ({@link DefaultDurableWorkflowsApi}) against PostgreSQL: list from the instances view,
 * an instance with its timeline, a signal sent as JSON, a read-only shadow of a live instance and an upgrade.
 */
class DurableWorkflowsApiIT extends AbstractWorkflowIT {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private DurableWorkflowsApi api;

    @BeforeEach
    void startEngine() {
        var registry = registry(V1, V2);
        startWorkflows(registry);
        api = new DefaultDurableWorkflowsApi(new EssentialsSecurityProvider.AllAccessSecurityProvider(), workflows, workflows.queries(), registry);
    }

    private WorkflowId startWaitingForGo() {
        var id = WorkflowId.of("api-" + UUID.randomUUID());
        workflows.start(V1.type(), id, new Input(id.toString(), false, true, null));
        await().atMost(Duration.ofSeconds(20)).until(() -> history(NAME, id).stream().anyMatch(ActivityCompleted.class::isInstance));
        return id;
    }

    @Test
    void lists_gets_signals_shadows_and_upgrades_an_instance() {
        var id = startWaitingForGo();

        // list: the view follows the history asynchronously
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            var page = api.getInstances("admin", Optional.of(NAME), Optional.of(1), Set.of(WorkflowInstanceStatus.WAITING_SIGNAL), 0, 10);
            assertThat(page.instances()).extracting(ApiWorkflowInstance::workflowId).contains(id.toString());
            assertThat(page.total()).isGreaterThanOrEqualTo(1);
        });
        assertThat(api.countRunningPerVersion("admin", Optional.of(NAME))).contains(new ApiRunningVersionCount(NAME.toString(), 1,
                api.getInstances("admin", Optional.of(NAME), Optional.of(1), DurableWorkflowsQueries.NOT_STOPPED, 0, 1000).total()));
        // a registered version is listed even with nothing running on it, so an upgrade target shows before it is used
        assertThat(api.countRunningPerVersion("admin", Optional.of(NAME))).extracting(ApiRunningVersionCount::version).containsExactly(1, 2);

        // get: the timeline of facts and effects, and the steps with their attempts
        var detail = api.getInstance("admin", NAME, id, null, 100).orElseThrow();
        assertThat(detail.instance().status()).isEqualTo("WAITING_SIGNAL");
        assertThat(detail.timeline()).extracting(ApiTimelineEntry::event).startsWith("WorkflowStarted", "ActivityScheduled");
        assertThat(detail.steps()).singleElement().satisfies(step -> {
            assertThat(step.step()).isEqualTo("reserve-stock");
            assertThat(step.state()).isEqualTo("COMPLETED");
        });
        assertThat(detail.timelineTotal()).isEqualTo(history(NAME, id).size());
        assertThat(api.getInstance("admin", NAME, WorkflowId.of("nobody"), null, 100)).isEmpty();
        assertThat(workflows.instanceHistory(NAME, id)).contains(new WorkflowInstanceHistory(workflows.status(NAME, id).orElseThrow(), workflows.history(NAME, id)));

        // shadow of the live instance: read-only, the Go scripted, ship stubbed
        var historyBefore = history(NAME, id).size();
        var shadow = api.shadow("admin", NAME, new ApiShadowRequest(id.toString(), null, null, null,
                                                                    List.of(new ApiShadowStub(Ship.class.getName(), String.class.getName(), JSON.textNode("shipped"), null)),
                                                                    List.of(new ApiShadowSignal(Duration.ofMinutes(5), Go.class.getName(), JSON.objectNode().put("by", "shadow"))),
                                                                    "STRICT", null));
        assertThat(shadow.outcome()).isEqualTo("COMPLETED");
        assertThat(shadow.result().asString()).isEqualTo("done");
        assertThat(shadow.replayed()).isEqualTo(2);
        // the pre-deploy check under version 2, which renames the reserve step: the shadow previews the registered
        // upgrade from version 1, so the renamed step replays as it will after the upgrade below (G152)
        var preview = api.shadow("admin", NAME, new ApiShadowRequest(id.toString(), 2, null, null, null, null, "LENIENT", null));
        assertThat(preview.outcome()).as(preview.toString()).isEqualTo("WAITING");
        assertThat(preview.upgradeFromVersion()).isEqualTo(1);
        var check = api.checkUpgradeAll("admin", WorkflowType.of(NAME.toString(), 1), 2, null, 500);
        assertThat(check.wouldUpgrade()).contains(id.toString());
        assertThat(history(NAME, id)).hasSize(historyBefore);

        // upgrade to version 2, then signal Go as JSON
        assertThat(api.upgrade("admin", NAME, id, 2)).contains(new ApiUpgradeResult(NAME.toString(), 2));
        assertThat(api.signal("admin", NAME, id, new ApiSignalRequest(Go.class.getName(), JSON.objectNode().put("by", "ops")))).isTrue();
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(history(NAME, id)).filteredOn(SignalReceived.class::isInstance).singleElement()
                                     .satisfies(e -> assertThat(((SignalReceived) e).signal()).isEqualTo(new Go("ops")));
        assertThat(api.signal("admin", NAME, WorkflowId.of("nobody"), new ApiSignalRequest(Go.class.getName(), JSON.objectNode().put("by", "ops")))).isFalse();
    }

    @Test
    void upgrades_every_instance_of_a_version() {
        var first = startWaitingForGo();
        var second = startWaitingForGo();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(api.getInstances("admin", Optional.of(NAME), Optional.of(1), Set.of(), 0, 100).instances())
                        .extracting(ApiWorkflowInstance::workflowId).contains(first.toString(), second.toString()));

        var result = api.upgradeAll("admin", V1.type(), 2, null, 500);

        assertThat(result.upgraded()).contains(first.toString(), second.toString());
        assertThat(result.refused()).isEmpty();
        assertThat(workflows.status(NAME, first).orElseThrow().type()).isEqualTo(V2.type());
    }
}
