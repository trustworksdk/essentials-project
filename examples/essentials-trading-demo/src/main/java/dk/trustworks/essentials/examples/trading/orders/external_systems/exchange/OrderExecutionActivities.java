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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.trading.accounts.types.*;
import dk.trustworks.essentials.examples.trading.accounts.use_cases.book_trade.BookTrade;
import dk.trustworks.essentials.examples.trading.accounts.use_cases.release_hold.ReleaseHold;
import dk.trustworks.essentials.examples.trading.accounts.use_cases.release_shares.ReleaseShares;
import dk.trustworks.essentials.examples.trading.orders.aggregates.Orders;
import dk.trustworks.essentials.examples.trading.orders.external_systems.exchange.OrderExecution.*;
import dk.trustworks.essentials.examples.trading.orders.use_cases.record_exchange_answer.RecordExchangeAnswer;
import dk.trustworks.essentials.reactive.command.CommandBus;
import org.slf4j.*;
import org.springframework.stereotype.Component;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The {@link OrderExecution} workflow's activities: the real work, against the configured {@link ExchangeGateway} (the
 * exchange-simulator under {@code simulators}, the stub otherwise) and the accounts ledger. Every one is external
 * ({@code transactional = false}): it runs with no unit of work, so a blocking exchange call holds no connection, and
 * each write opens a short unit of work of its own. All are idempotent, so a retried attempt adds nothing: the gateway
 * answers a known {@code orderId} as before, the reports inbox's commands are facts the order applies once, and the
 * ledger's commands are keyed by execution, hold and reservation id ({@code HoldId} = {@code ReservationId} = {@code OrderId}).
 */
public final class OrderExecutionActivities {
    private OrderExecutionActivities() {
    }

    /**
     * Submits the order and queues the exchange's synchronous answer in {@link ExchangeReports}.
     * {@link ExchangeUnavailableException} propagates, so the engine retries it on the workflow's schedule - the
     * attempts, their errors and the next retry show on the instance in the admin console.
     */
    @Component
    @OrderExecutionWorkflow
    @WorkflowActivity(value = "OrderExecution.Submit", maxConcurrent = 64)
    public static class SubmitActivity implements Activity<SubmitOrder, Done> {
        private static final Logger log = LoggerFactory.getLogger(SubmitActivity.class);

        private final ExchangeGateway gateway;
        private final ExchangeReports reports;

        public SubmitActivity(ExchangeGateway gateway, ExchangeReports reports) {
            this.gateway = requireNonNull(gateway, "No gateway provided");
            this.reports = requireNonNull(reports, "No reports provided");
        }

        @Override
        public Done execute(SubmitOrder request, ActivityContext ctx) {
            var orderId = request.submission().orderId();
            var result  = gateway.submit(request.submission());
            if (result.isRejected()) {
                log.debug("Exchange rejected order '{}': {}", orderId, result.rejectReason());
                reports.received(RecordExchangeAnswer.rejected(orderId, result.rejectReason()));
            } else {
                reports.received(RecordExchangeAnswer.submitted(orderId, result.exchangeOrderId()));
            }
            return new Done();
        }
    }

    /**
     * The submission gave up on an unreachable exchange: the order is rejected
     * {@value ExchangeOrderRouter#EXCHANGE_UNAVAILABLE}. Should the exchange have taken it after all, its fills still
     * arrive and are booked (design Q-3).
     */
    @Component
    @OrderExecutionWorkflow
    @WorkflowActivity("OrderExecution.RejectUnreachable")
    public static class RejectUnreachableActivity implements Activity<RejectUnreachable, Done> {
        private static final Logger log = LoggerFactory.getLogger(RejectUnreachableActivity.class);

        private final ExchangeReports reports;

        public RejectUnreachableActivity(ExchangeReports reports) {
            this.reports = requireNonNull(reports, "No reports provided");
        }

