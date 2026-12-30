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

import dk.trustworks.essentials.components.workflows.activity.*;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;

/**
 * E2's activities as transactional stubs: each writes one {@code effects} row through the transition's unit of work and
 * returns the stub result.
 */
final class TradingActivities {
    private TradingActivities() {
    }

    @WorkflowActivity(value = "Trading.HoldFunds", transactional = true)
    static final class HoldFundsActivity implements Activity<HoldFunds, Reserved> {
        @Override
        public Reserved execute(HoldFunds request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.accountId() + ":" + request.amount());
            return new Reserved("res-" + ctx.workflowId());
        }
    }

    @WorkflowActivity(value = "Trading.ReserveShares", transactional = true)
    static final class ReserveSharesActivity implements Activity<ReserveShares, Reserved> {
        @Override
        public Reserved execute(ReserveShares request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.instrument() + ":" + request.quantity());
            return new Reserved("res-" + ctx.workflowId());
        }
    }

    @WorkflowActivity(value = "Trading.SubmitToExchange", transactional = true)
    static final class SubmitActivity implements Activity<SubmitToExchange, Submitted> {
        @Override
        public Submitted execute(SubmitToExchange request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.orderId());
            return new Submitted("x-" + request.orderId());
        }
    }

    @WorkflowActivity(value = "Trading.ReleaseReservation", transactional = true)
    static final class ReleaseActivity implements Activity<ReleaseReservation, Done> {
        @Override
        public Done execute(ReleaseReservation request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.reservationId() + ":" + request.unfilledQuantity());
            return new Done();
        }
    }

    @WorkflowActivity(value = "Trading.RejectLateFill", transactional = true)
    static final class RejectLateFillActivity implements Activity<RejectLateFill, Done> {
        @Override
        public Done execute(RejectLateFill request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.fillId());
            return new Done();
        }
    }

    @WorkflowActivity(value = "Trading.Settle", transactional = true)
    static final class SettleActivity implements Activity<Settle, Done> {
        @Override
        public Done execute(Settle request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.orderId() + ":" + request.filledQuantity() + ":" + request.notional());
            return new Done();
        }
    }

    static dk.trustworks.essentials.components.workflows.WorkflowRegistry register(dk.trustworks.essentials.components.workflows.WorkflowRegistry registry) {
        return registry.registerActivity(new HoldFundsActivity())
                       .registerActivity(new ReserveSharesActivity())
                       .registerActivity(new SubmitActivity())
                       .registerActivity(new ReleaseActivity())
                       .registerActivity(new RejectLateFillActivity())
                       .registerActivity(new SettleActivity());
    }
}
