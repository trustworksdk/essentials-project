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

package dk.trustworks.essentials.examples.trading._durable_workflows.e2;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.Fact.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;

/**
 * E2, the trading demo's order and settlement lifecycle, in the Decider form: reserve, submit, fills, expiry at the
 * business-day close, settlement at T+2. Late fills after the close are rejected under a step id derived from the
 * fill id, so the id is deterministic.
 * <p>
 * This class is version 1. {@link OrderLifecycleV2} is version 2, which behaves the same under clearer names for the
 * submit step and the close timer ({@link OrderLifecycleV1ToV2} renames them); each version is its own class, as
 * the registry refuses one class registered for two versions (G87).
 * <p>
 * A copy of the durable-workflows module's E2 specification (its test sources, package
 * {@code dk.trustworks.essentials.components.workflows.examples.trading}), run here by phase 11's performance gate. The
 * module must not depend on the demo, so the two are kept in step by hand: change the specification first.
 */
public class OrderLifecycle implements WorkflowDefinition<PlaceOrder, OrderLifecycle.State> {
    private final int    version;
    private final String submitStep;
    private final String dayCloseTimer;

    public record State(PlaceOrder order, String reservationId, long filled, BigDecimal notional, boolean closed) {
        State withFill(Fill fill) {
            return new State(order, reservationId, filled + fill.quantity(),
                             notional.add(fill.price().multiply(BigDecimal.valueOf(fill.quantity()))), closed);
        }

        boolean fullyFilled() {
            return filled >= order.quantity();
        }
    }

    /** Version 1: step {@code submit}, timer {@code day-close} */
    public OrderLifecycle() {
        this(1, "submit", "day-close");
    }

    /**
     * @param version       the version this class is
     * @param submitStep    the id of the step that submits the order to the exchange
     * @param dayCloseTimer the id of the timer that fires at the business-day close
     */
    OrderLifecycle(int version, String submitStep, String dayCloseTimer) {
        this.version = version;
        this.submitStep = submitStep;
        this.dayCloseTimer = dayCloseTimer;
    }

    @Override
    public WorkflowType type() {
        return WorkflowType.of("OrderLifecycle", version);
    }

    @Override
    public State initialState(PlaceOrder order) {
        return new State(order, null, 0, BigDecimal.ZERO, false);
    }

    @Override
    public State evolve(State s, Fact fact, Instant at) {
        return switch (fact) {
            case ActivityCompleted(var step, Reserved r) -> new State(s.order(), r.reservationId(), s.filled(), s.notional(), s.closed());
            case SignalReceived(Fill f) when !s.closed() -> s.withFill(f);
            case TimerFired(var timer) when timer.is(dayCloseTimer) ->
                    new State(s.order(), s.reservationId(), s.filled(), s.notional(), true);
            default -> s;
        };
    }

    @Override
    public List<Effect> decide(State s, Fact fact, Instant at) {
        var order = s.order();
        return switch (fact) {
            case Started _ -> List.of(order.side() == Side.SELL
                                      ? schedule("reserve", new ReserveShares(order.accountId(), order.instrument(), order.quantity()))
                                      : schedule("reserve", new HoldFunds(order.accountId(), order.limitPrice().multiply(BigDecimal.valueOf(order.quantity())))));
            case ActivityCompleted(var step, Reserved _) -> List.of(
                    schedule(submitStep, new SubmitToExchange(order.orderId(), order.instrument(), order.side(), order.quantity(), order.limitPrice())),
                    startTimer(dayCloseTimer, Duration.between(at, order.closesAt())));
            case SignalReceived(Fill f) when s.closed() -> List.of(schedule("reject-late-fill#" + f.fillId(), new RejectLateFill(f.fillId())));
            case SignalReceived(Fill _) when s.fullyFilled() -> List.of(
                    cancelTimer(dayCloseTimer),
                    startTimer("settlement", Duration.between(at, order.settlesAt())));
            case TimerFired(var timer) when timer.is(dayCloseTimer) -> s.filled() == 0
                    ? List.of(schedule("release", new ReleaseReservation(s.reservationId(), order.quantity())))
                    : List.of(schedule("release", new ReleaseReservation(s.reservationId(), order.quantity() - s.filled())),
                              startTimer("settlement", Duration.between(at, order.settlesAt())));
            case TimerFired(var timer) when timer.is("settlement") ->
                    List.of(schedule("settle", new Settle(order.orderId(), s.filled(), s.notional())));
            case ActivityCompleted(var step, Done _) when step.is("settle") ->
                    List.of(complete(new OrderResult(OrderOutcome.SETTLED, s.filled())));
            case ActivityCompleted(var step, Done _) when step.is("release") && s.filled() == 0 ->
                    List.of(complete(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
            case ActivityFailed(var step, var failure) -> List.of(fail("step " + step + " failed: " + failure.message()));
            default -> List.of();
        };
    }
}
