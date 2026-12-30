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

package dk.trustworks.essentials.examples.trading.orders.external_systems.exchange;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import dk.trustworks.essentials.examples.trading.accounts.types.*;
import dk.trustworks.essentials.examples.trading.market_data.types.InstrumentId;
import dk.trustworks.essentials.examples.trading.orders.events.*;
import dk.trustworks.essentials.examples.trading.orders.external_systems.exchange.OrderExecution.*;
import dk.trustworks.essentials.examples.trading.orders.types.*;
import dk.trustworks.essentials.types.Money;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OrderExecution}'s decide and evolve, run by the engine's shadow runner (no database): which steps it takes, in
 * which order, for a filled order, a customer cancel, an unreachable exchange (with the submit budget for the order's
 * type), a cancel from the admin console and a {@code DAY} order the exchange never closes.
 */
class OrderExecutionTest {
    static final Instant   START    = Instant.parse("2030-01-07T15:00:00Z");
    static final OrderId   ORDER_ID = OrderId.of("ORD-1");
    static final AccountId ACCOUNT  = AccountId.of("ACC-1");
    // The defaults of OrderExecutionProperties
    static final SubmitBudget LIMIT_SUBMIT  = new SubmitBudget(Duration.ofSeconds(2), Duration.ofSeconds(30), 8);
    static final SubmitBudget MARKET_SUBMIT = new SubmitBudget(Duration.ofMillis(250), Duration.ofSeconds(2), 4);

