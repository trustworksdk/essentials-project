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
package dk.trustworks.essentials.components.adminapi.rest.workflows;

import dk.trustworks.essentials.components.adminapi.rest.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgradeRefusedException;
import dk.trustworks.essentials.shared.security.EssentialsAuthenticatedUser;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * {@link DurableWorkflowsController} over a mocked {@link DurableWorkflowsApi}: routing, parameter binding and defaults,
 * the wire shape of the DTOs, and the statuses the contract fragment declares (400, 401, 404, 409).
 */
class DurableWorkflowsControllerTest {
    private static final String BASE     = AdminApiPaths.DEFAULT_BASE_PATH;
    private static final String INSTANCE = BASE + "/workflows/instances/orders/w-1";
    private static final Instant STARTED = Instant.parse("2026-12-01T10:00:00Z");

    private final DurableWorkflowsApi api           = mock(DurableWorkflowsApi.class);
    private       boolean             authenticated = true;
    private       MockMvc             mockMvc;

    @BeforeEach
    void setUp() {
        var user = new EssentialsAuthenticatedUser() {
            @Override
            public Object getPrincipal() {
                return "test-principal";
            }

            @Override
            public boolean isAuthenticated() {
                return authenticated;
            }

            @Override
            public void logout() {
            }
        };
        var jsonMapper = JsonMapper.builder().addModule(new AdminApiJacksonModule()).build();
        mockMvc = MockMvcBuilders.standaloneSetup(new DurableWorkflowsController(api, new AdminApiPrincipalResolver(user)))
                                 .setControllerAdvice(new DurableWorkflowsExceptionHandler(), new AdminApiExceptionHandler())
                                 .setMessageConverters(new JacksonJsonHttpMessageConverter(jsonMapper))
                                 .addPlaceholderValue(AdminApiPaths.BASE_PATH_PROPERTY, BASE)
                                 .build();
    }

    private static ApiWorkflowInstance instance() {
        return new ApiWorkflowInstance("orders", 2, "w-1", 0, "WAITING_SIGNAL", "await-payment", 1, null, null, STARTED, STARTED.plusSeconds(5), "order-17");
    }

