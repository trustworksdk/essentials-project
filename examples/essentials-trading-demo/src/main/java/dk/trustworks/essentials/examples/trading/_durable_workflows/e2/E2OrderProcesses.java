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
import dk.trustworks.essentials.examples.trading._durable_workflows.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import org.springframework.stereotype.Component;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * E2's side of the gate: one {@link OrderLifecycle} workflow per order, the order id as the workflow id.
 */
@WorkflowGate
@Component
public class E2OrderProcesses implements OrderProcesses {
    public static final WorkflowName NAME = WorkflowName.of("OrderLifecycle");

    private final DurableWorkflows workflows;

    public E2OrderProcesses(DurableWorkflows workflows) {
        this.workflows = requireNonNull(workflows, "No workflows provided");
    }

    @Override
    public StepJournal.Mode mode() {
        return StepJournal.Mode.E2;
    }

    @Override
    public void start(PlaceOrder order) {
        workflows.start(OrderLifecycle.class, WorkflowId.of(order.orderId()), order);
    }

    @Override
    /**
     * A fill for an order whose process has ended is dropped: the process's business day is the compressed clock's
     * ({@code day-close-after}), so the real order flow keeps filling a resting order after its process settled or
     * expired. A signal to an ended instance is refused, and the feed would dead-letter it and block the order's key.
     */
    public void fill(String orderId, Fill fill) {
        var id = WorkflowId.of(orderId);
        if (workflows.status(NAME, id).map(s -> ENDED.contains(s.status())).orElse(false)) {
            return;
        }
        workflows.signal(OrderLifecycle.class, id, fill);
    }

    private static final Set<WorkflowInstanceStatus> ENDED = EnumSet.of(WorkflowInstanceStatus.COMPLETED, WorkflowInstanceStatus.FAILED, WorkflowInstanceStatus.TERMINATED);

    @Override
    public boolean owns(String orderId) {
        return workflows.status(NAME, WorkflowId.of(orderId)).isPresent();
    }
}
