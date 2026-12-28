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

package dk.trustworks.essentials.components.workflows.shadow;

import ch.qos.logback.classic.*;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.examples.trading.OrderLifecycle;
import dk.trustworks.essentials.components.workflows.upgrade.StepIdMap;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Phase 8 (C): a shadow run that continues from an existing history ({@link ShadowRun#fromHistory}), as
 * {@code DurableWorkflows.shadow(type, id)} runs it on the history it read.
 */
class LiveShadowRunTest {
    static final Instant    T0    = Instant.parse("2026-12-14T09:00:00Z");
    static final WorkflowId ID    = WorkflowId.of("o-1");
    static final PlaceOrder ORDER = new PlaceOrder("o-1", "a-1", "NOVO-B", Side.BUY, 100, new BigDecimal("10.00"),
                                                   T0.plus(Duration.ofHours(8)), T0.plus(Duration.ofDays(2)));

    /** Version 2 of E2 that calls step 'reserve' 'hold'; registered without an upgrade it contradicts a v1 history */
    static final class RenamedReserve implements WorkflowDefinition<PlaceOrder, OrderLifecycle.State> {
        private final OrderLifecycle v1 = new OrderLifecycle();

        @Override
        public WorkflowType type() {
            return WorkflowType.of("OrderLifecycle", 2);
        }

        @Override
        public OrderLifecycle.State initialState(PlaceOrder input) {
            return v1.initialState(input);
        }

        @Override
        public OrderLifecycle.State evolve(OrderLifecycle.State state, Fact fact, Instant at) {
            return v1.evolve(state, fact, at);
        }

        @Override
        public List<Effect> decide(OrderLifecycle.State state, Fact fact, Instant at) {
            return v1.decide(state, fact, at).stream()
                     .map(e -> e instanceof Effect.ScheduleActivity s && s.step().is("reserve") ? new Effect.ScheduleActivity(StepId.of("hold"), s.request(), s.options()) : e)
                     .toList();
        }
    }

    /** A live E2 order: reserved, submitted, waiting for fills until the day-close timer */
    static TransitionLoop waitingOrder() {
        var loop = TransitionLoop.inMemory();
        var definition = new OrderLifecycle();
        loop.start(definition, ID, ORDER, T0);
        loop.transition(definition, ID, new Fact.ActivityCompleted(StepId.of("reserve"), new Reserved("res-1")), T0.plusSeconds(1));
        return loop;
    }

    static List<HistoryEvent> history(TransitionLoop loop) {
        return loop.store().load(WorkflowName.of("OrderLifecycle"), ID);
    }

    @Test
    void a_waiting_order_whose_exchange_never_fills_expires_in_shadow() {
        var history = history(waitingOrder());

        var result = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history)
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.replayed()).isEqualTo(2);
        assertThat(result.trace().get(0).at()).isEqualTo(T0);
        assertThat(result.trace().get(1).at()).isEqualTo(T0.plusSeconds(1));
        // the open step 'submit' is resolved by its stub at the virtual start, the time of the last entry
        assertThat(result.trace().get(2).fact()).isEqualTo(new Fact.ActivityCompleted(StepId.of("submit"), new Submitted("x-1")));
        assertThat(result.trace().get(2).at()).isEqualTo(T0.plusSeconds(1));
        assertThat(result.trace().get(3).fact()).isEqualTo(new Fact.TimerFired(TimerId.of("day-close")));
        assertThat(result.trace().get(3).at()).isEqualTo(ORDER.closesAt());
        assertThat(result.unstubbed()).isEmpty();
        assertThat(history).hasSize(history(waitingOrder()).size());
    }

    @Test
    void the_recorded_result_of_a_completed_step_is_replayed_not_stubbed() {
        var result = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history(waitingOrder()))
                              .stub(HoldFunds.class, r -> {
                                  throw new IllegalStateException("a completed step must not be resolved again");
                              })
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Completed.class);
        assertThat(result.finalState()).isInstanceOfSatisfying(OrderLifecycle.State.class, s -> assertThat(s.reservationId()).isEqualTo("res-1"));
    }

    @Test
    void scripted_signals_are_delivered_after_the_last_entry_of_the_history() {
        var last = T0.plusSeconds(1);
        var result = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history(waitingOrder()))
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(Settle.class, r -> new Done())
                              .signal(Duration.ofMinutes(5), new Fill("f-1", 100, new BigDecimal("10.00")))
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.SETTLED, 100)));
        assertThat(result.trace()).filteredOn(t -> t.fact() instanceof Fact.SignalReceived)
                                  .singleElement()
                                  .satisfies(t -> assertThat(t.at()).isEqualTo(last.plus(Duration.ofMinutes(5))));
    }

    @Test
    void a_claimed_attempt_in_progress_is_resolved_by_its_stub() {
        var history = new ArrayList<>(history(waitingOrder()));
        history.add(new ActivityStarted(StepId.of("submit"), 1, "worker-1", T0.plusSeconds(61), T0.plusSeconds(2)));

        var result = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history)
                              .stub(SubmitToExchange.class, r -> new Submitted("x-shadow"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.trace().get(result.replayed()).fact()).isEqualTo(new Fact.ActivityCompleted(StepId.of("submit"), new Submitted("x-shadow")));
        assertThat(result.trace().get(result.replayed()).at()).isEqualTo(T0.plusSeconds(2));
        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Completed.class);
    }

    @Test
    void strict_and_lenient_apply_to_the_open_steps() {
        assertThatThrownBy(() -> ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history(waitingOrder())).run())
                .isInstanceOfSatisfying(UnstubbedActivityException.class, e -> assertThat(e.getMessage()).contains("submit"));

        var lenient = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history(waitingOrder())).lenient().run();
        assertThat(lenient.unstubbed()).containsExactly(StepId.of("submit"), StepId.of("release"));
    }

    @Test
    void a_version_that_renames_a_step_without_an_upgrade_is_reported_as_diverged() {
        var result = ShadowRun.fromHistory(new RenamedReserve(), ID, 0, history(waitingOrder())).lenient().run();

        assertThat(result.outcome()).isInstanceOfSatisfying(ShadowOutcome.Diverged.class,
                                                            d -> assertThat(d.reason()).contains("version 2").contains("'hold'").contains("the start"));
        assertThat(result.replayed()).isEqualTo(1);
        assertThat(result.trace()).hasSize(1);
        assertThat(result.unstubbed()).isEmpty();
    }

    /** Schedules {@code step} with {@code request} on the start and completes with {@code result} on the step's result */
    private record Replaying(String step, java.util.function.Supplier<String> request, String result) implements WorkflowDefinition<String, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Replaying", 1);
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
            return fact instanceof Fact.Started ? List.of(Effects.schedule(step, request.get())) : List.of(Effects.complete(result));
        }
    }

    @Test
    void a_divergence_reason_names_steps_and_payload_types_but_no_payload_values() {
        var recording = new Replaying("a", () -> "secret-request", "secret-result");
        var loop = TransitionLoop.inMemory();
        loop.start(recording, ID, "in", T0);
        loop.transition(recording, ID, new Fact.ActivityCompleted(StepId.of("a"), "r"), T0.plusSeconds(1));
        var history = loop.store().load(recording.type().name(), ID);
        var calls = new java.util.concurrent.atomic.AtomicInteger();

        assertThat(divergence(new Replaying("b", () -> "secret-request", "secret-result"), history))
                .isEqualTo("after the start, version 1 asks for step 'b' with a request of type java.lang.String, which the history does not have");
        assertThat(divergence(new Replaying("a", () -> "secret-changed", "secret-result"), history))
                .isEqualTo("after the start, version 1 asks for step 'a' with a request of type java.lang.String, " +
                           "but the history has that step with a different request of type java.lang.String");
        assertThat(divergence(new Replaying("a", () -> "secret-request", "secret-other"), history))
                .isEqualTo("after the result of step 'a', version 1 asks for completion with a result of type java.lang.String, " +
                           "but the history has a different one: completion with a result of type java.lang.String");
        assertThat(divergence(new Replaying("a", () -> "secret-" + calls.incrementAndGet(), "secret-result"), history))
                .contains("the start").contains("not deterministic").doesNotContain("secret");
    }

    @Test
    void a_divergence_reason_names_only_the_class_of_an_application_exception_and_the_exception_is_logged_at_debug() {
        var recording = new Replaying("a", () -> "request", "result");
        var loop = TransitionLoop.inMemory();
        loop.start(recording, ID, "in", T0);
        var history = loop.store().load(recording.type().name(), ID);
        var throwing = new Replaying("a", () -> {
            throw new IllegalStateException("card 4111 declined");
        }, "result");
        var logged = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(DefaultShadowRun.class);
        var level = logger.getLevel();
        logged.start();
        logger.addAppender(logged);
        logger.setLevel(Level.DEBUG);
        try {
            assertThat(divergence(throwing, history)).isEqualTo("version 1 failed while replaying the start: java.lang.IllegalStateException");
        } finally {
            logger.setLevel(level);
            logger.detachAppender(logged);
        }
        assertThat(logged.list).filteredOn(e -> e.getLevel() == Level.DEBUG)
                               .singleElement()
                               .satisfies(e -> assertThat(e.getThrowableProxy().getMessage()).isEqualTo("card 4111 declined"));
    }

    private static String divergence(WorkflowDefinition<?, ?> definition, List<HistoryEvent> history) {
        return ((ShadowOutcome.Diverged) ShadowRun.fromHistory(definition, ID, 0, history).run().outcome()).reason();
    }

    @Test
    void the_history_is_read_through_its_recorded_upgrades() {
        var history = new ArrayList<>(history(waitingOrder()));
        history.add(new WorkflowUpgraded(WorkflowType.of("OrderLifecycle", 1), WorkflowType.of("OrderLifecycle", 2),
                                         StepIdMap.builder().rename("reserve", "hold").build(), T0.plusSeconds(3)));

        var result = ShadowRun.fromHistory(new RenamedReserve(), ID, 0, history)
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.trace().get(1).fact()).isEqualTo(new Fact.ActivityCompleted(StepId.of("hold"), new Reserved("res-1")));
        // the same history under v1 now contradicts it: v1 asks for 'reserve', which the upgrade renamed
        assertThat(ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history).lenient().run().outcome()).isInstanceOf(ShadowOutcome.Diverged.class);
    }

    @Test
    void a_completed_instance_replays_to_its_result() {
        var loop = waitingOrder();
        var definition = new OrderLifecycle();
        loop.transition(definition, ID, new Fact.ActivityCompleted(StepId.of("submit"), new Submitted("x-1")), T0.plusSeconds(2));
        loop.transition(definition, ID, new Fact.TimerFired(TimerId.of("day-close")), ORDER.closesAt());
        loop.transition(definition, ID, new Fact.ActivityCompleted(StepId.of("release"), new Done()), ORDER.closesAt().plusSeconds(1));

        var result = ShadowRun.fromHistory(definition, ID, 0, history(loop)).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.replayed()).isEqualTo(5).isEqualTo(result.trace().size());
    }

    @Test
    void a_live_shadow_takes_no_input_or_id_and_never_starts_before_its_history_ends() {
        var run = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history(waitingOrder()));
        assertThatThrownBy(() -> run.input(ORDER)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> run.workflowId(WorkflowId.of("other"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> run.startingAt(T0).run()).isInstanceOf(IllegalStateException.class).hasMessageContaining("before the last entry");
    }

    @Test
    void an_empty_history_or_another_type_is_refused() {
        assertThatThrownBy(() -> ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, List.of())).isInstanceOf(IllegalArgumentException.class);
        var other = List.<HistoryEvent>of(new WorkflowStarted(WorkflowType.of("Other", 1), ORDER, T0, null));
        assertThatThrownBy(() -> ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, other)).isInstanceOf(IllegalArgumentException.class)
                                                                                            .hasMessageContaining("Other");
    }

    @Test
    void a_terminated_or_diverged_instance_replays_up_to_its_stop_and_goes_no_further() {
        var waiting = history(waitingOrder());
        var stopAt = T0.plusSeconds(5);
        var cases = Map.<HistoryEvent, ShadowOutcome>of(new WorkflowTerminated("operator", stopAt), new ShadowOutcome.Terminated("operator"),
                                                        new WorkflowDiverged("decide changed", stopAt), new ShadowOutcome.Diverged("decide changed"));
        cases.forEach((stop, expected) -> {
            var history = new ArrayList<>(waiting);
            history.add(stop);

            var result = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, history)
                                  .stub(SubmitToExchange.class, r -> {
                                      throw new IllegalStateException("a stopped instance's open step must not be resolved");
                                  })
                                  .run();

            assertThat(result.outcome()).as(stop.toString()).isEqualTo(expected);
            assertThat(result.replayed()).isEqualTo(2).isEqualTo(result.trace().size());
            assertThat(result.unstubbed()).isEmpty();
        });
    }

    @Test
    void a_failure_the_engine_wrote_itself_is_not_compared_with_decide_and_ends_the_shadow_as_failed() {
        // phase 9: a WorkflowFailed the engine records (e.g. for a limit breach) right after a fact is an engine record,
        // which the replay check skips; the shadow then stops where the history stops, with the recorded failure
        var engineFailed = new ArrayList<>(history(waitingOrder()));
        engineFailed.add(WorkflowFailed.byEngine("history limit reached", T0.plusSeconds(5)));

        var result = ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, engineFailed).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Failed("history limit reached"));
        assertThat(result.replayed()).isEqualTo(2);

        // the same record without the marker is a Fail that decide did not ask for: a divergence, as before
        var decideFailed = new ArrayList<>(history(waitingOrder()));
        decideFailed.add(new WorkflowFailed("history limit reached", T0.plusSeconds(5)));
        assertThat(ShadowRun.fromHistory(new OrderLifecycle(), ID, 0, decideFailed).run().outcome()).isInstanceOf(ShadowOutcome.Diverged.class);
    }

    /** A request with no value-based equals: equal only by JSON, as the engine compares requests (G4) */
    public static final class Ping {
        public String target;

        public Ping() {
        }

        Ping(String target) {
            this.target = target;
        }
    }

    /** Schedules 'ping' with a fresh {@link Ping} on start, and again (the same step id) on every signal */
    static final class Pinger implements WorkflowDefinition<String, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("Pinger", 1);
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
                case Fact.Started s -> List.of(new Effect.ScheduleActivity(StepId.of("ping"), new Ping(state), ActivityOptions.defaults()));
                case Fact.SignalReceived s -> List.of(new Effect.ScheduleActivity(StepId.of("ping"), new Ping(state), ActivityOptions.defaults()));
                case Fact.ActivityCompleted c -> List.of(new Effect.Complete("pinged " + state));
                default -> List.of();
            };
        }
    }

    @Test
    void requests_are_compared_with_the_engine_equality_not_equals() {
        var pinger = new Pinger();
        var id = WorkflowId.of("p-1");
        var loop = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(),
                                      RequestEquality.json(dk.trustworks.essentials.components.workflows.persistence.WorkflowJson.mapper()));
        loop.start(pinger, id, "host-a", T0);
        loop.transition(pinger, id, new Fact.SignalReceived("again"), T0.plusSeconds(1));
        var history = loop.store().load(WorkflowName.of("Pinger"), id);
        assertThat(new Ping("host-a")).isNotEqualTo(new Ping("host-a"));

        var result = ShadowRun.fromHistory(pinger, id, 0, history).stub(Ping.class, p -> "pong").run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("pinged host-a"));
        assertThat(result.replayed()).isEqualTo(2);
    }
}
