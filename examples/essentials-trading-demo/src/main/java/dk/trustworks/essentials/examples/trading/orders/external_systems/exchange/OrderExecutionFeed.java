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

import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.examples.trading.orders.aggregates.Orders;
import dk.trustworks.essentials.examples.trading.orders.config.*;
import dk.trustworks.essentials.examples.trading.orders.events.*;
import dk.trustworks.essentials.reactive.command.CommandBus;
import org.slf4j.*;
import org.springframework.stereotype.Service;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Drives one {@link OrderExecution} workflow per order from the {@code Orders} stream: {@link OrderPlaced} starts it
 * (workflow id = order id), and the order's {@link OrderFilled}, {@link OrderClosed}, {@link OrderCancelRequested} and
 * {@link OrderExpiryRequested} are handed to it as signals. The inbox delivers one order's events in order on any
 * number of threads, so the workflow sees every fill before the close that follows it.
 * <p>
 * A signal to an instance that has ended, or was never started (an order placed before the workflow took over), is
 * refused by the engine, which would dead-letter the feed's message and block the order's key. So: a fill for an ended
 * or unknown instance is booked directly (a late fill is still booked, design Q-3); a close for an unknown instance
 * releases directly; a cancel for one is ignored, and so is a close for an ended one (it released before it ended, or
 * it failed or was terminated and waits for the operator).
 * <p>
 * The start's input is a function of the event and the configuration: the inbox redelivers an {@code OrderPlaced} whose
 * handling did not commit, and a repeated start with the same input is a no-op.
 */
@OrderExecutionWorkflow
@Service
public class OrderExecutionFeed extends EventLogInboxProcessor {
    public static final String PROCESSOR_NAME = "OrderExecutionFeed";

    private static final Logger                      log   = LoggerFactory.getLogger(OrderExecutionFeed.class);
    private static final Set<WorkflowInstanceStatus> ENDED = EnumSet.of(WorkflowInstanceStatus.COMPLETED, WorkflowInstanceStatus.FAILED, WorkflowInstanceStatus.TERMINATED);

    private final DurableWorkflows          workflows;
    private final CommandBus                commandBus;
    private final OrderExecutionProperties  properties;
    private final OrderProcessingProperties consumers;
    private final OrderForwardingProperties forwarding;

    public OrderExecutionFeed(EventLogProcessorDependencies dependencies, Inboxes inboxes,
                              EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory,
                              OrderExecutionFeedDependencies feedDependencies) {
        super(PROCESSOR_NAME, List.of(Orders.AGGREGATE_TYPE.toString()), dependencies, inboxes, unitOfWorkFactory);
        requireNonNull(feedDependencies, "No feedDependencies provided");
        this.workflows = feedDependencies.workflows();
        this.commandBus = feedDependencies.commandBus();
        this.properties = feedDependencies.properties();
        this.consumers = feedDependencies.consumers();
        this.forwarding = feedDependencies.forwarding();
    }

    /** The router's consumer count: one order's events stay in order on any number of threads */
    @Override
    protected int numberOfParallelInboxMessageConsumers() {
        return consumers.getExchangeRouter();
    }

    @Override
    protected int forwardPageSize() {
        return forwarding.getBatchSize();
    }

    @MessageHandler
    void on(OrderPlaced e) {
        workflows.start(OrderExecution.class, idOf(e.orderId()), input(e, properties));
    }

    /** @return the workflow's input for {@code e}: the order and the configured timings */
    static OrderExecution.ExecuteOrder input(OrderPlaced e, OrderExecutionProperties properties) {
        return new OrderExecution.ExecuteOrder(OrderSubmission.of(e), properties.getDaySafetyNet(),
                                               new OrderExecution.SubmitBudget(properties.getSubmitInitialBackoff(), properties.getSubmitMaxBackoff(),
                                                                               properties.getSubmitAttempts()),
                                               new OrderExecution.SubmitBudget(properties.getMarketSubmitInitialBackoff(), properties.getMarketSubmitMaxBackoff(),
                                                                               properties.getMarketSubmitAttempts()));
    }

    @MessageHandler
    void on(OrderFilled e) {
        if (running(e.orderId()).isPresent()) {
            workflows.signal(OrderExecution.class, idOf(e.orderId()), e);
        } else {
            log.debug("Order '{}' has no running OrderExecution: booking fill '{}' directly", e.orderId(), e.executionId());
            commandBus.send(OrderExecutionActivities.bookTrade(e));
        }
    }

    @MessageHandler
    void on(OrderClosed e) {
        var status = workflows.status(OrderExecution.NAME, idOf(e.orderId()));
        if (status.isEmpty()) {
            commandBus.send(OrderExecutionActivities.release(e));
        } else if (!ENDED.contains(status.get().status())) {
            workflows.signal(OrderExecution.class, idOf(e.orderId()), e);
        }
    }

    @MessageHandler
    void on(OrderCancelRequested e) {
        running(e.orderId()).ifPresent(id -> workflows.signal(OrderExecution.class, id, e));
    }

    @MessageHandler
    void on(OrderExpiryRequested e) {
        running(e.orderId()).ifPresent(id -> workflows.signal(OrderExecution.class, id, e));
    }

    private Optional<WorkflowId> running(dk.trustworks.essentials.examples.trading.orders.types.OrderId orderId) {
        var id = idOf(orderId);
        return workflows.status(OrderExecution.NAME, id)
                        .filter(s -> !ENDED.contains(s.status()))
                        .map(s -> id);
    }

    private static WorkflowId idOf(dk.trustworks.essentials.examples.trading.orders.types.OrderId orderId) {
        return WorkflowId.of(orderId.toString());
    }

    /**
     * What the feed needs beside the processor's own dependencies, as one Spring bean.
     */
    @OrderExecutionWorkflow
    @org.springframework.stereotype.Component
    public record OrderExecutionFeedDependencies(DurableWorkflows workflows, CommandBus commandBus, OrderExecutionProperties properties,
                                                 OrderProcessingProperties consumers, OrderForwardingProperties forwarding) {
        public OrderExecutionFeedDependencies {
            requireNonNull(workflows, "No workflows provided");
            requireNonNull(commandBus, "No commandBus provided");
            requireNonNull(properties, "No properties provided");
            requireNonNull(consumers, "No consumers provided");
            requireNonNull(forwarding, "No forwarding provided");
        }
    }
}
