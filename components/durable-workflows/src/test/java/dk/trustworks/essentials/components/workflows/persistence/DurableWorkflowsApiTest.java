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

import ch.qos.logback.classic.*;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonValue;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.api.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.shared.security.*;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.JsonNodeFactory;

import dk.trustworks.essentials.components.workflows.shadow.*;
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.lang.reflect.Proxy;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link DefaultDurableWorkflowsApi} without a database: roles, the payload-type allow-list, the shadow request
 * mapping and the readable history. The engine is a recording fake; the instances view is never reached.
 */
class DurableWorkflowsApiTest {
    private static final WorkflowName NAME  = UpgradeFlow.NAME;
    private static final WorkflowId   KNOWN = WorkflowId.of("known");
    private static final Instant      T0    = Instant.parse("2026-12-11T10:00:00Z");
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final Set<String>        granted = new HashSet<>();
    private final List<String>       calls   = new ArrayList<>();
    private       WorkflowInstanceStatus status = WorkflowInstanceStatus.WAITING_SIGNAL;
    private       List<HistoryEvent>  history = history();
    /** null: reading them fails */
    private       WorkflowDeadLetters deadLetters = new WorkflowDeadLetters(0, null, false);
    private       DurableWorkflowsApi api;
    private       EssentialsSecurityProvider security;
    private       DurableWorkflows engine;
    private       EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> noDatabase;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        var registry = UpgradeFlow.registry(UpgradeFlow.V1, UpgradeFlow.V2);
        security = new EssentialsSecurityProvider() {
            @Override
            public boolean isAllowed(Object principal, String requiredRole) {
                return granted.contains(requiredRole);
            }

            @Override
            public Optional<String> getPrincipalName(Object principal) {
                return Optional.of("p");
            }
        };
        noDatabase = (EventStoreUnitOfWorkFactory<EventStoreUnitOfWork>) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{EventStoreUnitOfWorkFactory.class}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException("no database in this test");
                });
        engine = (DurableWorkflows) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DurableWorkflows.class}, (proxy, method, args) -> {
            calls.add(method.getName());
            return switch (method.getName()) {
                case "status" -> KNOWN.equals(args[1]) ? Optional.of(knownStatus()) : Optional.empty();
                case "instanceHistory" -> KNOWN.equals(args[1]) ? Optional.of(new WorkflowInstanceHistory(knownStatus(), history)) : Optional.empty();
                case "resume" -> true;
                case "deadLetters" -> {
                    if (deadLetters == null) {
                        throw new IllegalStateException("a stored payload does not deserialize");
                    }
                    yield deadLetters;
                }
                case "upgrade" -> WorkflowType.of(NAME.toString(), (Integer) args[2]);
                case "shadowUpgrade" -> ShadowRun.fromHistory(UpgradeFlow.V2, KNOWN, 0, history()).upgrade(UpgradeFlow.V1_TO_V2);
                case "shadow" -> args.length == 3 && args[2] instanceof Integer ? ShadowRun.fromHistory(UpgradeFlow.V2, KNOWN, 0, history())
                                                                                 : ShadowRun.fromHistory(UpgradeFlow.V1, KNOWN, 0, history());
                // wouldUpgradeCount is the limit the engine was called with, and continueAfter the startAfter
                case "checkUpgradeAll" -> new UpgradeCheck((WorkflowType) args[0], WorkflowType.of(NAME.toString(), (Integer) args[1]), (Integer) args[3], 1, 1, List.of(KNOWN),
                                                           Map.of(WorkflowId.of("legacy"), "replay diverged"), Set.of(WorkflowId.of("busy")), (WorkflowId) args[2]);
                case "upgradeAll" -> new UpgradeSummary((WorkflowType) args[0], WorkflowType.of(NAME.toString(), (Integer) args[1]), (Integer) args[3], 1, 1, List.of(KNOWN),
                                                        Map.of(WorkflowId.of("legacy"), "replay diverged"), Set.of(WorkflowId.of("busy")), (WorkflowId) args[2]);
                case "signal", "cancel", "terminate" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            };
        });
        api = new DefaultDurableWorkflowsApi(security, engine, new DurableWorkflowsQueries(noDatabase, registry), registry);
    }

    private WorkflowStatus knownStatus() {
        return new WorkflowStatus(UpgradeFlow.V1.type(), KNOWN, 0, status, null, 0, null, null, T0, T0, null);
    }

    private static List<HistoryEvent> history() {
        var input = new UpgradeFlow.Input("n", false, true, null);
        var failure = new Failure("java.lang.RuntimeException", "boom", false);
        return List.of(new WorkflowStarted(UpgradeFlow.V1.type(), input, T0, null),
                       new ActivityScheduled(StepId.of("reserve-stock"), "Upgrade.Reserve", new UpgradeFlow.Reserve("n", "reserve:"), ActivityOptions.defaults(), T0),
                       new ActivityAttemptFailed(StepId.of("reserve-stock"), 1, failure, T0.plusSeconds(1), T0),
                       new ActivityCompleted(StepId.of("reserve-stock"), "reserved:n", T0.plusSeconds(2)));
    }

    private static ApiSignalRequest go() {
        return new ApiSignalRequest(UpgradeFlow.Go.class.getName(), JSON.objectNode().put("by", "ops"));
    }

    // ------------------------------------------------------------------------------------------------ roles

    @Test
    void a_reader_reads_and_shadows_but_changes_nothing() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);

        assertThat(api.getInstance("p", NAME, KNOWN, null, 100)).isPresent();
        assertThat(api.shadow("p", NAME, shadowFromInput(List.of(), "LENIENT")).outcome()).isNotNull();
        assertThatThrownBy(() -> api.signal("p", NAME, KNOWN, go())).isInstanceOf(EssentialsSecurityException.class)
                                                                   .hasMessageContaining(DurableWorkflowsRoles.WORKFLOW_WRITER);
        assertThatThrownBy(() -> api.cancel("p", NAME, KNOWN, "x")).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.terminate("p", NAME, KNOWN, "x")).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.retryNow("p", NAME, KNOWN)).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.resumeDiverged("p", NAME, KNOWN)).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.upgrade("p", NAME, KNOWN, 2)).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.upgradeAll("p", UpgradeFlow.V1.type(), 2, null, 500)).isInstanceOf(EssentialsSecurityException.class);
        assertThat(calls).doesNotContain("signal", "cancel", "terminate", "resume", "upgrade", "upgradeAll");
    }

    @Test
    void a_writer_changes_but_does_not_read() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_WRITER);

        assertThat(api.signal("p", NAME, KNOWN, go())).isTrue();
        assertThat(api.cancel("p", NAME, KNOWN, "x")).isTrue();
        assertThat(api.upgrade("p", NAME, KNOWN, 2)).contains(new ApiUpgradeResult(NAME.toString(), 2));
        assertThatThrownBy(() -> api.getInstance("p", NAME, KNOWN, null, 100)).isInstanceOf(EssentialsSecurityException.class)
                                                                  .hasMessageContaining(DurableWorkflowsRoles.WORKFLOW_READER);
        assertThatThrownBy(() -> api.shadow("p", NAME, shadowFromInput(List.of(), "LENIENT"))).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.countRunningPerVersion("p", Optional.empty())).isInstanceOf(EssentialsSecurityException.class);
    }

    @Test
    void essentials_admin_may_do_both() {
        granted.add(EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName());

        assertThat(api.getInstance("p", NAME, KNOWN, null, 100)).isPresent();
        assertThat(api.terminate("p", NAME, KNOWN, "x")).isTrue();
    }

    @Test
    void nobody_without_a_role_gets_anything() {
        assertThatThrownBy(() -> api.getInstance("p", NAME, KNOWN, null, 100)).isInstanceOf(EssentialsSecurityException.class);
        assertThatThrownBy(() -> api.signal("p", NAME, KNOWN, go())).isInstanceOf(EssentialsSecurityException.class);
    }

    // ------------------------------------------------------------------------------------------------ payload types

    @Test
    void a_signal_is_read_only_as_a_listed_signal_type() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_WRITER);

        assertThat(api.signal("p", NAME, KNOWN, go())).isTrue();
        // a class that exists, but no definition lists it: never loaded or instantiated
        assertThatThrownBy(() -> api.signal("p", NAME, KNOWN, new ApiSignalRequest("java.lang.ProcessBuilder", JSON.objectNode())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a signal type of workflow type 'UpgradeFlow'")
                .hasMessageContaining(UpgradeFlow.Go.class.getName());
        // an activity request type is not a signal
        assertThatThrownBy(() -> api.signal("p", NAME, KNOWN, new ApiSignalRequest(UpgradeFlow.Reserve.class.getName(), JSON.objectNode())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> api.signal("p", NAME, KNOWN, new ApiSignalRequest(null, JSON.objectNode()))).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls.stream().filter("signal"::equals)).hasSize(1);
    }

    @Test
    void stub_types_must_be_registered_activity_request_and_result_types() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var unknownRequest = new ApiShadowStub("java.lang.Thread", String.class.getName(), JSON.textNode("x"), null);
        var unknownResult  = new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), "java.net.URL", JSON.textNode("http://x"), null);

        assertThatThrownBy(() -> api.shadow("p", NAME, shadowFromInput(List.of(unknownRequest), "STRICT")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is not a request type of a registered activity");
        assertThatThrownBy(() -> api.shadow("p", NAME, shadowFromInput(List.of(unknownResult), "STRICT")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is not a result type of a registered activity");
    }

    @Test
    void payload_types_resolve_from_the_registry() {
        var types = new WorkflowPayloadTypes(UpgradeFlow.registry(UpgradeFlow.V1), Set.of());

        assertThat(types.requestType(UpgradeFlow.Reserve.class.getName())).isEqualTo(UpgradeFlow.Reserve.class);
        assertThat(types.resultType(String.class.getName())).isEqualTo(String.class);
        assertThat(types.signalType(NAME, UpgradeFlow.Go.class.getName())).isEqualTo(UpgradeFlow.Go.class);
        assertThat(WorkflowPayloadTypes.inputType(UpgradeFlow.V1)).contains(UpgradeFlow.Input.class);
        assertThatThrownBy(() -> types.signalType(WorkflowName.of("Other"), UpgradeFlow.Go.class.getName())).isInstanceOf(IllegalArgumentException.class);
        assertThat(new WorkflowPayloadTypes(UpgradeFlow.registry(UpgradeFlow.V1), Set.of(Integer.class)).signalType(WorkflowName.of("Other"), Integer.class.getName()))
                .isEqualTo(Integer.class);
    }

    // ------------------------------------------------------------------------------------------------ upgrade previews

    @Test
    void a_live_shadow_under_a_version_with_a_registered_upgrade_previews_that_upgrade() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var preview = api.shadow("p", NAME, new ApiShadowRequest(KNOWN.toString(), 2, null, null, null, null, "LENIENT", null));
        assertThat(calls).contains("shadowUpgrade").doesNotContain("shadow");
        assertThat(preview.upgradeFromVersion()).isEqualTo(1);
        assertThat(preview.outcome()).as(preview.toString()).isNotEqualTo("DIVERGED");

        calls.clear();
        var byClass = api.shadow("p", NAME, new ApiShadowRequest(KNOWN.toString(), null, UpgradeFlow.V2.getClass().getName(), null, null, null, "LENIENT", null));
        assertThat(calls).contains("shadowUpgrade");
        assertThat(byClass.upgradeFromVersion()).isEqualTo(1);
    }

    @Test
    void a_live_shadow_under_its_own_version_previews_no_upgrade() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var same = api.shadow("p", NAME, new ApiShadowRequest(KNOWN.toString(), 1, null, null, null, null, "LENIENT", null));
        assertThat(calls).doesNotContain("shadowUpgrade");
        assertThat(same.upgradeFromVersion()).isNull();
        var current = api.shadow("p", NAME, new ApiShadowRequest(KNOWN.toString(), null, null, null, null, null, "LENIENT", null));
        assertThat(calls).doesNotContain("shadowUpgrade");
        assertThat(current.upgradeFromVersion()).isNull();
    }

    @Test
    void a_reader_checks_an_upgrade_of_every_running_instance() {
        assertThatThrownBy(() -> api.checkUpgradeAll("p", UpgradeFlow.V1.type(), 2, null, 500)).isInstanceOf(EssentialsSecurityException.class);
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var check = api.checkUpgradeAll("p", UpgradeFlow.V1.type(), 2, null, 500);
        assertThat(check).isEqualTo(new ApiUpgradeCheckResult(NAME.toString(), 1, 2, 500, 1, 1, List.of("known"), Map.of("legacy", "replay diverged"), List.of("busy"), null));
        assertThat(calls).containsExactly("checkUpgradeAll");
    }

    @Test
    void an_upgrade_and_its_check_pass_the_range_on_and_bound_its_size() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        granted.add(DurableWorkflowsRoles.WORKFLOW_WRITER);

        var check = api.checkUpgradeAll("p", UpgradeFlow.V1.type(), 2, KNOWN, Integer.MAX_VALUE);
        var result = api.upgradeAll("p", UpgradeFlow.V1.type(), 2, KNOWN, Integer.MAX_VALUE);

        assertThat(check.wouldUpgradeCount()).isEqualTo(DefaultDurableWorkflowsApi.MAX_PAGE_SIZE);
        assertThat(check.continueAfter()).isEqualTo("known");
        assertThat(result).isEqualTo(new ApiUpgradeAllResult(NAME.toString(), 1, 2, DefaultDurableWorkflowsApi.MAX_PAGE_SIZE, 1, 1, List.of("known"),
                                                             Map.of("legacy", "replay diverged"), List.of("busy"), "known"));
        calls.clear();
        assertThatThrownBy(() -> api.checkUpgradeAll("p", UpgradeFlow.V1.type(), 2, null, 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("limit");
        assertThatThrownBy(() -> api.upgradeAll("p", UpgradeFlow.V1.type(), 2, null, 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("limit");
        assertThat(calls).isEmpty();
    }

    @Test
    void a_reader_lists_the_registered_upgrades_with_their_step_renames_drops_and_payload_conversions() {
        var registry = UpgradeFlow.registry(UpgradeFlow.V1, UpgradeFlow.V2, UpgradeFlow.V3_NO_STOCK);
        var v2ToV3 = new WorkflowUpgrade() {
            @Override
            public WorkflowType from() {
                return UpgradeFlow.V2.type();
            }

            @Override
            public WorkflowType to() {
                return UpgradeFlow.V3_NO_STOCK.type();
            }

            @Override
            public StepIdMap stepIds() {
                return StepIdMap.builder().drop("reserve").drop("deadline-v2").build();
            }

            @Override
            public PayloadConversion payloads() {
                return PayloadConversion.builder()
                                        .input(UpgradeFlow.Input.class, in -> in)
                                        .result("ship", String.class, r -> r)
                                        .request(UpgradeFlow.Reserve.class, r -> r)
                                        .build();
            }
        };
        registry.registerUpgrade(v2ToV3);
        var upgrades = new DefaultDurableWorkflowsApi(security, engine, new DurableWorkflowsQueries(noDatabase, registry), registry);
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);

        var all = upgrades.getUpgrades("p", Optional.empty());

        assertThat(all).extracting(ApiWorkflowUpgrade::fromVersion, ApiWorkflowUpgrade::toVersion).containsExactly(tuple(1, 2), tuple(1, 3), tuple(2, 3));
        assertThat(all.get(0)).isEqualTo(new ApiWorkflowUpgrade(NAME.toString(), 1, 2, UpgradeFlow.V1_TO_V2.getClass().getName(),
                                                                Map.of("deadline", "deadline-v2", "reserve-stock", "reserve"), List.of(), List.of()));
        assertThat(all.get(0).renamed().keySet()).containsExactly("deadline", "reserve-stock");
        assertThat(all.get(1).dropped()).containsExactly("reserve-stock");
        assertThat(all.get(2).upgradeClass()).isEqualTo(v2ToV3.getClass().getName());
        assertThat(all.get(2).dropped()).containsExactly("deadline-v2", "reserve");
        assertThat(all.get(2).payloadConversions()).containsExactly("input: " + UpgradeFlow.Input.class.getName(),
                                                                    "result of step ship: java.lang.String",
                                                                    "request of every step: " + UpgradeFlow.Reserve.class.getName());
        assertThat(upgrades.getUpgrades("p", Optional.of(NAME))).isEqualTo(all);
        assertThat(upgrades.getUpgrades("p", Optional.of(WorkflowName.of("Other")))).isEmpty();
        assertThat(calls).isEmpty();
    }

    @Test
    void listing_the_upgrades_needs_the_reader_role() {
        assertThatThrownBy(() -> api.getUpgrades("p", Optional.empty())).isInstanceOf(EssentialsSecurityException.class);
        granted.add(DurableWorkflowsRoles.WORKFLOW_WRITER);
        assertThatThrownBy(() -> api.getUpgrades("p", Optional.empty())).isInstanceOf(EssentialsSecurityException.class)
                                                                         .hasMessageContaining(DurableWorkflowsRoles.WORKFLOW_READER);
    }

    // ------------------------------------------------------------------------------------------------ shadow mapping

    private static ApiShadowRequest shadowFromInput(List<ApiShadowStub> stubs, String mode) {
        var input = JSON.objectNode().put("name", "n").put("external", false).put("waitForGo", true);
        return new ApiShadowRequest(null, 1, null, input, stubs, List.of(), mode, null);
    }

    @Test
    void a_shadow_from_input_maps_stubs_signals_and_mode() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);
        var reserve = new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), String.class.getName(), JSON.textNode("reserved"), null);
        var ship    = new ApiShadowStub(UpgradeFlow.Ship.class.getName(), String.class.getName(), JSON.textNode("shipped"), null);
        var signal  = new ApiShadowSignal(Duration.ofHours(4), UpgradeFlow.Go.class.getName(), JSON.objectNode().put("by", "ops"));
        var input   = JSON.objectNode().put("name", "n").put("external", false).put("waitForGo", true);

        var result = api.shadow("p", NAME, new ApiShadowRequest(null, 1, null, input, List.of(reserve, ship), List.of(signal), null, null));

        assertThat(result.outcome()).isEqualTo("COMPLETED");
        assertThat(result.result().asString()).isEqualTo("done");
        assertThat(result.unstubbed()).isEmpty();
        assertThat(result.replayed()).isZero();
        assertThat(result.trace()).hasSize(4);
        assertThat(result.trace().get(2).fact()).contains("Go");
        assertThat(result.trace().get(2).at()).isEqualTo(result.trace().get(0).at().plus(Duration.ofHours(4)));
        assertThat(calls).doesNotContain("signal", "start");
    }

    @Test
    void a_lenient_shadow_lists_unstubbed_steps_and_a_strict_one_fails_on_them() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);

        var lenient = api.shadow("p", NAME, shadowFromInput(List.of(), "lenient"));
        assertThat(lenient.unstubbed()).containsExactly("reserve-stock");

        assertThatThrownBy(() -> api.shadow("p", NAME, shadowFromInput(List.of(), "STRICT"))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> api.shadow("p", NAME, shadowFromInput(List.of(), "SOMETIMES"))).isInstanceOf(IllegalArgumentException.class)
                                                                                               .hasMessageContaining("STRICT or LENIENT");
    }

    @Test
    void a_stub_failure_fails_the_step() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var failing = new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), null, null, "out of stock");

        var result = api.shadow("p", NAME, shadowFromInput(List.of(failing), "STRICT"));

        assertThat(result.outcome()).isEqualTo("FAILED");
        assertThat(result.reason()).contains("out of stock");
    }

    @Test
    void a_stub_failure_without_an_exception_type_keeps_the_stub_failure_type() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var api = failureTypeApi();

        var result = api.shadow("p", FailureTypeFlow.NAME, failureTypeShadow(new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), null, null, "out of stock")));

        assertThat(result.outcome()).isEqualTo("FAILED");
        assertThat(result.reason()).isEqualTo("failed as " + DefaultDurableWorkflowsApi.ShadowStubFailure.class.getName() + ": out of stock");
    }

    @Test
    void a_stub_failure_names_an_exception_type_a_definition_branches_on() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);
        var api = failureTypeApi();

        // no such class anywhere: the name is only written into Failure.exceptionType
        var outOfStock = api.shadow("p", FailureTypeFlow.NAME, failureTypeShadow(
                new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), null, null, "out of stock", FailureTypeFlow.OUT_OF_STOCK)));
        assertThat(outOfStock.outcome()).isEqualTo("COMPLETED");
        assertThat(outOfStock.result().asString()).isEqualTo("backordered");
        assertThat(outOfStock.trace().get(1).fact()).contains(FailureTypeFlow.OUT_OF_STOCK);

        var other = api.shadow("p", FailureTypeFlow.NAME, failureTypeShadow(
                new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), null, null, "no route", "com.acme.NetworkException")));
        assertThat(other.outcome()).isEqualTo("FAILED");
        assertThat(other.reason()).isEqualTo("failed as com.acme.NetworkException: no route");
    }

    @Test
    void a_stub_exception_type_needs_a_failure_and_a_name() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var api = failureTypeApi();

        assertThatThrownBy(() -> api.shadow("p", FailureTypeFlow.NAME, failureTypeShadow(
                new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), String.class.getName(), JSON.textNode("ok"), null, FailureTypeFlow.OUT_OF_STOCK))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exceptionType");
        assertThatThrownBy(() -> api.shadow("p", FailureTypeFlow.NAME, failureTypeShadow(
                new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), null, null, "out of stock", " "))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("exceptionType");
        assertThatThrownBy(() -> new StubFailure(" ", "x")).isInstanceOf(IllegalArgumentException.class);
    }

    /** Branches on the failure's exception type: an out-of-stock failure completes as backordered, any other fails */
    static final class FailureTypeFlow implements WorkflowDefinition<FailureTypeFlow.Order, FailureTypeFlow.Order> {
        static final WorkflowName NAME         = WorkflowName.of("FailureTypeFlow");
        static final String       OUT_OF_STOCK = "com.acme.OutOfStockException";

        record Order(String name) {
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of(NAME.toString(), 1);
        }

        @Override
        public Order initialState(Order input) {
            return input;
        }

        @Override
        public Order evolve(Order state, Fact fact, Instant at) {
            return state;
        }

        @Override
        public List<Effect> decide(Order order, Fact fact, Instant at) {
            return switch (fact) {
                case Fact.Started _ -> List.of(Effects.schedule("reserve", new UpgradeFlow.Reserve(order.name(), "reserve:")));
                case Fact.ActivityCompleted _ -> List.of(Effects.complete("reserved"));
                case Fact.ActivityFailed(var step, var failure) when OUT_OF_STOCK.equals(failure.exceptionType()) -> List.of(Effects.complete("backordered"));
                case Fact.ActivityFailed(var step, var failure) -> List.of(Effects.fail("failed as " + failure.exceptionType() + ": " + failure.message()));
                default -> List.of();
            };
        }
    }

    private DurableWorkflowsApi failureTypeApi() {
        var registry = UpgradeFlow.activities(new WorkflowRegistry()).register(new FailureTypeFlow());
        return new DefaultDurableWorkflowsApi(security, engine, new DurableWorkflowsQueries(noDatabase, registry), registry);
    }

    private static ApiShadowRequest failureTypeShadow(ApiShadowStub stub) {
        return new ApiShadowRequest(null, null, null, JSON.objectNode().put("name", "n"), List.of(stub), List.of(), "STRICT", null);
    }

    @Test
    void a_shadow_request_is_checked_before_it_runs() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var input = JSON.objectNode().put("name", "n");

        assertThatThrownBy(() -> api.shadow("p", NAME, new ApiShadowRequest("known", null, null, input, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("takes no input");
        assertThatThrownBy(() -> api.shadow("p", NAME, new ApiShadowRequest(null, null, null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("needs an input");
        assertThatThrownBy(() -> api.shadow("p", NAME, new ApiShadowRequest(null, 1, "x.Y", input, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not both");
        assertThatThrownBy(() -> api.shadow("p", NAME, new ApiShadowRequest(null, null, "java.lang.Runtime", input, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is not a registered definition");
        assertThatThrownBy(() -> api.shadow("p", NAME, new ApiShadowRequest(null, 9, null, input, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("version 9 is not registered");
        assertThatThrownBy(() -> api.shadow("p", NAME, new ApiShadowRequest(null, null, null, input, null, null, null, Instant.parse("2026-12-01T10:00:00Z"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("startingAt applies to a shadow of a live instance only");
    }

    // ------------------------------------------------------------------------------------------------ the history

    @Test
    void an_instance_comes_with_a_readable_timeline_and_its_attempts() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);

        var detail = api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow();

        assertThat(detail.instance().status()).isEqualTo("WAITING_SIGNAL");
        assertThat(detail.timeline()).extracting(ApiTimelineEntry::kind).containsExactly("FACT", "EFFECT", "ENGINE", "FACT");
        assertThat(detail.timeline().get(1).payloadType()).isEqualTo(UpgradeFlow.Reserve.class.getName());
        assertThat(detail.timeline().get(1).payload().get("prefix").asString()).isEqualTo("reserve:");
        assertThat(detail.steps()).singleElement().satisfies(step -> {
            assertThat(step.state()).isEqualTo("COMPLETED");
            assertThat(step.attempts()).extracting(ApiStepAttempt::outcome).containsExactly("FAILED", "COMPLETED");
            assertThat(step.attempts().getFirst().error()).isEqualTo("boom");
        });
        assertThat(api.getInstance("p", NAME, WorkflowId.of("unknown"), null, 100)).isEmpty();
    }

    /** A payload that counts how often it is written as JSON */
    private record CountedPayload(AtomicInteger written) {
        @JsonValue
        String json() {
            return "payload-" + written.incrementAndGet();
        }
    }

    @Test
    void a_reader_without_the_payload_role_costs_no_payload_serialization() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var written = new AtomicInteger();
        history = List.of(new SignalReceived(new CountedPayload(written), T0), new SignalReceived(new CountedPayload(written), T0));

        assertThat(api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow().timeline()).extracting(ApiTimelineEntry::payloadType)
                                                                              .containsOnly(CountedPayload.class.getName());
        assertThat(written).hasValue(0);
    }

    @Test
    void a_payload_reader_costs_only_the_payloads_of_the_page() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);
        var written = new AtomicInteger();
        history = Collections.nCopies(10, new SignalReceived(new CountedPayload(written), T0));

        assertThat(api.getInstance("p", NAME, KNOWN, 4L, 3).orElseThrow().timeline()).extracting(entry -> entry.payload().asString())
                                                                                      .containsExactly("payload-1", "payload-2", "payload-3");
        assertThat(written).hasValue(3);
        assertThat(calls).as("the history is read once").containsExactly("instanceHistory", "deadLetters");
    }

    @Test
    void the_timeline_is_paged_and_the_steps_cover_the_whole_history() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);

        assertPage(0L, 3, 0, 0, 1, 2);
        assertPage(3L, 3, 3, 3);
        assertPage(1L, 2, 1, 1, 2);
        assertPage(4L, 3, 4);
        assertPage(Long.MAX_VALUE, 3, Long.MAX_VALUE);
        // no offset: the newest entries
        assertPage(null, 3, 1, 1, 2, 3);
        assertPage(null, 4, 0, 0, 1, 2, 3);
        assertPage(null, 100, 0, 0, 1, 2, 3);

        var last = api.getInstance("p", NAME, KNOWN, 3L, 1).orElseThrow();
        assertThat(last.steps()).singleElement().satisfies(step -> assertThat(step.attempts()).extracting(ApiStepAttempt::outcome).containsExactly("FAILED", "COMPLETED"));
    }

    private void assertPage(Long offset, int limit, long expectedOffset, Integer... positions) {
        var detail = api.getInstance("p", NAME, KNOWN, offset, limit).orElseThrow();
        assertThat(detail.timeline()).as("offset %s, limit %s", offset, limit).extracting(ApiTimelineEntry::position).containsExactly(positions);
        assertThat(detail.timelineTotal()).isEqualTo(4);
        assertThat(detail.timelineOffset()).isEqualTo(expectedOffset);
        assertThat(detail.timelineLimit()).isEqualTo(limit);
    }

    @Test
    void a_timeline_page_is_clamped_and_a_range_out_of_bounds_is_refused() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        history = Collections.nCopies(DefaultDurableWorkflowsApi.MAX_PAGE_SIZE + 1, new SignalReceived("go", T0));

        var detail = api.getInstance("p", NAME, KNOWN, 0L, Integer.MAX_VALUE).orElseThrow();
        assertThat(detail.timeline()).hasSize(DefaultDurableWorkflowsApi.MAX_PAGE_SIZE);
        assertThat(detail.timelineLimit()).isEqualTo(DefaultDurableWorkflowsApi.MAX_PAGE_SIZE);
        assertThat(detail.timelineTotal()).isEqualTo(DefaultDurableWorkflowsApi.MAX_PAGE_SIZE + 1);

        assertThatThrownBy(() -> api.getInstance("p", NAME, KNOWN, -1L, 100)).isInstanceOf(IllegalArgumentException.class).hasMessage("offset must be >= 0");
        assertThatThrownBy(() -> api.getInstance("p", NAME, KNOWN, null, 0)).isInstanceOf(IllegalArgumentException.class).hasMessage("limit must be >= 1");
    }

    // ------------------------------------------------------------------------------------------------ payload redaction

    @Test
    void a_reader_without_the_payload_role_gets_payload_types_but_no_payloads() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);

        var detail = api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow();
        assertThat(detail.timeline()).extracting(ApiTimelineEntry::payload).containsOnlyNulls();
        assertThat(detail.timeline()).extracting(ApiTimelineEntry::payloadType)
                                     .containsExactly(UpgradeFlow.Input.class.getName(), UpgradeFlow.Reserve.class.getName(), null, String.class.getName());
        assertThat(detail.timeline()).extracting(ApiTimelineEntry::summary).noneMatch(summary -> summary.contains("reserve:") || summary.contains("reserved:n"));
        assertThat(detail.steps()).singleElement().satisfies(step -> assertThat(step.requestType()).isEqualTo(UpgradeFlow.Reserve.class.getName()));

        var shadow = api.shadow("p", NAME, shadowWithPayloads());
        assertThat(shadow.outcome()).isEqualTo("COMPLETED");
        assertThat(shadow.result()).isNull();
        assertThat(shadow.resultType()).isEqualTo(String.class.getName());
        var lines = shadowLines(shadow);
        assertThat(lines).noneMatch(line -> line.contains("reserve:") || line.contains("by=ops") || line.contains("shipped") || line.contains("done"));
        assertThat(lines).anyMatch(line -> line.contains("<redacted " + UpgradeFlow.Input.class.getName() + ">"))
                         .anyMatch(line -> line.contains("<redacted " + UpgradeFlow.Reserve.class.getName() + ">"))
                         .anyMatch(line -> line.contains("<redacted " + UpgradeFlow.Go.class.getName() + ">"))
                         .anyMatch(line -> line.contains("Complete[result=<redacted java.lang.String>]"));
    }

    @Test
    void the_summary_of_an_ignored_fact_shows_its_payload_to_a_payload_reader_only() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        history = List.of(new FactIgnored(new Fact.ActivityCompleted(StepId.of("ship"), "secret-result"), "instance is COMPLETED", T0),
                          new FactIgnored(new Fact.SignalReceived(new UpgradeFlow.Go("secret-signal")), "instance is COMPLETED", T0));

        assertThat(api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow().timeline())
                .extracting(ApiTimelineEntry::summary)
                .containsExactly("ignored ActivityCompleted[step=ship, result=<redacted java.lang.String>]: instance is COMPLETED",
                                 "ignored SignalReceived[signal=<redacted " + UpgradeFlow.Go.class.getName() + ">]: instance is COMPLETED");

        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);
        var summaries = api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow().timeline().stream().map(ApiTimelineEntry::summary).toList();
        assertThat(summaries.get(0)).contains("secret-result");
        assertThat(summaries.get(1)).contains("secret-signal");
    }

    @Test
    void a_payload_reader_gets_the_payloads() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);

        var detail = api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow();
        assertThat(detail.timeline().get(0).payload().get("name").asString()).isEqualTo("n");
        assertThat(detail.timeline().get(1).payload().get("prefix").asString()).isEqualTo("reserve:");
        assertThat(detail.timeline().get(3).payload().asString()).isEqualTo("reserved:n");

        var shadow = api.shadow("p", NAME, shadowWithPayloads());
        assertThat(shadow.result().asString()).isEqualTo("done");
        var lines = shadowLines(shadow);
        assertThat(lines).noneMatch(line -> line.contains("<redacted"));
        assertThat(lines).anyMatch(line -> line.contains("reserve:")).anyMatch(line -> line.contains("by=ops"));
    }

    @Test
    void the_error_text_of_a_dead_letter_goes_to_a_payload_reader_only_and_its_exception_type_to_every_reader() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        var trace = "java.lang.IllegalStateException: card 4111\n\tat com.acme.Card.charge(Card.java:1)";
        assertThat(deadLettersReturnedFor(new WorkflowDeadLetters(2, trace, true)))
                .isEqualTo(new ApiWorkflowDeadLetters(2, "java.lang.IllegalStateException", null, true));

        assertThat(deadLettersReturnedFor(new WorkflowDeadLetters(1, "Root cause: com.acme.Card$DeclinedException\n" + trace, false)).lastErrorType())
                .isEqualTo("com.acme.Card$DeclinedException");
        // a text that does not start with an exception's class name may be anything, so no part of it is shown
        assertThat(deadLettersReturnedFor(new WorkflowDeadLetters(1, "card 4111: java.lang.IllegalStateException", false)))
                .isEqualTo(new ApiWorkflowDeadLetters(1, null, null, false));

        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);
        assertThat(deadLettersReturnedFor(new WorkflowDeadLetters(2, trace, true)).lastError()).isEqualTo(trace);
    }

    private ApiWorkflowDeadLetters deadLettersReturnedFor(WorkflowDeadLetters ofEngine) {
        deadLetters = ofEngine;
        return api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow().deadLetters();
    }

    @Test
    void an_instance_is_returned_without_its_dead_letters_when_they_cannot_be_read() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        deadLetters = null;

        var detail = api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow();

        assertThat(detail.deadLetters()).isNull();
        assertThat(detail.timeline()).hasSize(4);
    }

    @Test
    void a_failed_dead_letter_read_warns_with_the_exception_type_only_and_leaves_its_message_and_stack_trace_to_the_debug_log() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_READER);
        deadLetters = null;
        var logged = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(DefaultDurableWorkflowsApi.class);
        var level = logger.getLevel();
        logged.start();
        logger.addAppender(logged);
        logger.setLevel(Level.DEBUG);
        try {
            api.getInstance("p", NAME, KNOWN, null, 100);
        } finally {
            logger.setLevel(level);
            logger.detachAppender(logged);
        }

        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(warning -> {
            assertThat(warning.getThrowableProxy()).isNull();
            assertThat(warning.getFormattedMessage()).contains(NAME + "/" + KNOWN, "java.lang.IllegalStateException")
                                                     .doesNotContain("a stored payload does not deserialize");
        });
        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.DEBUG).singleElement()
                               .satisfies(debug -> assertThat(debug.getThrowableProxy().getMessage()).isEqualTo("a stored payload does not deserialize"));
    }

    @Test
    void the_payload_role_alone_reads_nothing_and_essentials_admin_gets_the_payloads() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER);
        assertThatThrownBy(() -> api.getInstance("p", NAME, KNOWN, null, 100)).isInstanceOf(EssentialsSecurityException.class);

        granted.clear();
        granted.add(EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName());
        assertThat(api.getInstance("p", NAME, KNOWN, null, 100).orElseThrow().timeline().get(1).payload()).isNotNull();
        assertThat(api.shadow("p", NAME, shadowWithPayloads()).result().asString()).isEqualTo("done");
    }

    private static ApiShadowRequest shadowWithPayloads() {
        var reserve = new ApiShadowStub(UpgradeFlow.Reserve.class.getName(), String.class.getName(), JSON.textNode("reserved"), null);
        var ship    = new ApiShadowStub(UpgradeFlow.Ship.class.getName(), String.class.getName(), JSON.textNode("shipped"), null);
        var signal  = new ApiShadowSignal(Duration.ofHours(4), UpgradeFlow.Go.class.getName(), JSON.objectNode().put("by", "ops"));
        var input   = JSON.objectNode().put("name", "n").put("external", false).put("waitForGo", true);
        return new ApiShadowRequest(null, 1, null, input, List.of(reserve, ship), List.of(signal), null, null);
    }

    private static List<String> shadowLines(ApiShadowResult shadow) {
        var lines = new ArrayList<String>();
        shadow.trace().forEach(entry -> {
            lines.add(entry.fact());
            lines.addAll(entry.effects());
        });
        return lines;
    }

    @Test
    void retry_and_resume_are_refused_where_they_do_not_apply() {
        granted.add(DurableWorkflowsRoles.WORKFLOW_WRITER);

        assertThat(api.retryNow("p", NAME, KNOWN)).isTrue();
        assertThatThrownBy(() -> api.resumeDiverged("p", NAME, KNOWN)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not DIVERGED");
        status = WorkflowInstanceStatus.DIVERGED;
        assertThat(api.resumeDiverged("p", NAME, KNOWN)).isTrue();
        assertThatThrownBy(() -> api.retryNow("p", NAME, KNOWN)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("resume it");
        status = WorkflowInstanceStatus.COMPLETED;
        assertThatThrownBy(() -> api.retryNow("p", NAME, KNOWN)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("has stopped");
        assertThat(api.retryNow("p", NAME, WorkflowId.of("unknown"))).isFalse();
        assertThat(calls.stream().filter("resume"::equals)).hasSize(2);
    }
}
