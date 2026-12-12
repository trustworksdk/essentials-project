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

package dk.trustworks.essentials.components.workflows;

import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.examples.trading.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class WorkflowRegistryTest {
    WorkflowRegistry registry = new WorkflowRegistry();

    // ------------------------------------------------------------------------------------------------ fixtures

    enum Mode {FAST, SLOW}

    record Limits(int max, Duration window, List<String> codes) {}

    /**
     * Base with the four methods, so each fixture below only declares its fields and constructor.
     */
    abstract static class Base implements WorkflowDefinition<String, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(getClass().getSimpleName(), 1);
        }

        @Override
        public String initialState(String input) {
            return input;
        }

        @Override
        public String evolve(String state, Fact fact, Instant at) {
            return state;
        }

        @Override
        public List<Effect> decide(String state, Fact fact, Instant at) {
            return List.of();
        }
    }

    static final class AllowedValues extends Base {
        private final int        count;
        private final String     name;
        private final Mode       mode;
        private final Duration   timeout;
        private final StepId     step;
        private final Limits     limits;
        private final Map<String, List<Mode>> modes;

        AllowedValues(int count, String name, Mode mode, Duration timeout, StepId step, Limits limits, Map<String, List<Mode>> modes) {
            this.count = count;
            this.name = name;
            this.mode = mode;
            this.timeout = timeout;
            this.step = step;
            this.limits = limits;
            this.modes = modes;
        }
    }

    static final class NonFinalField extends Base {
        private int counter;
    }

    static final class ServiceField extends Base {
        private final Clock clock = Clock.systemUTC();
    }

    static final class ConfigValueFields extends Base {
        private final BigDecimal threshold = new BigDecimal("1000.00");
        private final LocalTime  cutOff    = LocalTime.of(17, 0);
        private final ZoneId     zone      = ZoneId.of("Europe/Copenhagen");
    }

    static final class InstantField extends Base {
        private final Instant at = Instant.EPOCH;
    }

    static final class ArrayField extends Base {
        private final String[] codes = {"a"};
    }

    static final class RawListField extends Base {
        @SuppressWarnings("rawtypes")
        private final List codes = List.of();
    }

    static final class ModifiableListField extends Base {
        private final List<String> codes = new ArrayList<>(List.of("a"));
    }

    static final class ModifiableListInRecord extends Base {
        private final Limits limits = new Limits(1, Duration.ZERO, new ArrayList<>());
    }

    record WithService(Clock clock) {}

    static final class RecordWithServiceField extends Base {
        private final WithService holder = new WithService(null);
    }

    static final class ServiceConstructor extends Base {
        ServiceConstructor(Clock clock) {
        }
    }

    abstract static class NonFinalBase extends Base {
        protected String mutable;
    }

    static final class InheritsNonFinal extends NonFinalBase {
    }

    final class Inner extends Base {
    }

    static final class VersionOne extends Base {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Same", 1);
        }
    }

    static final class AlsoVersionOne extends Base {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Same", 1);
        }
    }

    static final class VersionTwo extends Base {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Same", 2);
        }
    }

    // ------------------------------------------------------------------------------------------------ definitions

    @Test
    void config_like_value_fields_register() {
        assertThatCode(() -> registry.register(new ConfigValueFields())).doesNotThrowAnyException();
    }

    @Test
    void the_examples_register() {
        registry.register(new OrderLifecycle()).register(Withdrawal.class);

        assertThat(registry.types()).extracting(t -> t.name().toString()).containsExactly("OrderLifecycle", "Withdrawal");
    }

    @Test
    void allowed_value_fields_and_constructor_parameters_register() {
        assertThatCode(() -> registry.register(new AllowedValues(1, "n", Mode.FAST, Duration.ofSeconds(1), StepId.of("s"),
                                                                 new Limits(1, Duration.ZERO, List.of("a")), Map.of("k", List.of(Mode.SLOW)))))
                .doesNotThrowAnyException();
    }

    @Test
    void a_non_final_field_is_refused() {
        assertRefused(new NonFinalField(), "non-final instance field 'counter'");
    }

    @Test
    void a_non_final_field_in_a_superclass_is_refused() {
        assertRefused(new InheritsNonFinal(), "non-final instance field 'mutable'", NonFinalBase.class.getName());
    }

    @Test
    void a_service_field_is_refused() {
        assertRefused(new ServiceField(), "field 'clock'", "not an allowed value type");
    }

    @Test
    void an_instant_field_is_refused() {
        assertRefused(new InstantField(), "field 'at'");
    }

    @Test
    void an_array_field_is_refused() {
        assertRefused(new ArrayField(), "arrays are mutable");
    }

    @Test
    void a_raw_collection_field_is_refused() {
        assertRefused(new RawListField(), "raw List");
    }

    @Test
    void a_modifiable_collection_value_is_refused() {
        assertRefused(new ModifiableListField(), "field 'codes'", "modifiable java.util.ArrayList");
    }

    @Test
    void a_modifiable_collection_inside_a_record_is_refused() {
        assertRefused(new ModifiableListInRecord(), "Limits.codes", "modifiable");
    }

    @Test
    void a_record_with_a_service_component_is_refused() {
        assertRefused(new RecordWithServiceField(), "record WithService.clock");
    }

    @Test
    void a_constructor_taking_a_service_is_refused() {
        assertRefused(new ServiceConstructor(null), "constructor parameter", "java.time.Clock");
    }

    @Test
    void a_non_static_inner_class_is_refused() {
        assertRefused(new Inner(), "non-static inner class");
    }

    @Test
    void a_second_class_for_the_same_type_and_version_is_refused() {
        registry.register(new VersionOne()).register(new VersionTwo());

        assertRefused(new AlsoVersionOne(), "Same version 1 is already registered by " + VersionOne.class.getName());
        assertThat(registry.latest(WorkflowName.of("Same"))).get().isInstanceOf(VersionTwo.class);
        assertThat(registry.definition(WorkflowType.of("Same", 1))).get().isInstanceOf(VersionOne.class);
    }

    static final class VersionPerInstance extends Base {
        private final int version;

        VersionPerInstance(int version) {
            this.version = version;
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of("PerInstance", version);
        }
    }

    @Test
    void the_same_class_registered_for_a_second_version_is_refused() {
        registry.register(new VersionPerInstance(1));

        assertRefused(new VersionPerInstance(2), VersionPerInstance.class.getName() + " is already registered as PerInstance version 1",
                      "Each version is its own class");
        assertThat(registry.types()).containsExactly(WorkflowType.of("PerInstance", 1));
    }

    @Test
    void registering_by_class_checks_before_instantiating() {
        assertThatThrownBy(() -> registry.register(ServiceConstructor.class)).isInstanceOf(WorkflowRegistrationException.class)
                                                                             .hasMessageContaining("constructor parameter");
    }

    void assertRefused(WorkflowDefinition<?, ?> definition, String... messageParts) {
        assertThatThrownBy(() -> registry.register(definition)).isInstanceOf(WorkflowRegistrationException.class)
                                                               .hasMessageContainingAll(messageParts);
    }

    // ------------------------------------------------------------------------------------------------ activities

    @WorkflowActivity("Trading.HoldFunds")
    static final class HoldFundsActivity implements Activity<TradingMessages.HoldFunds, TradingMessages.Reserved> {
        public TradingMessages.Reserved execute(TradingMessages.HoldFunds request, ActivityContext ctx) {
            return new TradingMessages.Reserved("r");
        }
    }

    @WorkflowActivity("Trading.HoldFundsAgain")
    static final class OtherHoldFundsActivity implements Activity<TradingMessages.HoldFunds, TradingMessages.Reserved> {
        public TradingMessages.Reserved execute(TradingMessages.HoldFunds request, ActivityContext ctx) {
            return null;
        }
    }

    @WorkflowActivity("Trading.HoldFunds")
    static final class SameTypeNameActivity implements AsyncActivity<TradingMessages.PayOut> {
        public void begin(TradingMessages.PayOut request, ActivityContext ctx) {
        }
    }

    @WorkflowActivity("Trading.PayOut")
    static final class PayOutActivity implements AsyncActivity<TradingMessages.PayOut> {
        public void begin(TradingMessages.PayOut request, ActivityContext ctx) {
        }
    }

    abstract static class GenericBase<R> implements Activity<R, String> {
    }

    @WorkflowActivity("Trading.Settle")
    static final class ThroughGenericBase extends GenericBase<TradingMessages.Settle> {
        public String execute(TradingMessages.Settle request, ActivityContext ctx) {
            return "ok";
        }
    }

    static final class NotAnnotated implements Activity<TradingMessages.Settle, String> {
        public String execute(TradingMessages.Settle request, ActivityContext ctx) {
            return "ok";
        }
    }

    @WorkflowActivity("Both")
    static final class Both implements Activity<TradingMessages.Settle, String>, AsyncActivity<TradingMessages.Settle> {
        public String execute(TradingMessages.Settle request, ActivityContext ctx) {
            return "ok";
        }

        public void begin(TradingMessages.Settle request, ActivityContext ctx) {
        }
    }

    @WorkflowActivity("Neither")
    static final class Neither {
    }

    @WorkflowActivity("Generic")
    static final class Unresolved<R> implements Activity<R, String> {
        public String execute(R request, ActivityContext ctx) {
            return "ok";
        }
    }

    @WorkflowActivity(value = "RollbackOnly", rollbackOnly = true)
    static final class RollbackOnlyNotTransactional implements Activity<TradingMessages.Done, String> {
        public String execute(TradingMessages.Done request, ActivityContext ctx) {
            return "ok";
        }
    }

    @Test
    void activities_register_by_their_resolved_request_type() {
        registry.registerActivity(new HoldFundsActivity()).registerActivity(new PayOutActivity()).registerActivity(new ThroughGenericBase());

        assertThat(registry.activityTypeFor(TradingMessages.HoldFunds.class)).contains("Trading.HoldFunds");
        assertThat(registry.activityTypeFor(TradingMessages.PayOut.class)).contains("Trading.PayOut");
        assertThat(registry.activityTypeFor(TradingMessages.Settle.class)).contains("Trading.Settle");
        assertThat(registry.activityTypeFor(TradingMessages.Fill.class)).isEmpty();
        assertThat(registry.activity("Trading.PayOut")).get().extracting(RegisteredActivity::requestType).isEqualTo(TradingMessages.PayOut.class);
    }

    @Test
    void a_second_activity_for_the_same_request_type_is_refused() {
        registry.registerActivity(new HoldFundsActivity());

        assertActivityRefused(new OtherHoldFundsActivity(), "already handled by activity", HoldFundsActivity.class.getName());
    }

    @Test
    void a_second_activity_with_the_same_activity_type_name_is_refused() {
        registry.registerActivity(new HoldFundsActivity());

        assertActivityRefused(new SameTypeNameActivity(), "Activity type 'Trading.HoldFunds' is already registered");
    }

    @Test
    void an_activity_without_the_annotation_is_refused() {
        assertActivityRefused(new NotAnnotated(), "is not annotated @WorkflowActivity");
    }

    @Test
    void an_activity_implementing_both_or_neither_interface_is_refused() {
        assertActivityRefused(new Both(), "implements both");
        assertActivityRefused(new Neither(), "implements neither");
    }

    @Test
    void an_activity_whose_request_type_cannot_be_resolved_is_refused() {
        assertActivityRefused(new Unresolved<String>(), "request type cannot be resolved");
    }

    @Test
    void a_rollback_only_activity_that_is_not_transactional_is_refused() {
        assertActivityRefused(new RollbackOnlyNotTransactional(), "rollbackOnly but not transactional");
    }

    @Test
    void a_proxied_activity_registers_with_the_annotation_and_request_type_of_its_target() {
        var target = new HoldFundsActivity();
        var proxy = (Activity<?, ?>) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Activity.class},
                                                                              (p, method, args) -> method.invoke(target, args));
        assertActivityRefused(proxy, "is not annotated @WorkflowActivity");

        registry.registerActivity(proxy, HoldFundsActivity.class.getAnnotation(WorkflowActivity.class), TradingMessages.HoldFunds.class);

        assertThat(registry.activityTypeFor(TradingMessages.HoldFunds.class)).contains("Trading.HoldFunds");
        assertThat(registry.activity("Trading.HoldFunds")).get().extracting(RegisteredActivity::activity).isSameAs(proxy);
    }

    @Test
    void a_proxied_activity_is_held_to_the_same_rules() {
        var proxy = java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Activity.class}, (p, method, args) -> null);
        var rollbackOnly = RollbackOnlyNotTransactional.class.getAnnotation(WorkflowActivity.class);
        var holdFunds = HoldFundsActivity.class.getAnnotation(WorkflowActivity.class);

        assertThatThrownBy(() -> registry.registerActivity(proxy, rollbackOnly, TradingMessages.Done.class))
                .isInstanceOf(WorkflowRegistrationException.class).hasMessageContaining("rollbackOnly but not transactional");
        assertThatThrownBy(() -> registry.registerActivity(proxy, holdFunds, Object.class))
                .isInstanceOf(WorkflowRegistrationException.class).hasMessageContaining("request type cannot be resolved");
        assertThatThrownBy(() -> registry.registerActivity(new Object(), holdFunds, TradingMessages.HoldFunds.class))
                .isInstanceOf(WorkflowRegistrationException.class).hasMessageContaining("implements neither");
    }

    void assertActivityRefused(Object activity, String... messageParts) {
        assertThatThrownBy(() -> registry.registerActivity(activity)).isInstanceOf(WorkflowRegistrationException.class)
                                                                     .hasMessageContainingAll(messageParts);
    }

    @Test
    void the_registry_as_activity_resolver_makes_an_unregistered_request_a_divergence() {
        registry.registerActivity(new HoldFundsActivity());
        var loop = new dk.trustworks.essentials.components.workflows.engine.TransitionLoop(
                new dk.trustworks.essentials.components.workflows.engine.InMemoryHistoryStore(), registry,
                dk.trustworks.essentials.components.workflows.engine.RequestEquality.typeNameAndEquals());
        var order = new TradingMessages.PlaceOrder("o", "a", "X", TradingMessages.Side.SELL, 1, BigDecimal.ONE, Instant.EPOCH, Instant.EPOCH);

        var result = loop.start(new OrderLifecycle(), WorkflowId.of("o"), order, Instant.EPOCH);

        assertThat(result.view().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
        assertThat(result.view().stopReason()).get().asString().contains(TradingMessages.ReserveShares.class.getName());
    }
}
