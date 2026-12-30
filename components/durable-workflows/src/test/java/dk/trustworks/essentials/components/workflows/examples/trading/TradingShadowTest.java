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

import dk.trustworks.essentials.components.workflows.shadow.*;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.time.*;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * E2 as a specification: written against the phase-0 API. The Decider form runs in phase 1, the step DSL in phase 2.
 */
class TradingShadowTest {
    static final Instant START = Instant.parse("2026-12-14T09:00:00Z");
    static final PlaceOrder ORDER = new PlaceOrder("o-1", "a-1", "NOVO-B", Side.BUY, 100, new BigDecimal("10.00"),
                                                   START.plus(Duration.ofHours(8)), START.plus(Duration.ofDays(2)));

    @Test
    void a_fully_filled_order_settles_at_t_plus_2() {
        var result = ShadowRun.of(new OrderLifecycle())
                              .startingAt(START)
                              .input(ORDER)
                              .stub(HoldFunds.class, r -> new Reserved("res-1"))
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(Settle.class, r -> new Done())
                              .signal(Duration.ofHours(1), new Fill("f-1", 60, new BigDecimal("10.00")))
                              .signal(Duration.ofHours(2), new Fill("f-2", 40, new BigDecimal("9.50")))
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.SETTLED, 100)));
    }

    @Test
    void an_unfilled_order_expires_at_the_close_and_releases_its_hold() {
        var result = ShadowRun.of(new OrderLifecycle())
                              .startingAt(START)
                              .input(ORDER)
                              .stub(HoldFunds.class, r -> new Reserved("res-1"))
                              .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
    }

    @Test
    void a_bank_return_after_payout_credits_the_account() {
        var result = ShadowRun.of(new Withdrawal())
                              .input(new Withdraw("w-1", "a-1", new BigDecimal("50.00"), "DK00"))
                              .stub(HoldForWithdrawal.class, r -> new Reserved("res-1"))
                              .stub(PayOut.class, r -> new PaidOut("p-1"))
                              .stub(CreditReturn.class, r -> new Done())
                              .signal(Duration.ofDays(3), new BankReturned("p-1", "account closed"))
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(WithdrawalOutcome.RETURNED));
    }

    /**
     * Phase 8: E2 run from history snapshots (every 1 to 13 entries, read back from JSON) gives the same outcome and
     * trace as from the full history. OrderLifecycle keeps the default {@code snapshotState() == false}, so the run
     * opts it in through a delegating definition.
     */
    @Test
    void snapshots_do_not_change_either_scenario() {
        java.util.List<java.util.function.Function<dk.trustworks.essentials.components.workflows.WorkflowDefinition<PlaceOrder, ?>, ShadowRun>> scenarios = java.util.List.of(
                definition -> ShadowRun.of(definition).startingAt(START).input(ORDER)
                                       .stub(HoldFunds.class, r -> new Reserved("res-1"))
                                       .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                                       .stub(Settle.class, r -> new Done())
                                       .signal(Duration.ofHours(1), new Fill("f-1", 60, new BigDecimal("10.00")))
                                       .signal(Duration.ofHours(2), new Fill("f-2", 40, new BigDecimal("9.50"))),
                definition -> ShadowRun.of(definition).startingAt(START).input(ORDER)
                                       .stub(HoldFunds.class, r -> new Reserved("res-1"))
                                       .stub(SubmitToExchange.class, r -> new Submitted("x-1"))
                                       .stub(ReleaseReservation.class, r -> new Done()));
        for (var scenario : scenarios) {
            var full = scenario.apply(new OrderLifecycle()).run();
            for (int every : new int[]{1, 2, 3, 5, 8, 13}) {
                var snapshotted = scenario.apply(new Snapshotted<>(new OrderLifecycle())).snapshotEvery(every).run();
                assertThat(snapshotted.outcome()).as("snapshot every %d", every).isEqualTo(full.outcome());
                assertThat(snapshotted.trace()).as("snapshot every %d", every).isEqualTo(full.trace());
            }
        }
    }

    /** A definition with {@code snapshotState()} turned on */
    record Snapshotted<I, S>(dk.trustworks.essentials.components.workflows.WorkflowDefinition<I, S> delegate)
            implements dk.trustworks.essentials.components.workflows.WorkflowDefinition<I, S> {
        @Override
        public dk.trustworks.essentials.components.workflows.WorkflowType type() {
            return delegate.type();
        }

        @Override
        public S initialState(I input) {
            return delegate.initialState(input);
        }

        @Override
        public S initialState(dk.trustworks.essentials.components.workflows.WorkflowId id, I input) {
            return delegate.initialState(id, input);
        }

        @Override
        public S evolve(S state, dk.trustworks.essentials.components.workflows.Fact fact, Instant at) {
            return delegate.evolve(state, fact, at);
        }

        @Override
        public java.util.List<dk.trustworks.essentials.components.workflows.Effect> decide(S state, dk.trustworks.essentials.components.workflows.Fact fact, Instant at) {
            return delegate.decide(state, fact, at);
        }

        @Override
        public boolean snapshotState() {
            return true;
        }
    }
}