    @Test
    void a_filled_order_books_each_fill_then_releases_and_completes() {
        var result = run(order(TimeInForce.GTC))
                .signal(Duration.ofSeconds(1), fill("EX-1", 60))
                .signal(Duration.ofSeconds(2), fill("EX-2", 40))
                .signal(Duration.ofSeconds(3), closed(OrderStatus.FILLED, 100))
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Executed(OrderStatus.FILLED, 100, 2)));
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, "book#EX-1", "book#EX-2", OrderExecution.RELEASE);
    }

    @Test
    void the_release_waits_for_an_open_booking() {
        // The close arrives while the booking of the fill before it is still open: the release follows the booking
        var state = new OrderExecution().initialState(order(TimeInForce.GTC));
        var definition = new OrderExecution();
        state = definition.evolve(state, new Fact.ActivityCompleted(StepId.of(OrderExecution.SUBMIT), new Done()), START);
        state = definition.evolve(state, new Fact.SignalReceived(fill("EX-1", 100)), START);
        state = definition.evolve(state, new Fact.SignalReceived(closed(OrderStatus.FILLED, 100)), START);
        assertThat(state.releaseDue()).isFalse();
        assertThat(definition.decide(state, new Fact.SignalReceived(closed(OrderStatus.FILLED, 100)), START)).isEmpty();

        state = definition.evolve(state, new Fact.ActivityCompleted(StepId.of("book#EX-1"), new Done()), START);
        assertThat(definition.decide(state, new Fact.ActivityCompleted(StepId.of("book#EX-1"), new Done()), START))
                .containsExactly(Effects.schedule(OrderExecution.RELEASE, new ReleaseRemainder(closed(OrderStatus.FILLED, 100))));
    }

    @Test
    void a_customer_cancel_cancels_at_the_exchange_once_and_releases_when_the_order_closes() {
        var result = run(order(TimeInForce.GTC))
                .signal(Duration.ofSeconds(1), new OrderCancelRequested(ORDER_ID))
                .signal(Duration.ofSeconds(2), new OrderCancelRequested(ORDER_ID))
                .signal(Duration.ofSeconds(3), closed(OrderStatus.CANCELLED, 0))
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Executed(OrderStatus.CANCELLED, 0, 0)));
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, OrderExecution.CANCEL, OrderExecution.RELEASE);
    }

    @Test
    void an_unreachable_exchange_rejects_the_order_exchange_unavailable() {
        var result = run(order(TimeInForce.GTC))
                .stub(SubmitOrder.class, r -> {
                    throw new ExchangeUnavailableException("down");
                })
                .signal(Duration.ofSeconds(1), closed(OrderStatus.REJECTED, 0))
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Executed(OrderStatus.REJECTED, 0, 0)));
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, OrderExecution.REJECT, OrderExecution.RELEASE);
    }

    @Test
    void a_market_order_is_submitted_on_the_short_budget_and_rejected_when_it_runs_out() {
        // Short as the router's: a market order sent late fills at a price the customer never saw
        var result = run(order(OrderType.MARKET, TimeInForce.DAY))
                .stub(SubmitOrder.class, r -> {
                    throw new ExchangeUnavailableException("down");
                })
                .signal(Duration.ofSeconds(1), closed(OrderStatus.REJECTED, 0))
                .run();

        assertThat(submitRetry(result)).isEqualTo(new RetrySchedule(MARKET_SUBMIT.initialBackoff(), 2.0, MARKET_SUBMIT.maxBackoff(), MARKET_SUBMIT.attempts(), Set.of()));
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Executed(OrderStatus.REJECTED, 0, 0)));
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, OrderExecution.REJECT, OrderExecution.RELEASE);
    }

    @Test
    void a_limit_order_is_submitted_on_the_long_budget() {
        var result = run(order(OrderType.LIMIT, TimeInForce.GTC)).run();

        assertThat(submitRetry(result)).isEqualTo(new RetrySchedule(LIMIT_SUBMIT.initialBackoff(), 2.0, LIMIT_SUBMIT.maxBackoff(), LIMIT_SUBMIT.attempts(), Set.of()));
    }

    @Test
    void the_configured_defaults_are_the_budgets_tested_here() {
        var defaults = new OrderExecutionProperties();
        assertThat(new SubmitBudget(defaults.getSubmitInitialBackoff(), defaults.getSubmitMaxBackoff(), defaults.getSubmitAttempts())).isEqualTo(LIMIT_SUBMIT);
        assertThat(new SubmitBudget(defaults.getMarketSubmitInitialBackoff(), defaults.getMarketSubmitMaxBackoff(), defaults.getMarketSubmitAttempts()))
                .isEqualTo(MARKET_SUBMIT);
    }

    @Test
    void any_other_submission_failure_fails_the_workflow() {
        var result = run(order(TimeInForce.GTC))
                .stub(SubmitOrder.class, r -> {
                    throw new IllegalStateException("bug");
                })
                .run();

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Failed.class);
    }

    @Test
    void a_failed_booking_fails_the_workflow_and_releases_nothing() {
        var result = run(order(TimeInForce.GTC))
                .stub(BookFill.class, r -> {
                    throw new IllegalStateException("ledger down");
                })
                .signal(Duration.ofSeconds(1), fill("EX-1", 100))
                .signal(Duration.ofSeconds(2), closed(OrderStatus.FILLED, 100))
                .run();

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Failed.class);
        assertThat(steps(result)).doesNotContain(OrderExecution.RELEASE);
    }

    @Test
    void a_cancel_that_runs_out_of_retries_is_given_up_and_the_close_still_releases() {
        var result = run(order(TimeInForce.GTC))
                .stub(CancelAtExchange.class, r -> {
                    throw new ExchangeUnavailableException("down");
                })
                .signal(Duration.ofSeconds(1), new OrderCancelRequested(ORDER_ID))
                .signal(Duration.ofSeconds(2), closed(OrderStatus.EXPIRED, 0))
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Executed(OrderStatus.EXPIRED, 0, 0)));
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, OrderExecution.CANCEL, OrderExecution.RELEASE);
    }

    @Test
    void a_day_order_the_exchange_never_closes_is_cancelled_by_the_safety_net() {
        var result = run(order(TimeInForce.DAY)).run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Waiting());
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, OrderExecution.CANCEL);
    }

    @Test
    void a_closed_day_order_cancels_its_safety_net() {
        var result = run(order(TimeInForce.DAY))
                .signal(Duration.ofSeconds(1), closed(OrderStatus.EXPIRED, 0))
                .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Executed(OrderStatus.EXPIRED, 0, 0)));
        assertThat(result.trace().stream().flatMap(e -> e.effects().stream())).contains(Effects.cancelTimer(OrderExecution.SAFETY_NET));
        assertThat(steps(result)).containsExactly(OrderExecution.SUBMIT, OrderExecution.RELEASE);
    }

    @Test
    void a_cancel_before_the_submission_finished_waits_for_it() {
        var definition = new OrderExecution();
        var state      = definition.initialState(order(TimeInForce.GTC));
        var cancel     = new Fact.SignalReceived(new OrderCancelRequested(ORDER_ID));
        state = definition.evolve(state, cancel, START);
        assertThat(definition.decide(state, cancel, START)).isEmpty();

        var submitted = new Fact.ActivityCompleted(StepId.of(OrderExecution.SUBMIT), new Done());
        state = definition.evolve(state, submitted, START);
        assertThat(definition.decide(state, submitted, START)).containsExactly(Effects.schedule(OrderExecution.CANCEL, new CancelAtExchange(ORDER_ID)));
    }

    @Test
    void a_cancel_from_the_admin_console_cancels_at_the_exchange() {
        var definition = new OrderExecution();
        var state      = definition.initialState(order(TimeInForce.GTC));
        var submitted  = new Fact.ActivityCompleted(StepId.of(OrderExecution.SUBMIT), new Done());
        state = definition.evolve(state, submitted, START);
        var cancel = new Fact.CancelRequested("operator");
        state = definition.evolve(state, cancel, START);
        assertThat(definition.decide(state, cancel, START)).containsExactly(Effects.schedule(OrderExecution.CANCEL, new CancelAtExchange(ORDER_ID)));
    }

    @Test
    void a_late_fill_after_the_release_is_still_booked() {
        var definition = new OrderExecution();
        var state      = definition.initialState(order(TimeInForce.GTC));
        for (var fact : List.<Fact>of(new Fact.ActivityCompleted(StepId.of(OrderExecution.SUBMIT), new Done()),
                                      new Fact.SignalReceived(closed(OrderStatus.CANCELLED, 0)))) {
            state = definition.evolve(state, fact, START);
        }
        var late = new Fact.SignalReceived(fill("EX-9", 5));
        state = definition.evolve(state, late, START);
        assertThat(definition.decide(state, late, START)).containsExactly(Effects.schedule("book#EX-9", new BookFill(fill("EX-9", 5))));
    }

    private static ShadowRun run(ExecuteOrder order) {
        return ShadowRun.of(new OrderExecution())
                        .startingAt(START)
                        .input(order)
                        .stub(SubmitOrder.class, r -> new Done())
                        .stub(RejectUnreachable.class, r -> new Done())
                        .stub(CancelAtExchange.class, r -> new Done())
                        .stub(BookFill.class, r -> new Done())
                        .stub(ReleaseRemainder.class, r -> new Done());
    }

    private static List<String> steps(ShadowRunResult result) {
        return result.trace().stream()
                     .flatMap(e -> e.effects().stream())
                     .filter(Effect.ScheduleActivity.class::isInstance)
                     .map(e -> ((Effect.ScheduleActivity) e).step().toString())
                     .toList();
    }

    /** The step {@value OrderExecution#SUBMIT}'s retry schedule, from the effect that scheduled it */
    private static RetrySchedule submitRetry(ShadowRunResult result) {
        return result.trace().stream()
                     .flatMap(e -> e.effects().stream())
                     .filter(Effect.ScheduleActivity.class::isInstance)
                     .map(Effect.ScheduleActivity.class::cast)
                     .filter(e -> e.step().is(OrderExecution.SUBMIT))
                     .findFirst()
                     .orElseThrow()
                     .options()
                     .retry();
    }

    static ExecuteOrder order(TimeInForce timeInForce) {
        return order(OrderType.LIMIT, timeInForce);
    }

    static ExecuteOrder order(OrderType type, TimeInForce timeInForce) {
        var limitPrice = type == OrderType.LIMIT ? Money.of("10.00", "USD") : null;
        return new ExecuteOrder(new OrderSubmission(ORDER_ID, InstrumentId.of("ACME"), TradeSide.BUY, type, Quantity.of(100), limitPrice, timeInForce),
                                Duration.ofHours(24), LIMIT_SUBMIT, MARKET_SUBMIT);
    }

    static OrderFilled fill(String executionId, long quantity) {
        return new OrderFilled(ORDER_ID, ACCOUNT, InstrumentId.of("ACME"), TradeSide.BUY, ExecutionId.of(executionId), Quantity.of(quantity), Money.of("10.00", "USD"),
                               LocalDate.of(2030, 1, 7), LocalDate.of(2030, 1, 8), Quantity.of(quantity), Money.of("10.00", "USD"));
    }

    static OrderClosed closed(OrderStatus status, long filled) {
        return new OrderClosed(ORDER_ID, ACCOUNT, InstrumentId.of("ACME"), TradeSide.BUY, status, Quantity.of(filled));
    }
}
