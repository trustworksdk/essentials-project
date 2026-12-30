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

package dk.trustworks.essentials.examples.trading._durable_workflows.baseline;

import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.*;
import java.util.Optional;

import static dk.trustworks.essentials.examples.trading._durable_workflows.StepJournal.Mode.BASELINE;
import static dk.trustworks.essentials.examples.trading._durable_workflows.baseline.BaselineOrderProcesses.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The baseline's queue handlers, one per message, each in the queue's unit of work: lock the order's row, check the
 * step is still due (a message can be delivered again), do the step and enqueue what follows. The decisions mirror
 * {@code e2.OrderLifecycle#decide}: a full fill cancels the day-close timer and starts settlement; the close releases
 * what is unfilled and starts settlement when anything filled; a fill after the close is rejected.
 */
public class OrderProcessHandlers extends PatternMatchingQueuedMessageHandler {
    public record Reserve(String orderId) {}

    public record Submit(String orderId) {}

    public record FillReceived(String orderId, String fillId, long quantity, BigDecimal price) {}

    public record DayCloseDue(String orderId) {}

    public record SettlementDue(String orderId) {}

    public record SettleOrder(String orderId) {}

    public record ReleaseUnfilled(String orderId) {}

    public record RejectFill(String orderId, String fillId) {}

    record Row(String orderId, long quantity, BigDecimal limitPrice, Instant closesAt, Instant settlesAt, String reservationId,
               boolean submitted, long filled, boolean closed, boolean dayClosePending, boolean settlementPending, String outcome) {}

    private final DurableQueues       queues;
    private final JdbcTemplate        jdbc;
    private final TransactionTemplate tx;
    private final StepJournal         journal;
    private final GateFills           fills;

    OrderProcessHandlers(DurableQueues queues, JdbcTemplate jdbc, TransactionTemplate tx, StepJournal journal, GateFills fills) {
        this.queues = requireNonNull(queues, "No queues provided");
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
        this.tx = requireNonNull(tx, "No tx provided");
        this.journal = requireNonNull(journal, "No journal provided");
        this.fills = requireNonNull(fills, "No fills provided");
    }

    /**
     * Every message in a transaction of its own, as E2 runs every transition in one: the shard-owned queue engine hands
     * a message over outside any transaction (on {@code PostgresqlDurableQueues} this joins the queue's own), and without
     * it the row lock, the updates and the follow-up messages would each commit alone.
     */
    @Override
    public void handle(QueuedMessage queuedMessage) {
        tx.executeWithoutResult(status -> super.handle(queuedMessage));
    }

    /** A signal from outside: queued, as E2 takes a signal in its own transition */
    void fill(String orderId, Fill fill) {
        tx.executeWithoutResult(status -> enqueue(new FillReceived(orderId, fill.fillId(), fill.quantity(), fill.price())));
    }

    @MessageHandler
    void on(Reserve m) {
        lock(m.orderId()).filter(r -> r.reservationId() == null && r.outcome() == null).ifPresent(r -> {
            journal.record(r.orderId(), BASELINE, "reserve");
            jdbc.update("UPDATE " + TABLE + " SET reservation_id = ?, day_close_pending = true, updated_at = clock_timestamp() WHERE order_id = ?",
                        "res-" + r.orderId(), r.orderId());
            enqueue(new Submit(r.orderId()));
            enqueue(new DayCloseDue(r.orderId()), Duration.between(Instant.now(), r.closesAt()));
        });
    }

    @MessageHandler
    void on(Submit m) {
        lock(m.orderId()).filter(r -> !r.submitted() && r.outcome() == null).ifPresent(r -> {
            journal.record(r.orderId(), BASELINE, "submit");
            jdbc.update("UPDATE " + TABLE + " SET submitted = true, updated_at = clock_timestamp() WHERE order_id = ?", r.orderId());
            if (GateFills.selfFilled(r.orderId())) {
                var fill = new Fill("f-" + r.orderId(), r.quantity(), r.limitPrice());
                fills.afterCommit(() -> fill(r.orderId(), fill));
            }
        });
    }

    @MessageHandler
    void on(FillReceived m) {
        lock(m.orderId()).filter(r -> r.outcome() == null).ifPresent(r -> {
            if (r.closed()) {
                enqueue(new RejectFill(r.orderId(), m.fillId()));
                return;
            }
            var filled          = r.filled() + m.quantity();
            var fullyFilled     = filled >= r.quantity();
            var startSettlement = fullyFilled && !r.settlementPending();
            jdbc.update("UPDATE " + TABLE + " SET filled = ?, notional = notional + ?, day_close_pending = day_close_pending AND NOT ?," +
                                " settlement_pending = settlement_pending OR ?, updated_at = clock_timestamp() WHERE order_id = ?",
                        filled, notional(m.price(), m.quantity()), fullyFilled, startSettlement, r.orderId());
            if (startSettlement) {
                enqueue(new SettlementDue(r.orderId()), Duration.between(Instant.now(), r.settlesAt()));
            }
        });
    }

    @MessageHandler
    void on(DayCloseDue m) {
        lock(m.orderId()).filter(r -> r.dayClosePending() && r.outcome() == null).ifPresent(r -> {
            var startSettlement = r.filled() > 0 && !r.settlementPending();
            jdbc.update("UPDATE " + TABLE + " SET closed = true, day_close_pending = false, settlement_pending = settlement_pending OR ?," +
                                " updated_at = clock_timestamp() WHERE order_id = ?", startSettlement, r.orderId());
            enqueue(new ReleaseUnfilled(r.orderId()));
            if (startSettlement) {
                enqueue(new SettlementDue(r.orderId()), Duration.between(Instant.now(), r.settlesAt()));
            }
        });
    }

    @MessageHandler
    void on(ReleaseUnfilled m) {
        lock(m.orderId()).filter(r -> r.outcome() == null).ifPresent(r -> {
            journal.record(r.orderId(), BASELINE, "release");
            if (r.filled() == 0) {
                jdbc.update("UPDATE " + TABLE + " SET outcome = ?, updated_at = clock_timestamp() WHERE order_id = ?",
                            OrderOutcome.EXPIRED_UNFILLED.name(), r.orderId());
            }
        });
    }

    @MessageHandler
    void on(SettlementDue m) {
        lock(m.orderId()).filter(r -> r.settlementPending() && r.outcome() == null).ifPresent(r -> {
            jdbc.update("UPDATE " + TABLE + " SET settlement_pending = false, updated_at = clock_timestamp() WHERE order_id = ?", r.orderId());
            enqueue(new SettleOrder(r.orderId()));
        });
    }

    @MessageHandler
    void on(SettleOrder m) {
        lock(m.orderId()).filter(r -> r.outcome() == null).ifPresent(r -> {
            journal.record(r.orderId(), BASELINE, "settle");
            jdbc.update("UPDATE " + TABLE + " SET outcome = ?, updated_at = clock_timestamp() WHERE order_id = ?",
                        OrderOutcome.SETTLED.name(), r.orderId());
        });
    }

    @MessageHandler
    void on(RejectFill m) {
        journal.record(m.orderId(), BASELINE, "reject-late-fill#" + m.fillId());
    }

    private Optional<Row> lock(String orderId) {
        return jdbc.query("SELECT order_id, quantity, limit_price, closes_at, settles_at, reservation_id, submitted, filled, closed," +
                                  " day_close_pending, settlement_pending, outcome FROM " + TABLE + " WHERE order_id = ? FOR UPDATE",
                          (rs, n) -> new Row(rs.getString(1), rs.getLong(2), rs.getBigDecimal(3), rs.getTimestamp(4).toInstant(),
                                             rs.getTimestamp(5).toInstant(), rs.getString(6), rs.getBoolean(7), rs.getLong(8), rs.getBoolean(9),
                                             rs.getBoolean(10), rs.getBoolean(11), rs.getString(12)),
                          orderId).stream().findFirst();
    }

    private void enqueue(Object message) {
        queues.queueMessage(QUEUE_NAME, dk.trustworks.essentials.components.foundation.messaging.queue.Message.of(message));
    }

    private void enqueue(Object message, Duration delay) {
        queues.queueMessage(QUEUE_NAME, dk.trustworks.essentials.components.foundation.messaging.queue.Message.of(message),
                            delay.isNegative() ? Duration.ZERO : delay);
    }
}
