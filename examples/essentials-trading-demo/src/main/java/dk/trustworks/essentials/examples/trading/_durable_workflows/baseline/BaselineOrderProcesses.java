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

import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.examples.trading._durable_workflows.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import dk.trustworks.essentials.examples.trading.config.TradingDemoSchema;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The hand-written baseline of phase 11's gate: E2's order lifecycle as a reactor-plus-queue process, with no durable
 * workflows type. The process state is one row in {@value #TABLE}; every step is a message on the {@code wfgate-baseline}
 * durable queue, handled by {@link OrderProcessHandlers} under a row lock ({@code FOR UPDATE}) that serializes one
 * order's messages as E2's head-row lock does. Timers are delayed messages; a cancelled timer is a flag the due message
 * finds cleared. Each handled message matches one E2 transition (reserve, submit, fill, settlement timer, settle; the
 * start is the caller's), so the baseline's steps per second compare with E2's transitions per second.
 * <p>
 * The state row is cheaper to write than E2's history on the event log, which keeps the comparison conservative.
 */
@WorkflowGate
@Component
public class BaselineOrderProcesses implements OrderProcesses, SmartLifecycle {
    private static final Logger    log        = LoggerFactory.getLogger(BaselineOrderProcesses.class);
    public static final  String    TABLE      = "wfgate_baseline_orders";
    public static final  QueueName QUEUE_NAME = QueueName.of("wfgate-baseline");

    private final DurableQueues        queues;
    private final JdbcTemplate         jdbc;
    private final TransactionTemplate  tx;
    private final OrderProcessHandlers handlers;
    private final int                  parallelConsumers;
    private volatile DurableQueueConsumer consumer;

    public BaselineOrderProcesses(DurableQueues queues, JdbcTemplate jdbc, TransactionTemplate tx, StepJournal journal, GateFills fills,
                                  @Value("${essentials.workflows.parallel-consumers:4}") int parallelConsumers) {
        this.queues = requireNonNull(queues, "No queues provided");
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
        this.tx = requireNonNull(tx, "No tx provided");
        this.parallelConsumers = parallelConsumers;
        TradingDemoSchema.ddl(jdbc, "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n" +
                                    "    order_id           TEXT        PRIMARY KEY,\n" +
                                    "    account_id         TEXT        NOT NULL,\n" +
                                    "    instrument         TEXT        NOT NULL,\n" +
                                    "    side               TEXT        NOT NULL,\n" +
                                    "    quantity           BIGINT      NOT NULL,\n" +
                                    "    limit_price        NUMERIC     NOT NULL,\n" +
                                    "    closes_at          TIMESTAMPTZ NOT NULL,\n" +
                                    "    settles_at         TIMESTAMPTZ NOT NULL,\n" +
                                    "    reservation_id     TEXT        NULL,\n" +
                                    "    submitted          BOOLEAN     NOT NULL DEFAULT false,\n" +
                                    "    filled             BIGINT      NOT NULL DEFAULT 0,\n" +
                                    "    notional           NUMERIC     NOT NULL DEFAULT 0,\n" +
                                    "    closed             BOOLEAN     NOT NULL DEFAULT false,\n" +
                                    "    day_close_pending  BOOLEAN     NOT NULL DEFAULT false,\n" +
                                    "    settlement_pending BOOLEAN     NOT NULL DEFAULT false,\n" +
                                    "    outcome            TEXT        NULL,\n" +
                                    "    started_at         TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),\n" +
                                    "    updated_at         TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()\n" +
                                    ")");
        this.handlers = new OrderProcessHandlers(queues, jdbc, tx, journal, fills);
    }

    @Override
    public StepJournal.Mode mode() {
        return StepJournal.Mode.BASELINE;
    }

    @Override
    public void start(PlaceOrder order) {
        tx.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO " + TABLE + " (order_id, account_id, instrument, side, quantity, limit_price, closes_at, settles_at)" +
                                " VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (order_id) DO NOTHING",
                        order.orderId(), order.accountId(), order.instrument(), order.side().name(), order.quantity(), order.limitPrice(),
                        Timestamp.from(order.closesAt()), Timestamp.from(order.settlesAt()));
            queues.queueMessage(QUEUE_NAME, Message.of(new OrderProcessHandlers.Reserve(order.orderId())));
        });
    }

    @Override
    public void fill(String orderId, Fill fill) {
        handlers.fill(orderId, fill);
    }

    @Override
    public boolean owns(String orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + TABLE + " WHERE order_id = ?)", Boolean.class, orderId));
    }

    @Override
    public void start() {
        consumer = queues.consumeFromQueue(ConsumeFromQueue.builder()
                                                           .setQueueName(QUEUE_NAME)
                                                           .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 10))
                                                           .setParallelConsumers(parallelConsumers)
                                                           .setQueueMessageHandler(handlers)
                                                           .build());
        log.info("Baseline order processes consume '{}' with {} parallel consumers", QUEUE_NAME, parallelConsumers);
    }

    @Override
    public void stop() {
        var c = consumer;
        if (c != null) {
            c.cancel();
            consumer = null;
        }
    }

    @Override
    public boolean isRunning() {
        return consumer != null;
    }

    /** Starts after the durable queues (default phase), stops before them */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1000;
    }

    static BigDecimal notional(BigDecimal price, long quantity) {
        return price.multiply(BigDecimal.valueOf(quantity));
    }
}
