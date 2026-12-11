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
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.persistence.DurableWorkflowsQueries;
import dk.trustworks.essentials.components.workflows.upgrade.UpgradeSummary;
import dk.trustworks.essentials.shared.security.*;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.*;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Role enforcement end to end: the controller over a real {@link DefaultDurableWorkflowsApi}, whose
 * {@link EssentialsSecurityProvider} grants the roles in {@link #roles}, over a fake {@link DurableWorkflows} engine.
 * Nothing in the SPI is mocked, so these tests fail if the controller ever skips the SPI's role checks or the SPI
 * checks the wrong role.
 * <p>
 * The list and shadow operations reach the database-backed queries or the shadow runner once the role check passes;
 * for those, a request that the SPI rejects with {@code 400} right after the role check proves the role was accepted.
 */
class DurableWorkflowsRolesTest {
    private static final String BASE     = AdminApiPaths.DEFAULT_BASE_PATH;
    private static final String INSTANCE = BASE + "/workflows/instances/orders/w-1";
    private static final String READER   = DurableWorkflowsRoles.WORKFLOW_READER;
    private static final String WRITER   = DurableWorkflowsRoles.WORKFLOW_WRITER;
    private static final String PAYLOADS = DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER;
    private static final String SECRET   = "card 4111-1111";
    private static final String ADMIN    = EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName();

    private final Set<String> roles = new HashSet<>();
    private       MockMvc     mockMvc;

    @BeforeEach
    void setUp() {
        var securityProvider = new EssentialsSecurityProvider() {
            @Override
            public boolean isAllowed(Object principal, String requiredRole) {
                return roles.contains(requiredRole);
            }

            @Override
            public Optional<String> getPrincipalName(Object principal) {
                return Optional.of(principal.toString());
            }
        };
        var user = new EssentialsAuthenticatedUser() {
            @Override
            public Object getPrincipal() {
                return "operator";
            }

            @Override
            public boolean isAuthenticated() {
                return true;
            }

            @Override
            public void logout() {
            }
        };
        var registry = new WorkflowRegistry();
        var api = new DefaultDurableWorkflowsApi(securityProvider, fakeEngine(), new DurableWorkflowsQueries(unusedUnitOfWorkFactory(), registry), registry);
        mockMvc = MockMvcBuilders.standaloneSetup(new DurableWorkflowsController(api, new AdminApiPrincipalResolver(user)))
                                 .setControllerAdvice(new DurableWorkflowsExceptionHandler(), new AdminApiExceptionHandler())
                                 .setMessageConverters(new JacksonJsonHttpMessageConverter(JsonMapper.builder().addModule(new AdminApiJacksonModule()).build()))
                                 .addPlaceholderValue(AdminApiPaths.BASE_PATH_PROPERTY, BASE)
                                 .build();
    }

    /** Knows one running instance, orders/w-1, started with {@link #SECRET} as its input; every other read finds nothing. */
    private static DurableWorkflows fakeEngine() {
        var status = new WorkflowStatus(WorkflowType.of("orders", 1), WorkflowId.of("w-1"), 0, WorkflowInstanceStatus.RUNNING, null, 1, null, null,
                                        Instant.parse("2026-12-01T10:00:00Z"), Instant.parse("2026-12-01T10:00:00Z"), null);
        return (DurableWorkflows) Proxy.newProxyInstance(DurableWorkflows.class.getClassLoader(), new Class<?>[]{DurableWorkflows.class}, (proxy, method, args) -> {
            var known = args != null && args.length > 1 && WorkflowId.of("w-1").equals(args[1]);
            return switch (method.getName()) {
                case "status" -> known ? Optional.of(status) : Optional.empty();
                case "history" -> known ? List.of(new HistoryEvent.WorkflowStarted(WorkflowType.of("orders", 1), SECRET, Instant.parse("2026-12-01T10:00:00Z")))
                                        : List.of();
                case "cancel", "terminate" -> null;
                case "resume" -> known;
                case "upgrade" -> WorkflowType.of("orders", (Integer) args[2]);
                case "upgradeAll" -> new UpgradeSummary((WorkflowType) args[0], WorkflowType.of("orders", (Integer) args[1]), List.of(WorkflowId.of("w-1")), Map.of(), Set.of());
                default -> throw new UnsupportedOperationException(method.getName() + " is not faked");
            };
        });
    }

    @SuppressWarnings("unchecked")
    private static EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unusedUnitOfWorkFactory() {
        return (EventStoreUnitOfWorkFactory<EventStoreUnitOfWork>) Proxy.newProxyInstance(EventStoreUnitOfWorkFactory.class.getClassLoader(),
                                                                                         new Class<?>[]{EventStoreUnitOfWorkFactory.class}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException("No database in this test: " + method.getName());
                });
    }

    private ResultActions getInstance() throws Exception {
        return mockMvc.perform(get(INSTANCE));
    }

    private ResultActions listWithNegativeOffset() throws Exception {
        return mockMvc.perform(get(BASE + "/workflows/instances").param("offset", "-1"));
    }

    private ResultActions shadowWithBadMode() throws Exception {
        return mockMvc.perform(post(BASE + "/workflows/orders/shadow").contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"BOGUS\"}"));
    }

    private ResultActions cancel() throws Exception {
        return mockMvc.perform(post(INSTANCE + "/cancel").contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"test\"}"));
    }

    private ResultActions signal() throws Exception {
        return mockMvc.perform(post(INSTANCE + "/signal").contentType(MediaType.APPLICATION_JSON).content("{\"payloadType\":\"com.acme.Unknown\",\"payload\":{}}"));
    }

    private ResultActions upgrade() throws Exception {
        return mockMvc.perform(post(INSTANCE + "/upgrade").param("toVersion", "2"));
    }

    private ResultActions upgradeAll() throws Exception {
        return mockMvc.perform(post(BASE + "/workflows/types/orders/versions/1/upgrade").param("toVersion", "2"));
    }

    @Test
    void a_reader_reads_but_cannot_act() throws Exception {
        roles.add(READER);

        getInstance().andExpect(status().isOk()).andExpect(jsonPath("$.instance.workflowId").value("w-1"));
        listWithNegativeOffset().andExpect(status().isBadRequest());
        shadowWithBadMode().andExpect(status().isBadRequest());

        cancel().andExpect(status().isForbidden()).andExpect(jsonPath("$.status").value(403));
        signal().andExpect(status().isForbidden());
        upgrade().andExpect(status().isForbidden());
        upgradeAll().andExpect(status().isForbidden());
        mockMvc.perform(post(INSTANCE + "/terminate")).andExpect(status().isForbidden());
        mockMvc.perform(post(INSTANCE + "/retry")).andExpect(status().isForbidden());
        mockMvc.perform(post(INSTANCE + "/resume")).andExpect(status().isForbidden());
    }

    @Test
    void a_writer_acts_but_cannot_read() throws Exception {
        roles.add(WRITER);

        cancel().andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true));
        mockMvc.perform(post(INSTANCE + "/terminate")).andExpect(status().isOk());
        mockMvc.perform(post(INSTANCE + "/retry")).andExpect(status().isOk());
        upgrade().andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        upgradeAll().andExpect(status().isOk()).andExpect(jsonPath("$.upgraded[0]").value("w-1"));
        // Past the role check: the payload type is not a declared signal type
        signal().andExpect(status().isBadRequest());

        getInstance().andExpect(status().isForbidden());
        listWithNegativeOffset().andExpect(status().isForbidden());
        shadowWithBadMode().andExpect(status().isForbidden());
    }

    @Test
    void a_writer_acting_on_an_unknown_instance_gets_404() throws Exception {
        roles.add(WRITER);

        mockMvc.perform(post(BASE + "/workflows/instances/orders/w-404/cancel")).andExpect(status().isNotFound());
        mockMvc.perform(post(BASE + "/workflows/instances/orders/w-404/upgrade").param("toVersion", "2")).andExpect(status().isNotFound());
    }

    @Test
    void the_essentials_admin_role_reads_and_acts() throws Exception {
        roles.add(ADMIN);

        getInstance().andExpect(status().isOk());
        listWithNegativeOffset().andExpect(status().isBadRequest());
        shadowWithBadMode().andExpect(status().isBadRequest());
        cancel().andExpect(status().isOk());
        upgrade().andExpect(status().isOk());
    }

    @Test
    void a_reader_without_the_payload_role_gets_the_payload_type_but_not_the_payload() throws Exception {
        roles.add(READER);

        getInstance().andExpect(status().isOk())
                     .andExpect(jsonPath("$.timeline[0].payloadType").value(String.class.getName()))
                     .andExpect(jsonPath("$.timeline[0].payload").doesNotExist())
                     .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(SECRET))));
    }

    @Test
    void a_reader_with_the_payload_role_gets_the_payload() throws Exception {
        roles.add(READER);
        roles.add(PAYLOADS);

        getInstance().andExpect(status().isOk())
                     .andExpect(jsonPath("$.timeline[0].payloadType").value(String.class.getName()))
                     .andExpect(jsonPath("$.timeline[0].payload").value(SECRET));
    }

    @Test
    void the_payload_role_alone_reads_nothing() throws Exception {
        roles.add(PAYLOADS);

        getInstance().andExpect(status().isForbidden());
        shadowWithBadMode().andExpect(status().isForbidden());
    }

    @Test
    void the_essentials_admin_role_gets_the_payload() throws Exception {
        roles.add(ADMIN);

        getInstance().andExpect(status().isOk()).andExpect(jsonPath("$.timeline[0].payload").value(SECRET));
    }

    @Test
    void no_role_is_forbidden_everywhere() throws Exception {
        getInstance().andExpect(status().isForbidden());
        listWithNegativeOffset().andExpect(status().isForbidden());
        shadowWithBadMode().andExpect(status().isForbidden());
        cancel().andExpect(status().isForbidden());
        mockMvc.perform(get(BASE + "/workflows/running-per-version")).andExpect(status().isForbidden());
    }
}
