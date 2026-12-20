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

package dk.trustworks.essentials.components.workflows.examples.trading;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * E2's version upgrade as a specification: a running {@link OrderLifecycle} version 1 order moves onto
 * {@link OrderLifecycleV2} through {@link OrderLifecycleV1ToV2} and finishes its lifecycle there, previewed as
 * {@code DurableWorkflows.shadowUpgrade} previews it; the same history replayed by version 2 without the upgrade
 * diverges.
 */
class TradingUpgradeTest {
    static final Instant    T0    = Instant.parse("2026-12-14T09:00:00Z");
    static final WorkflowId ID    = WorkflowId.of("o-1");
    static final PlaceOrder ORDER = new PlaceOrder("o-1", "a-1", "NOVO-B", Side.BUY, 100, new BigDecimal("10.00"),
                                                   T0.plus(Duration.ofHours(8)), T0.plus(Duration.ofDays(2)));

    /** A version 1 order reserved and submitted, waiting for fills until its day-close timer */
    static List<HistoryEvent> submittedOrder() {
        var loop = reservedOrder();
        loop.transition(new OrderLifecycle(), ID, new Fact.ActivityCompleted(StepId.of("submit"), new Submitted("x-1")), T0.plusSeconds(2));
        return history(loop);
    }

    /** A version 1 order reserved, its submit step scheduled but not completed */
    static TransitionLoop reservedOrder() {
        var loop = TransitionLoop.inMemory();
        var v1 = new OrderLifecycle();
        loop.start(v1, ID, ORDER, T0);
        loop.transition(v1, ID, new Fact.ActivityCompleted(StepId.of("reserve"), new Reserved("res-1")), T0.plusSeconds(1));
        return loop;
    }

    static List<HistoryEvent> history(TransitionLoop loop) {
        return loop.store().load(WorkflowName.of("OrderLifecycle"), ID);
    }

    @Test
    void version_2_runs_the_same_lifecycle_under_the_new_names() {
        var result = ShadowRun.of(new OrderLifecycleV2())
                              .startingAt(T0)
                              .input(ORDER)
                              .stub(HoldFunds.class, r -> new Reserved("res-1"))
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.trace()).extracting(TraceEntry::fact)
                                  .contains(new Fact.ActivityCompleted(StepId.of(OrderLifecycleV2.SUBMIT_STEP), new Submitted("x-1")),
                                            new Fact.TimerFired(TimerId.of(OrderLifecycleV2.DAY_CLOSE_TIMER)));
    }

    @Test
    void a_submitted_order_upgrades_and_settles_on_version_2() {
        var result = ShadowRun.fromHistory(new OrderLifecycleV2(), ID, 0, submittedOrder())
                              .upgrade(new OrderLifecycleV1ToV2())
                              .stub(Settle.class, r -> new Done())
                              .signal(Duration.ofMinutes(5), new Fill("f-1", 100, new BigDecimal("10.00")))
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.SETTLED, 100)));
        // the recorded submit is read under its new name
        assertThat(result.trace()).extracting(TraceEntry::fact)
                                  .contains(new Fact.ActivityCompleted(StepId.of(OrderLifecycleV2.SUBMIT_STEP), new Submitted("x-1")));
    }

    @Test
    void the_pending_day_close_timer_of_an_upgraded_order_fires_under_its_new_name() {
        var result = ShadowRun.fromHistory(new OrderLifecycleV2(), ID, 0, submittedOrder())
                              .upgrade(new OrderLifecycleV1ToV2())
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.trace()).filteredOn(t -> t.fact() instanceof Fact.TimerFired)
                                  .singleElement()
                                  .satisfies(t -> {
                                      assertThat(t.fact()).isEqualTo(new Fact.TimerFired(TimerId.of(OrderLifecycleV2.DAY_CLOSE_TIMER)));
                                      assertThat(t.at()).isEqualTo(ORDER.closesAt());
                                  });
    }

    @Test
    void an_open_submit_step_completes_under_its_new_name_after_the_upgrade() {
        var result = ShadowRun.fromHistory(new OrderLifecycleV2(), ID, 0, history(reservedOrder()))
                              .upgrade(new OrderLifecycleV1ToV2())
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.trace()).extracting(TraceEntry::fact)
                                  .contains(new Fact.ActivityCompleted(StepId.of(OrderLifecycleV2.SUBMIT_STEP), new Submitted("x-1")));
    }

    @Test
    void version_2_without_the_upgrade_diverges_from_a_version_1_history() {
        var result = ShadowRun.fromHistory(new OrderLifecycleV2(), ID, 0, submittedOrder()).lenient().run();

        assertThat(result.outcome()).isInstanceOfSatisfying(ShadowOutcome.Diverged.class,
                                                            d -> assertThat(d.reason()).contains(OrderLifecycleV2.SUBMIT_STEP));
    }

    @Test
    void both_versions_and_the_upgrade_register_side_by_side() {
        var registry = new WorkflowRegistry().register(OrderLifecycle.class)
                                             .register(OrderLifecycleV2.class)
                                             .registerUpgrade(new OrderLifecycleV1ToV2());

        assertThat(registry.upgrade(WorkflowType.of("OrderLifecycle", 1), 2)).containsInstanceOf(OrderLifecycleV1ToV2.class);
    }
}