    @Test
    void lists_instances_with_filters_and_defaults() throws Exception {
        when(api.getInstances(any(), any(), any(), any(), anyLong(), anyInt()))
                .thenReturn(new ApiWorkflowInstancesPage(List.of(instance()), 1, 0, 100));

        mockMvc.perform(get(BASE + "/workflows/instances").param("type", "orders").param("version", "2")
                                                          .param("status", "RUNNING").param("status", "WAITING_SIGNAL"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.total").value(1))
               .andExpect(jsonPath("$.offset").value(0))
               .andExpect(jsonPath("$.limit").value(100))
               .andExpect(jsonPath("$.instances[0].type").value("orders"))
               .andExpect(jsonPath("$.instances[0].version").value(2))
               .andExpect(jsonPath("$.instances[0].workflowId").value("w-1"))
               .andExpect(jsonPath("$.instances[0].status").value("WAITING_SIGNAL"))
               .andExpect(jsonPath("$.instances[0].currentStep").value("await-payment"))
               .andExpect(jsonPath("$.instances[0].startedAt").value("2026-12-01T10:00:00Z"))
               .andExpect(jsonPath("$.instances[0].lastError").value(nullValue()))
               .andExpect(jsonPath("$.instances[0].businessKey").value("order-17"));

        verify(api).getInstances("test-principal", Optional.of(WorkflowName.of("orders")), Optional.of(2),
                                 Set.of(WorkflowInstanceStatus.RUNNING, WorkflowInstanceStatus.WAITING_SIGNAL), 0L, 100);
    }

    @Test
    void lists_all_instances_when_no_filter_is_given() throws Exception {
        when(api.getInstances(any(), any(), any(), any(), anyLong(), anyInt())).thenReturn(new ApiWorkflowInstancesPage(List.of(), 0, 20, 10));

        mockMvc.perform(get(BASE + "/workflows/instances").param("offset", "20").param("limit", "10"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.instances", hasSize(0)));

        verify(api).getInstances("test-principal", Optional.empty(), Optional.empty(), Set.of(), 20L, 10);
    }

    @Test
    void an_unknown_status_filter_is_a_bad_request() throws Exception {
        mockMvc.perform(get(BASE + "/workflows/instances").param("status", "SLEEPING"))
               .andExpect(status().isBadRequest())
               .andExpect(jsonPath("$.status").value(400));
        verifyNoInteractions(api);
    }

    @Test
    void returns_the_instance_detail_with_timeline_and_steps() throws Exception {
        var payload = JsonNodeFactory.instance.objectNode().put("amount", 42);
        var detail = new ApiWorkflowInstanceDetail(instance(),
                                                   List.of(new ApiTimelineEntry(0, STARTED, "fact", "WorkflowStarted", null, null, "started", "com.acme.OrderInput", payload)),
                                                   7, 0, 1,
                                                   List.of(new ApiWorkflowStep("reserve", "reserve-stock", "com.acme.Reserve", "COMPLETED", STARTED,
                                                                               List.of(new ApiStepAttempt(1, STARTED, "node-1", "COMPLETED", null, null)), "reserve-stock")),
                                                   new ApiWorkflowDeadLetters(2, "java.lang.IllegalStateException", null, true));
        when(api.getInstance("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"), 0L, 1)).thenReturn(Optional.of(detail));

        mockMvc.perform(get(INSTANCE).param("offset", "0").param("limit", "1"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.instance.workflowId").value("w-1"))
               .andExpect(jsonPath("$.timelineTotal").value(7))
               .andExpect(jsonPath("$.timelineOffset").value(0))
               .andExpect(jsonPath("$.timelineLimit").value(1))
               .andExpect(jsonPath("$.timeline[0].position").value(0))
               .andExpect(jsonPath("$.timeline[0].event").value("WorkflowStarted"))
               .andExpect(jsonPath("$.timeline[0].payload.amount").value(42))
               .andExpect(jsonPath("$.timeline[0].step").value(nullValue()))
               .andExpect(jsonPath("$.steps[0].step").value("reserve"))
               .andExpect(jsonPath("$.steps[0].state").value("COMPLETED"))
               .andExpect(jsonPath("$.steps[0].scheduledAs").value("reserve-stock"))
               .andExpect(jsonPath("$.steps[0].attempts[0].attempt").value(1))
               .andExpect(jsonPath("$.steps[0].attempts[0].worker").value("node-1"))
               .andExpect(jsonPath("$.deadLetters.count").value(2))
               .andExpect(jsonPath("$.deadLetters.lastErrorType").value("java.lang.IllegalStateException"))
               .andExpect(jsonPath("$.deadLetters.truncated").value(true));
    }

    @Test
    void an_unknown_instance_is_not_found() throws Exception {
        when(api.getInstance(any(), any(), any(), any(), anyInt())).thenReturn(Optional.empty());

        mockMvc.perform(get(INSTANCE))
               .andExpect(status().isNotFound())
               .andExpect(jsonPath("$.status").value(404))
               .andExpect(jsonPath("$.error").value("Not Found"));
        // the console sends a blank offset for the last page
        mockMvc.perform(get(INSTANCE).param("offset", "").param("limit", "200")).andExpect(status().isNotFound());

        verify(api).getInstance("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"), null, 100);
        verify(api).getInstance("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"), null, 200);
    }

    @Test
    void signals_with_the_request_body() throws Exception {
        when(api.signal(any(), any(), any(), any())).thenReturn(true);

        mockMvc.perform(post(INSTANCE + "/signal").contentType(MediaType.APPLICATION_JSON)
                                                  .content("{\"payloadType\":\"com.acme.PaymentReceived\",\"payload\":{\"amount\":42}}"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.accepted").value(true));

        var captor = ArgumentCaptor.forClass(ApiSignalRequest.class);
        verify(api).signal(eq("test-principal"), eq(WorkflowName.of("orders")), eq(WorkflowId.of("w-1")), captor.capture());
        assertThat(captor.getValue().payloadType()).isEqualTo("com.acme.PaymentReceived");
        assertThat(captor.getValue().payload().get("amount").asInt()).isEqualTo(42);
    }

    @Test
    void a_signal_to_an_unknown_instance_is_not_found() throws Exception {
        when(api.signal(any(), any(), any(), any())).thenReturn(false);

        mockMvc.perform(post(INSTANCE + "/signal").contentType(MediaType.APPLICATION_JSON).content("{\"payloadType\":\"x\",\"payload\":{}}"))
               .andExpect(status().isNotFound());
    }

    @Test
    void cancel_and_terminate_take_an_optional_reason() throws Exception {
        when(api.cancel(any(), any(), any(), any())).thenReturn(true);
        when(api.terminate(any(), any(), any(), any())).thenReturn(true);

        mockMvc.perform(post(INSTANCE + "/cancel").contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"customer asked\"}"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.accepted").value(true));
        mockMvc.perform(post(INSTANCE + "/terminate"))
               .andExpect(status().isOk());

        verify(api).cancel("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"), "customer asked");
        verify(api).terminate("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"), null);
    }

    @Test
    void retry_answers_accepted() throws Exception {
        when(api.retryNow(any(), any(), any())).thenReturn(true);

        mockMvc.perform(post(INSTANCE + "/retry")).andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true));

        verify(api).retryNow("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"));
    }

    @Test
    void retry_and_resume_answer_404_for_an_unknown_instance() throws Exception {
        when(api.retryNow(any(), any(), any())).thenReturn(false);
        when(api.resumeDiverged(any(), any(), any())).thenReturn(false);

        mockMvc.perform(post(INSTANCE + "/retry")).andExpect(status().isNotFound());
        mockMvc.perform(post(INSTANCE + "/resume")).andExpect(status().isNotFound());
    }

    @Test
    void an_illegal_argument_from_the_spi_is_a_bad_request() throws Exception {
        when(api.resumeDiverged(any(), any(), any())).thenThrow(new IllegalArgumentException("Workflow orders/w-1 is RUNNING, not DIVERGED"));

        mockMvc.perform(post(INSTANCE + "/resume"))
               .andExpect(status().isBadRequest())
               .andExpect(jsonPath("$.message").value("Workflow orders/w-1 is RUNNING, not DIVERGED"));
    }

    @Test
    void upgrades_one_instance() throws Exception {
        when(api.upgrade("test-principal", WorkflowName.of("orders"), WorkflowId.of("w-1"), 3)).thenReturn(Optional.of(new ApiUpgradeResult("orders", 3)));

        mockMvc.perform(post(INSTANCE + "/upgrade").param("toVersion", "3"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.type").value("orders"))
               .andExpect(jsonPath("$.version").value(3));
    }

    @Test
    void upgrading_an_unknown_instance_is_not_found() throws Exception {
        when(api.upgrade(any(), any(), any(), anyInt())).thenReturn(Optional.empty());

        mockMvc.perform(post(INSTANCE + "/upgrade").param("toVersion", "3")).andExpect(status().isNotFound());
    }

    @Test
    void a_refused_upgrade_is_a_conflict() throws Exception {
        when(api.upgrade(any(), any(), any(), anyInt())).thenThrow(new WorkflowUpgradeRefusedException("An activity attempt is running", true));

        mockMvc.perform(post(INSTANCE + "/upgrade").param("toVersion", "3"))
               .andExpect(status().isConflict())
               .andExpect(jsonPath("$.status").value(409))
               .andExpect(jsonPath("$.error").value("Conflict"))
               .andExpect(jsonPath("$.message").value("An activity attempt is running"));
    }

    @Test
    void an_upgrade_without_toVersion_is_a_bad_request() throws Exception {
        mockMvc.perform(post(INSTANCE + "/upgrade")).andExpect(status().isBadRequest());
        verifyNoInteractions(api);
    }

    @Test
    void upgrades_a_range_of_a_versions_instances() throws Exception {
        when(api.upgradeAll("test-principal", WorkflowType.of("orders", 2), 3, WorkflowId.of("w-0"), 20))
                .thenReturn(new ApiUpgradeAllResult("orders", 2, 3, 18, 1, 1, List.of("w-1"), Map.of("w-2", "replay diverged"), List.of("w-3"), "w-20"));

        mockMvc.perform(post(BASE + "/workflows/types/orders/versions/2/upgrade").param("toVersion", "3").param("startAfter", "w-0").param("limit", "20"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.upgradedCount").value(18))
               .andExpect(jsonPath("$.refusedCount").value(1))
               .andExpect(jsonPath("$.retryLaterCount").value(1))
               .andExpect(jsonPath("$.continueAfter").value("w-20"))
               .andExpect(jsonPath("$.fromVersion").value(2))
               .andExpect(jsonPath("$.toVersion").value(3))
               .andExpect(jsonPath("$.upgraded[0]").value("w-1"))
               .andExpect(jsonPath("$.refused.w-2").value("replay diverged"))
               .andExpect(jsonPath("$.retryLater[0]").value("w-3"));
    }

    @Test
    void checks_an_upgrade_from_the_first_instance_when_startAfter_is_blank() throws Exception {
        when(api.checkUpgradeAll("test-principal", WorkflowType.of("orders", 2), 3, null, 500))
                .thenReturn(new ApiUpgradeCheckResult("orders", 2, 3, 1, 1, 1, List.of("w-1"), Map.of("w-2", "replay diverged"), List.of("w-3"), null));

        mockMvc.perform(get(BASE + "/workflows/types/orders/versions/2/upgrade-check").param("toVersion", "3").param("startAfter", ""))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.wouldUpgradeCount").value(1))
               .andExpect(jsonPath("$.wouldRefuseCount").value(1))
               .andExpect(jsonPath("$.retryLaterCount").value(1))
               .andExpect(jsonPath("$.continueAfter").isEmpty())
               .andExpect(jsonPath("$.type").value("orders"))
               .andExpect(jsonPath("$.fromVersion").value(2))
               .andExpect(jsonPath("$.toVersion").value(3))
               .andExpect(jsonPath("$.wouldUpgrade[0]").value("w-1"))
               .andExpect(jsonPath("$.wouldRefuse.w-2").value("replay diverged"))
               .andExpect(jsonPath("$.retryLater[0]").value("w-3"));
        verify(api, never()).upgradeAll(any(), any(), anyInt(), any(), anyInt());
    }

    @Test
    void an_upgrade_check_without_a_target_version_is_a_400() throws Exception {
        mockMvc.perform(get(BASE + "/workflows/types/orders/versions/2/upgrade-check")).andExpect(status().isBadRequest());
        verifyNoInteractions(api);
    }

    @Test
    void renders_the_version_a_shadow_previewed_an_upgrade_from() throws Exception {
        when(api.shadow(any(), any(), any())).thenReturn(new ApiShadowResult("WAITING", null, null, null, List.of(), List.of(), 3, 1));

        mockMvc.perform(post(BASE + "/workflows/orders/shadow").contentType(MediaType.APPLICATION_JSON).content("""
                                                                    {"workflowId": "w-1", "version": 2}
                                                                    """))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.replayed").value(3))
               .andExpect(jsonPath("$.upgradeFromVersion").value(1));
    }

    @Test
    void counts_running_instances_per_version() throws Exception {
        when(api.countRunningPerVersion("test-principal", Optional.of(WorkflowName.of("orders"))))
                .thenReturn(List.of(new ApiRunningVersionCount("orders", 1, 4), new ApiRunningVersionCount("orders", 2, 9)));

        mockMvc.perform(get(BASE + "/workflows/running-per-version").param("type", "orders"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$", hasSize(2)))
               .andExpect(jsonPath("$[1].version").value(2))
               .andExpect(jsonPath("$[1].running").value(9));
    }

    @Test
    void lists_the_registered_upgrades_of_a_type_and_of_every_type_when_blank() throws Exception {
        var upgrade = new ApiWorkflowUpgrade("orders", 1, 2, "com.acme.OrdersV1ToV2", Map.of("submit", "submit-to-exchange"), List.of("audit"),
                                             List.of("input: com.acme.PlaceOrderV1"));
        when(api.getUpgrades("test-principal", Optional.of(WorkflowName.of("orders")))).thenReturn(List.of(upgrade));
        when(api.getUpgrades("test-principal", Optional.empty())).thenReturn(List.of(upgrade, upgrade));

        mockMvc.perform(get(BASE + "/workflows/upgrades").param("type", "orders"))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$", hasSize(1)))
               .andExpect(jsonPath("$[0].fromVersion").value(1))
               .andExpect(jsonPath("$[0].toVersion").value(2))
               .andExpect(jsonPath("$[0].upgradeClass").value("com.acme.OrdersV1ToV2"))
               .andExpect(jsonPath("$[0].renamed.submit").value("submit-to-exchange"))
               .andExpect(jsonPath("$[0].dropped[0]").value("audit"))
               .andExpect(jsonPath("$[0].payloadConversions[0]").value("input: com.acme.PlaceOrderV1"));
        mockMvc.perform(get(BASE + "/workflows/upgrades").param("type", " "))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void binds_a_shadow_request_and_renders_its_result() throws Exception {
        var result = JsonNodeFactory.instance.objectNode().put("status", "PAID");
        when(api.shadow(any(), any(), any())).thenReturn(new ApiShadowResult("COMPLETED", null, "com.acme.OrderStatus", result,
                                                                             List.of(new ApiShadowTraceEntry(STARTED, "WorkflowStarted", List.of("RunActivity reserve"))),
                                                                             List.of("com.acme.Ship"), 0, null));

        mockMvc.perform(post(BASE + "/workflows/orders/shadow").contentType(MediaType.APPLICATION_JSON).content("""
                                                                    {"version": 2,
                                                                     "input": {"orderId": "o-1"},
                                                                     "stubs": [{"requestType": "com.acme.Reserve", "resultType": "com.acme.Reserved", "result": {"ok": true}}],
                                                                     "signals": [{"after": "PT4H", "payloadType": "com.acme.PaymentReceived", "payload": {"amount": 42}}],
                                                                     "mode": "LENIENT",
                                                                     "startingAt": "2026-12-01T10:00:00Z"}
                                                                    """))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.outcome").value("COMPLETED"))
               .andExpect(jsonPath("$.reason").value(nullValue()))
               .andExpect(jsonPath("$.resultType").value("com.acme.OrderStatus"))
               .andExpect(jsonPath("$.result.status").value("PAID"))
               .andExpect(jsonPath("$.trace[0].at").value("2026-12-01T10:00:00Z"))
               .andExpect(jsonPath("$.trace[0].fact").value("WorkflowStarted"))
               .andExpect(jsonPath("$.trace[0].effects[0]").value("RunActivity reserve"))
               .andExpect(jsonPath("$.unstubbed[0]").value("com.acme.Ship"))
               .andExpect(jsonPath("$.replayed").value(0))
               .andExpect(jsonPath("$.upgradeFromVersion").value(nullValue()));

        var captor = ArgumentCaptor.forClass(ApiShadowRequest.class);
        verify(api).shadow(eq("test-principal"), eq(WorkflowName.of("orders")), captor.capture());
        var request = captor.getValue();
        assertThat(request.workflowId()).isNull();
        assertThat(request.version()).isEqualTo(2);
        assertThat(request.input().get("orderId").asString()).isEqualTo("o-1");
        assertThat(request.stubs()).singleElement().satisfies(s -> {
            assertThat(s.requestType()).isEqualTo("com.acme.Reserve");
            assertThat(s.result().get("ok").asBoolean()).isTrue();
        });
        assertThat(request.signals()).singleElement().satisfies(s -> {
            assertThat(s.after()).isEqualTo(Duration.ofHours(4));
            assertThat(s.payload().get("amount").asInt()).isEqualTo(42);
        });
        assertThat(request.mode()).isEqualTo("LENIENT");
        assertThat(request.startingAt()).isEqualTo(STARTED);
    }

    @Test
    void an_unauthenticated_caller_gets_401() throws Exception {
        authenticated = false;

        mockMvc.perform(get(INSTANCE)).andExpect(status().isUnauthorized());
        verifyNoInteractions(api);
    }
}
