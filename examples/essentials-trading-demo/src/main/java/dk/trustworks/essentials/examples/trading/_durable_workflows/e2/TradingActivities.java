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
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.*;
import org.slf4j.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import static dk.trustworks.essentials.examples.trading._durable_workflows.StepJournal.Mode.E2;
import static dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * E2's activities as transactional stubs, as in the module's {@code AbstractOrderLifecycleIT}: each records its step in
 * {@link StepJournal} through the transition's transaction and returns the stub result. The workflow id is the order id.
 * The demo's real order flow does the real work (holds, submission, booking) beside them; these only give E2 the steps
 * to run. Submit fills a {@link GateFills#GATE_PREFIX} order in full after it commits.
 */
public final class TradingActivities {
    private TradingActivities() {
    }

    @Component
    @WorkflowGate
    @WorkflowActivity(value = "Trading.HoldFunds", transactional = true)
    public static class HoldFundsActivity implements Activity<HoldFunds, Reserved> {
        private final StepJournal journal;

        public HoldFundsActivity(StepJournal journal) {
            this.journal = requireNonNull(journal, "No journal provided");
        }

        @Override
        public Reserved execute(HoldFunds request, ActivityContext ctx) {
            journal.record(ctx.workflowId().toString(), E2, ctx.stepId().toString());
            return new Reserved("res-" + ctx.workflowId());
        }
    }

    @Component
    @WorkflowGate
    @WorkflowActivity(value = "Trading.ReserveShares", transactional = true)
    public static class ReserveSharesActivity implements Activity<ReserveShares, Reserved> {
        private final StepJournal journal;

        public ReserveSharesActivity(StepJournal journal) {
            this.journal = requireNonNull(journal, "No journal provided");
        }

        @Override
        public Reserved execute(ReserveShares request, ActivityContext ctx) {
            journal.record(ctx.workflowId().toString(), E2, ctx.stepId().toString());
            return new Reserved("res-" + ctx.workflowId());
        }
    }

    @Component
    @WorkflowGate
    @WorkflowActivity(value = "Trading.SubmitToExchange", transactional = true)
    public static class SubmitActivity implements Activity<SubmitToExchange, Submitted> {
        private static final Logger log = LoggerFactory.getLogger(SubmitActivity.class);

        private final StepJournal                     journal;
        private final GateFills                       fills;
        private final ObjectProvider<DurableWorkflows> workflows;

        public SubmitActivity(StepJournal journal, GateFills fills, ObjectProvider<DurableWorkflows> workflows) {
            this.journal = requireNonNull(journal, "No journal provided");
            this.fills = requireNonNull(fills, "No fills provided");
            this.workflows = requireNonNull(workflows, "No workflows provided");
        }

        @Override
        public Submitted execute(SubmitToExchange request, ActivityContext ctx) {
            journal.record(request.orderId(), E2, ctx.stepId().toString());
            if (GateFills.selfFilled(request.orderId())) {
                var fill = new Fill("f-" + request.orderId(), request.quantity(), request.limitPrice());
                fills.afterCommit(() -> {
                    try {
                        workflows.getObject().signal(OrderLifecycle.class, WorkflowId.of(request.orderId()), fill);
                    } catch (RuntimeException e) {
                        log.error("Fill of '{}' failed", request.orderId(), e);
                    }
                });
            }
            return new Submitted("x-" + request.orderId());
        }
    }

    @Component
    @WorkflowGate
    @WorkflowActivity(value = "Trading.ReleaseReservation", transactional = true)
    public static class ReleaseActivity implements Activity<ReleaseReservation, Done> {
        private final StepJournal journal;

        public ReleaseActivity(StepJournal journal) {
            this.journal = requireNonNull(journal, "No journal provided");
        }

        @Override
        public Done execute(ReleaseReservation request, ActivityContext ctx) {
            journal.record(ctx.workflowId().toString(), E2, ctx.stepId().toString());
            return new Done();
        }
    }

    @Component
    @WorkflowGate
    @WorkflowActivity(value = "Trading.RejectLateFill", transactional = true)
    public static class RejectLateFillActivity implements Activity<RejectLateFill, Done> {
        private final StepJournal journal;

        public RejectLateFillActivity(StepJournal journal) {
            this.journal = requireNonNull(journal, "No journal provided");
        }

        @Override
        public Done execute(RejectLateFill request, ActivityContext ctx) {
            journal.record(ctx.workflowId().toString(), E2, "reject-late-fill");
            return new Done();
        }
    }

    @Component
    @WorkflowGate
    @WorkflowActivity(value = "Trading.Settle", transactional = true)
    public static class SettleActivity implements Activity<Settle, Done> {
        private final StepJournal journal;

        public SettleActivity(StepJournal journal) {
            this.journal = requireNonNull(journal, "No journal provided");
        }

        @Override
        public Done execute(Settle request, ActivityContext ctx) {
            journal.record(request.orderId(), E2, ctx.stepId().toString());
            return new Done();
        }
    }
}
