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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * E2's side of the gate: one {@link OrderLifecycle} workflow per order, the order id as the workflow id.
 * <p>
 * <b>Start version.</b> Both {@link OrderLifecycle} (version 1) and {@link OrderLifecycleV2} are registered, and a start
 * by definition class would start on the highest registered version. A new order instead starts on
 * {@code trading-demo.workflows.start-version} (default 1), so running orders stay on version 1 until an operator
 * upgrades them from the admin console's Workflows page (shadow with version 2, Check upgrade, Upgrade all). Set it to 2
 * to start new orders on version 2, as a deployment would once its running instances are upgraded.
 */
@WorkflowGate
@Component
public class E2OrderProcesses implements OrderProcesses {
    public static final WorkflowName NAME = WorkflowName.of("OrderLifecycle");

    private final DurableWorkflows workflows;
    private final WorkflowType     startType;

    public E2OrderProcesses(DurableWorkflows workflows,
                            @Value("${trading-demo.workflows.start-version:1}") int startVersion) {
        this.workflows = requireNonNull(workflows, "No workflows provided");
        requireTrue(startVersion >= 1, "trading-demo.workflows.start-version must be 1 or higher, was " + startVersion);
        this.startType = new WorkflowType(NAME, startVersion);
    }

    /** @return the version a new order's workflow starts on ({@code trading-demo.workflows.start-version}) */
    public WorkflowType startType() {
        return startType;
    }

    @Override
    public StepJournal.Mode mode() {
        return StepJournal.Mode.E2;
    }

    @Override
    public void start(PlaceOrder order) {
        workflows.start(startType, WorkflowId.of(order.orderId()), order);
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
