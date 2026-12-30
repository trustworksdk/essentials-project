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

package dk.trustworks.essentials.components.workflows.engine;

import ch.qos.logback.classic.*;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import dk.trustworks.essentials.components.workflows.upgrade.*;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Upgrading data (design *Versioning* point 3b, G142-G148): an upgrade's payload conversion, recorded once in
 * {@code WorkflowUpgraded} and read through from then on, and {@code Fact.Upgraded}, where the newer version fetches
 * data the older one never held.
 */
class WorkflowUpgradePayloadsTest {
    static final Instant      T0      = Instant.parse("2026-12-17T09:00:00Z");
    static final WorkflowId   ID      = WorkflowId.of("o-1");
    static final WorkflowName NAME    = WorkflowName.of("Order");
    static final StepId       RESERVE = StepId.of("reserve");

    public record ReserveV1(String sku) {
    }

    public record ReserveV2(String sku, int quantity) {
    }

    public record ReservedV1(String reservationId) {
    }

    /** {@code warehouse} is null for a reservation made by version 1, which never recorded it */
    public record ReservedV2(String reservationId, String warehouse) {
    }

    /**
     * Started: reserve; the reserve result: ship; the ship result: complete. Version 1 sends {@link ReserveV1} and
     * gets {@link ReservedV1}.
     */
    static final class V1 implements WorkflowDefinition<String, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Order", 1);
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
            return switch (fact) {
                case Fact.Started ignored -> List.of(schedule("reserve", new ReserveV1(state)));
                case Fact.ActivityCompleted c when c.step().equals(RESERVE) -> List.of(schedule("ship", "ship:" + ((ReservedV1) c.result()).reservationId()));
                case Fact.ActivityCompleted c when c.step().toString().equals("ship") -> List.of(complete("done"));
                default -> List.of();
            };
        }
    }

    record State(String sku, ReservedV2 reserved, String warehouse) {
    }

    /**
     * Version 2 (or later): sends {@link ReserveV2}, gets {@link ReservedV2}, and on {@code Fact.Upgraded} fetches the
     * warehouse a version 1 reservation lacks.
     */
    static class V2 implements WorkflowDefinition<String, State> {
        final int version;

        V2(int version) {
            this.version = version;
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of("Order", version);
        }

        @Override
        public State initialState(String input) {
            return new State(input, null, null);
        }

        @Override
        public State evolve(State state, Fact fact, Instant at) {
            return switch (fact) {
                case Fact.ActivityCompleted c when c.step().equals(RESERVE) -> new State(state.sku(), (ReservedV2) c.result(), state.warehouse());
                case Fact.ActivityCompleted c when c.step().toString().equals("lookup-warehouse") -> new State(state.sku(), state.reserved(), (String) c.result());
                default -> state;
            };
        }

        @Override
        public List<Effect> decide(State state, Fact fact, Instant at) {
            return switch (fact) {
                case Fact.Started ignored -> List.of(schedule("reserve", new ReserveV2(state.sku(), 1)));
                case Fact.ActivityCompleted c when c.step().equals(RESERVE) -> List.of(schedule("ship", "ship:" + state.reserved().reservationId()));
                case Fact.Upgraded ignored when state.reserved() != null && state.reserved().warehouse() == null ->
                        List.of(schedule("lookup-warehouse", "lookup:" + state.reserved().reservationId()));
                case Fact.ActivityCompleted c when c.step().toString().equals("ship") -> List.of(complete("done"));
                default -> List.of();
            };
        }
    }

    static final V1 VERSION_1 = new V1();
    static final V2 VERSION_2 = new V2(2);
    static final V2 VERSION_3 = new V2(3) {};

    static WorkflowUpgrade upgrade(WorkflowDefinition<?, ?> from, WorkflowDefinition<?, ?> to, PayloadConversion payloads) {
        return new WorkflowUpgrade() {
            public WorkflowType from() {
                return from.type();
            }

            public WorkflowType to() {
                return to.type();
            }

            public StepIdMap stepIds() {
                return StepIdMap.identity();
            }

            public PayloadConversion payloads() {
                return payloads;
            }
        };
    }

    static final PayloadConversion CONVERSION = PayloadConversion.builder()
                                                                 .request(ReserveV1.class, v1 -> new ReserveV2(v1.sku(), 1))
                                                                 .result("reserve", ReservedV1.class, v1 -> new ReservedV2(v1.reservationId(), null))
                                                                 .build();

    TransitionLoop loop = TransitionLoop.inMemory();

    List<HistoryEvent> history() {
        return loop.store().load(NAME, ID);
    }

    void reserved() {
        loop.start(VERSION_1, ID, "sku-1", T0);
        loop.transition(VERSION_1, ID, new Fact.ActivityCompleted(RESERVE, new ReservedV1("r-1")), T0.plusSeconds(1), history());
    }

    @Test
    void a_converted_input_and_signal_keep_their_signal_ids() {
        var at = Instant.parse("2026-12-14T09:00:00Z");
        var converted = List.of(new ConvertedPayload(0, ConvertedPayload.Field.INPUT, "new input"),
                                new ConvertedPayload(1, ConvertedPayload.Field.SIGNAL, "new signal"));
        var history = List.<HistoryEvent>of(new WorkflowStarted(VERSION_1.type(), "old input", at, null, List.of("e-1")),
                                            new HistoryEvent.SignalReceived("old signal", at, "e-2"),
                                            new WorkflowUpgraded(VERSION_1.type(), VERSION_2.type(), StepIdMap.identity(), at, converted));

        var mapped = UpgradedHistory.map(history);

        assertThat(mapped.subList(0, 2)).containsExactly(new WorkflowStarted(VERSION_1.type(), "new input", at, null, List.of("e-1")),
                                                         new HistoryEvent.SignalReceived("new signal", at, "e-2"));
    }

    public record ApprovedV1(String by) {
    }

    public record ApprovedV2(String by, String role) {
    }

    /** Keeps every signal unconsumed, and continues as new on the text "continue" */
    static final class Collecting implements WorkflowDefinition<String, List<Object>> {
        final int version;

        Collecting(int version) {
            this.version = version;
        }

        @Override
        public WorkflowType type() {
            return WorkflowType.of("Order", version);
        }

        @Override
        public List<Object> initialState(String input) {
            return List.of();
        }

        @Override
        public List<Object> evolve(List<Object> state, Fact fact, Instant at) {
            if (!(fact instanceof Fact.SignalReceived signal) || "continue".equals(signal.signal())) {
                return state;
            }
            var signals = new ArrayList<>(state);
            signals.add(signal.signal());
            return List.copyOf(signals);
        }

        @Override
        public List<Effect> decide(List<Object> state, Fact fact, Instant at) {
            return fact instanceof Fact.SignalReceived signal && "continue".equals(signal.signal()) ? List.of(new Effect.ContinueAsNew("next")) : List.of();
        }

        @Override
        public List<Object> unconsumedSignals(List<Object> state) {
            return state;
        }
    }

    @Test
    void a_signal_an_upgrade_converted_is_carried_over_a_continue_as_new_with_its_original_id() {
        var version1 = new Collecting(1);
        var version2 = new Collecting(2);
        var conversion = PayloadConversion.builder().signal(ApprovedV1.class, v1 -> new ApprovedV2(v1.by(), "manager")).build();
        loop.start(version1, ID, "in", T0);
        loop.transition(version1, ID, new Fact.SignalReceived(new ApprovedV1("ann")), T0, history(), FactDetails.ofSignal("e-1"));
        loop.upgrade(version2, upgrade(version1, version2, conversion), ID, T0, history());
        var closed = loop.transition(version2, ID, new Fact.SignalReceived("continue"), T0, history(), FactDetails.ofSignal("e-2"));

        var next = loop.continueAsNew(version2, ID, closed, null).lastGeneration();

        assertThat(next.appended()).containsExactly(new WorkflowStarted(version2.type(), "next", T0, null, List.of("e-1", "e-2")),
                                                    new HistoryEvent.SignalReceived(new ApprovedV2("ann", "manager"), T0, "e-1"));
    }

    @Test
    void without_a_conversion_a_changed_result_type_refuses_the_upgrade() {
        reserved();
        var before = history();

        assertThatThrownBy(() -> loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, PayloadConversion.none()), ID, T0.plusSeconds(2), before))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageContaining("does not replay through version 2");
        assertThat(history()).isEqualTo(before);
    }

    @Test
    void a_conversion_is_recorded_once_and_the_history_is_read_through_it() {
        reserved();
        var stored = history();

        var result = loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, CONVERSION), ID, T0.plusSeconds(2), stored);

        var upgraded = (WorkflowUpgraded) result.appended().getFirst();
        assertThat(upgraded.payloads()).containsExactly(new ConvertedPayload(1, ConvertedPayload.Field.REQUEST, new ReserveV2("sku-1", 1), ReserveV2.class.getName()),
                                                        new ConvertedPayload(2, ConvertedPayload.Field.RESULT, new ReservedV2("r-1", null)));
        // the stored records are never rewritten
        assertThat(history().subList(0, stored.size())).isEqualTo(stored);
        assertThat(((ActivityScheduled) history().get(1)).request()).isEqualTo(new ReserveV1("sku-1"));
        // ...but read through the recorded values
        var mapped = UpgradedHistory.map(history());
        assertThat(((ActivityScheduled) mapped.get(1)).request()).isEqualTo(new ReserveV2("sku-1", 1));
        // a worker runs the step with the activity that handles the converted request, not the one it was scheduled with
        assertThat(((ActivityScheduled) history().get(1)).activityType()).isEqualTo(ReserveV1.class.getName());
        assertThat(((ActivityScheduled) mapped.get(1)).activityType()).isEqualTo(ReserveV2.class.getName());
        assertThat(((HistoryEvent.ActivityCompleted) mapped.get(2)).result()).isEqualTo(new ReservedV2("r-1", null));
        assertThat(HistoryView.of(history()).scheduled(RESERVE)).hasValueSatisfying(s -> assertThat(s.request()).isEqualTo(new ReserveV2("sku-1", 1)));
    }

    @Test
    void fact_upgraded_lets_the_newer_version_fetch_data_the_older_one_never_held() {
        reserved();

        var result = loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, CONVERSION), ID, T0.plusSeconds(2), history());

        assertThat(result.appended()).hasSize(3);
        assertThat(result.appended().get(1)).isEqualTo(new UpgradeAnnounced(VERSION_1.type(), VERSION_2.type(), T0.plusSeconds(2)));
        assertThat(result.appended().get(2)).isInstanceOfSatisfying(ActivityScheduled.class, s -> {
            assertThat((Object) s.step()).isEqualTo(StepId.of("lookup-warehouse"));
            assertThat(s.request()).isEqualTo("lookup:r-1");
        });

        // the instance runs on: the lookup's result is folded, the ship step completes it
        loop.transition(VERSION_2, ID, new Fact.ActivityCompleted(StepId.of("lookup-warehouse"), "wh-7"), T0.plusSeconds(3), history());
        var done = loop.transition(VERSION_2, ID, new Fact.ActivityCompleted(StepId.of("ship"), "shipped"), T0.plusSeconds(4), history());
        assertThat(done.state()).isEqualTo(new State("sku-1", new ReservedV2("r-1", null), "wh-7"));
        assertThat(done.view().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
    }

    @Test
    void a_pending_step_runs_with_its_converted_request_and_nothing_is_fetched_when_nothing_is_missing() {
        loop.start(VERSION_1, ID, "sku-1", T0);

        var result = loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, CONVERSION), ID, T0.plusSeconds(1), history());

        // WorkflowUpgraded, UpgradeAnnounced: version 2 has nothing to fetch before the reservation exists
        assertThat(result.appended()).hasSize(2);
        // a worker reads the request from the view
        assertThat(HistoryView.of(history()).openSteps()).singleElement().satisfies(s -> assertThat(s.request()).isEqualTo(new ReserveV2("sku-1", 1)));
        var next = loop.transition(VERSION_2, ID, new Fact.ActivityCompleted(RESERVE, new ReservedV2("r-1", "wh-1")), T0.plusSeconds(2), history());
        assertThat(next.appended()).last().isInstanceOfSatisfying(ActivityScheduled.class, s -> assertThat((Object) s.step()).isEqualTo(StepId.of("ship")));
    }

    @Test
    void a_conversion_that_returns_an_equal_value_records_nothing() {
        loop.start(VERSION_1, ID, "sku-1", T0);
        var conversion = PayloadConversion.builder().input(String.class, s -> new String(s)).request(ReserveV1.class, v1 -> new ReserveV2(v1.sku(), 1)).build();

        var result = loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, conversion), ID, T0.plusSeconds(1), history());

        assertThat(((WorkflowUpgraded) result.appended().getFirst()).payloads()).extracting(ConvertedPayload::field).containsExactly(ConvertedPayload.Field.REQUEST);
    }

    @Test
    void a_conversion_that_throws_or_returns_null_refuses_the_upgrade() {
        reserved();
        var before = history();
        var throwing = PayloadConversion.builder().request(ReserveV1.class, v1 -> new ReserveV2(v1.sku(), 1))
                                        .result(ReservedV1.class, v1 -> {
                                            throw new IllegalStateException("no warehouse table");
                                        }).build();
        var returningNull = PayloadConversion.builder().request(ReserveV1.class, v1 -> null).build();

        assertThatThrownBy(() -> loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, throwing), ID, T0.plusSeconds(2), before))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageEndingWith("converting the result of step 'reserve' (" + ReservedV1.class.getName() + ") failed: java.lang.IllegalStateException")
                .satisfies(e -> assertThat(((WorkflowUpgradeRefusedException) e).retryLater()).isFalse());
        assertThatThrownBy(() -> loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, returningNull), ID, T0.plusSeconds(2), before))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageContaining("converting the request of step 'reserve' (" + ReserveV1.class.getName() + ") returned null");
        assertThat(history()).isEqualTo(before);
    }

    @Test
    void a_refusal_names_only_the_class_of_an_application_exception_and_the_exception_is_logged_at_debug() {
        reserved();
        var before = history();
        var declined = new IllegalStateException("card 4111 declined");
        var throwingConversion = PayloadConversion.builder().result(ReservedV1.class, v1 -> {
            throw declined;
        }).build();
        var throwingVersion = new V2(2) {
            @Override
            public List<Effect> decide(State state, Fact fact, Instant at) {
                throw declined;
            }
        };

        var conversionLog = debugLogOf(TransitionLoop.class, () -> assertThatThrownBy(
                () -> loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, throwingConversion), ID, T0.plusSeconds(2), before))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageEndingWith(") failed: java.lang.IllegalStateException"));
        var replayLog = debugLogOf(UpgradeReplay.class, () -> assertThatThrownBy(
                () -> loop.upgrade(throwingVersion, upgrade(VERSION_1, throwingVersion, CONVERSION), ID, T0.plusSeconds(2), before))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageEndingWith("version 2 failed while replaying the start: java.lang.IllegalStateException"));

        assertThat(conversionLog).singleElement().satisfies(e -> assertThat(e.getThrowableProxy().getMessage()).isEqualTo("card 4111 declined"));
        assertThat(replayLog).singleElement().satisfies(e -> assertThat(e.getThrowableProxy().getMessage()).isEqualTo("card 4111 declined"));
        assertThat(history()).isEqualTo(before);
    }

    /** What {@code action} makes {@code type} log at DEBUG */
    private static List<ILoggingEvent> debugLogOf(Class<?> type, Runnable action) {
        var logged = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(type);
        var level = logger.getLevel();
        logged.start();
        logger.addAppender(logged);
        logger.setLevel(Level.DEBUG);
        try {
            action.run();
        } finally {
            logger.setLevel(level);
            logger.detachAppender(logged);
        }
        return logged.list.stream().filter(e -> e.getLevel() == Level.DEBUG).toList();
    }

    @Test
    void a_converted_value_above_the_payload_limit_refuses_the_upgrade() {
        loop = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(), DeterminismVerification.off(),
                                  TransitionLimits.of(100, 40, value -> value.toString().length()));
        loop.start(VERSION_1, ID, "sku-1", T0);
        var before = history();
        var tooLarge = PayloadConversion.builder().request(ReserveV1.class, v1 -> new ReserveV2(v1.sku() + "-".repeat(40), 1)).build();

        assertThatThrownBy(() -> loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, tooLarge), ID, T0.plusSeconds(1), before))
                .isInstanceOf(WorkflowUpgradeRefusedException.class)
                .hasMessageContaining("converted the request of step 'reserve'");
        assertThat(history()).isEqualTo(before);
    }

    @Test
    void a_later_upgrade_reads_the_history_through_the_earlier_one_s_recorded_values() {
        reserved();
        loop.upgrade(VERSION_2, upgrade(VERSION_1, VERSION_2, CONVERSION), ID, T0.plusSeconds(2), history());

        // version 3 needs no conversion of its own: it replays the converted values, and asks for the same lookup at
        // the earlier upgrade's Fact.Upgraded; at its own, the lookup is still open, so it asks for nothing new
        var result = loop.upgrade(VERSION_3, upgrade(VERSION_2, VERSION_3, PayloadConversion.none()), ID, T0.plusSeconds(3), history());

        assertThat(result.appended()).hasSize(2);
        assertThat(HistoryView.of(history()).type()).contains(VERSION_3.type());
    }

    @Test
    void a_shadow_run_previews_the_upgrade_without_writing() {
        reserved();
        var stored = history();

        var preview = ShadowRun.fromHistory(VERSION_2, ID, 0, stored).upgrade(upgrade(VERSION_1, VERSION_2, CONVERSION)).lenient().run();

        assertThat(preview.trace()).anySatisfy(entry -> assertThat(entry.fact()).isEqualTo(new Fact.Upgraded(VERSION_1.type(), VERSION_2.type())));
        assertThat(preview.trace()).anySatisfy(entry -> assertThat(entry.fact()).isInstanceOfSatisfying(Fact.ActivityCompleted.class,
                                                                                                        c -> assertThat((Object) c.step()).isEqualTo(StepId.of("lookup-warehouse"))));
        assertThat(preview.outcome()).isInstanceOf(ShadowOutcome.Completed.class);
        assertThat(history()).isEqualTo(stored);

        var refused = ShadowRun.fromHistory(VERSION_2, ID, 0, stored).upgrade(upgrade(VERSION_1, VERSION_2, PayloadConversion.none())).lenient().run();
        assertThat(refused.outcome()).isInstanceOfSatisfying(ShadowOutcome.Diverged.class, d -> assertThat(d.reason()).contains("does not replay through version 2"));
    }

    @Test
    void the_conversion_for_the_step_and_the_exact_class_wins() {
        var conversion = PayloadConversion.builder()
                                          .result(Object.class, any -> "any")
                                          .result(ReservedV1.class, v1 -> "type")
                                          .result("reserve", Object.class, any -> "step, any type")
                                          .result("reserve", ReservedV1.class, v1 -> "step, exact type")
                                          .build();
        var value = new ReservedV1("r-1");

        assertThat(conversion.conversionFor(ConvertedPayload.Field.RESULT, RESERVE, value).orElseThrow().apply(value)).isEqualTo("step, exact type");
        assertThat(conversion.conversionFor(ConvertedPayload.Field.RESULT, StepId.of("ship"), value).orElseThrow().apply(value)).isEqualTo("type");
        assertThat(conversion.conversionFor(ConvertedPayload.Field.RESULT, StepId.of("ship"), "text").orElseThrow().apply("text")).isEqualTo("any");
        assertThat(conversion.conversionFor(ConvertedPayload.Field.REQUEST, RESERVE, value)).isEmpty();
        assertThat(conversion.conversionFor(ConvertedPayload.Field.RESULT, RESERVE, null)).isEmpty();
        assertThatThrownBy(() -> PayloadConversion.builder().input(String.class, s -> s).input(String.class, s -> s))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already registered");
    }
}