        @Override
        public Done execute(RejectUnreachable request, ActivityContext ctx) {
            log.warn("Exchange unavailable for order '{}' after every submission attempt; rejecting it {}", request.orderId(), ExchangeOrderRouter.EXCHANGE_UNAVAILABLE);
            reports.received(RecordExchangeAnswer.rejected(request.orderId(), ExchangeOrderRouter.EXCHANGE_UNAVAILABLE));
            return new Done();
        }
    }

    /**
     * Cancels at the exchange by our order id. An order that closed meanwhile (filled, rejected) is let go.
     */
    @Component
    @OrderExecutionWorkflow
    @WorkflowActivity(value = "OrderExecution.CancelAtExchange", maxConcurrent = 64)
    public static class CancelAtExchangeActivity implements Activity<CancelAtExchange, Done> {
        private final ExchangeGateway                                             gateway;
        private final Orders                                                      orders;
        private final EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory;

        public CancelAtExchangeActivity(ExchangeGateway gateway, Orders orders, EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory) {
            this.gateway = requireNonNull(gateway, "No gateway provided");
            this.orders = requireNonNull(orders, "No orders provided");
            this.unitOfWorkFactory = requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided");
        }

        @Override
        public Done execute(CancelAtExchange request, ActivityContext ctx) {
            var status = unitOfWorkFactory.withUnitOfWork(() -> orders.statusOf(request.orderId()))
                                          .orElseThrow(() -> new IllegalStateException("Order '" + request.orderId() + "' not found"));
            if (!status.isTerminal()) {
                gateway.cancel(request.orderId());
            }
            return new Done();
        }
    }

    /**
     * Books one fill on the order's account, against its hold (buy) or reservation (sell).
     */
    @Component
    @OrderExecutionWorkflow
    @WorkflowActivity(value = "OrderExecution.BookFill", maxConcurrent = 64)
    public static class BookFillActivity implements Activity<BookFill, Done> {
        private final CommandBus commandBus;

        public BookFillActivity(CommandBus commandBus) {
            this.commandBus = requireNonNull(commandBus, "No commandBus provided");
        }

        @Override
        public Done execute(BookFill request, ActivityContext ctx) {
            commandBus.send(bookTrade(request.fill()));
            return new Done();
        }
    }

    /**
     * Releases what is left of the order's hold (buy) or reservation (sell) once it has closed.
     */
    @Component
    @OrderExecutionWorkflow
    @WorkflowActivity(value = "OrderExecution.ReleaseRemainder", maxConcurrent = 64)
    public static class ReleaseRemainderActivity implements Activity<ReleaseRemainder, Done> {
        private final CommandBus commandBus;

        public ReleaseRemainderActivity(CommandBus commandBus) {
            this.commandBus = requireNonNull(commandBus, "No commandBus provided");
        }

        @Override
        public Done execute(ReleaseRemainder request, ActivityContext ctx) {
            commandBus.send(release(request.closed()));
            return new Done();
        }
    }

    /** {@code BookTrade} for one fill: {@code HoldId} = {@code ReservationId} = {@code OrderId} */
    static BookTrade bookTrade(dk.trustworks.essentials.examples.trading.orders.events.OrderFilled e) {
        var buy = e.side() == TradeSide.BUY;
        return new BookTrade(e.accountId(), e.executionId(), e.instrumentId(), e.side(), e.quantity(), e.price(), e.tradeDate(), e.settlementDate(),
                             buy ? HoldId.of(e.orderId()) : null,
                             buy ? null : ReservationId.of(e.orderId()));
    }

    /** {@code ReleaseHold} (buy) or {@code ReleaseShares} (sell) for a closed order */
    static Object release(dk.trustworks.essentials.examples.trading.orders.events.OrderClosed e) {
        return e.side() == TradeSide.BUY
               ? new ReleaseHold(e.accountId(), HoldId.of(e.orderId()))
               : new ReleaseShares(e.accountId(), ReservationId.of(e.orderId()));
    }
}
