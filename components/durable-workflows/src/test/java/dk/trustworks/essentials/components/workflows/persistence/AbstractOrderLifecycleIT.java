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

import dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import dk.trustworks.essentials.components.workflows.examples.trading.OrderLifecycle;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * E2's order lifecycle (Decider form) end to end against PostgreSQL, with transactional stub activities: the history
 * on the event log, steps and timers through the {@code wf:OrderLifecycle} queue. Run on both durable-queue engines.
 */
abstract class AbstractOrderLifecycleIT extends AbstractWorkflowIT {
    static final WorkflowName ORDER_LIFECYCLE = WorkflowName.of("OrderLifecycle");

    private EventLogDurableWorkflows start() {
        return startWorkflows(TradingActivities.register(new WorkflowRegistry().register(new OrderLifecycle())));
    }

    private static PlaceOrder order(String orderId, Duration closesIn, Duration settlesIn) {
        var now = Instant.now();
        return new PlaceOrder(orderId, "a-1", "NOVO-B", Side.BUY, 100, new BigDecimal("10.00"), now.plus(closesIn), now.plus(settlesIn));
    }

    @Test
    void a_fully_filled_order_settles_after_the_settlement_timer() {
        var workflows = start();
        var id = WorkflowId.of("o-" + UUID.randomUUID());
        workflows.start(OrderLifecycle.class, id, order(id.toString(), Duration.ofMinutes(10), Duration.ofSeconds(3)));

        await().atMost(Duration.ofSeconds(20)).until(() -> effects(id).contains("submit"));
        workflows.signal(OrderLifecycle.class, id, new Fill("f-1", 60, new BigDecimal("10.00")));
        workflows.signal(OrderLifecycle.class, id, new Fill("f-2", 40, new BigDecimal("9.50")));

        awaitStatus(ORDER_LIFECYCLE, id, WorkflowInstanceStatus.COMPLETED);
        var view = HistoryView.of(history(ORDER_LIFECYCLE, id));
        assertThat(view.result()).contains(new OrderResult(OrderOutcome.SETTLED, 100));
        assertThat(view.pendingTimers()).isEmpty();
        assertThat(effects(id)).containsExactly("reserve", "settle", "submit");
        assertThat(history(ORDER_LIFECYCLE, id)).filteredOn(e -> e instanceof HistoryEvent.TimerCancelled).hasSize(1);
        // the cancelled day-close timer's message stays queued until it is due, then it is acknowledged and ignored
        await().atMost(Duration.ofSeconds(10)).until(() -> queued(ORDER_LIFECYCLE) == 1);
        assertThat(durableQueues.getQueuedMessages(EventLogDurableWorkflows.queueName(ORDER_LIFECYCLE), DurableQueues.QueueingSortOrder.ASC, 0, 10))
                .singleElement()
                .satisfies(m -> assertThat(m.getPayload()).isInstanceOfSatisfying(FireTimer.class, f -> assertThat(f.timerId().is("day-close")).isTrue()));
        assertThat(deadLetters(ORDER_LIFECYCLE)).isZero();
    }

    @Test
    void an_unfilled_order_expires_at_the_close_and_releases_its_hold() {
        var workflows = start();
        var id = WorkflowId.of("o-" + UUID.randomUUID());
        workflows.start(OrderLifecycle.class, id, order(id.toString(), Duration.ofSeconds(2), Duration.ofDays(2)));

        awaitStatus(ORDER_LIFECYCLE, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(ORDER_LIFECYCLE, id)).result()).contains(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0));
        assertThat(effects(id)).containsExactly("release", "reserve", "submit");
        await().atMost(Duration.ofSeconds(10)).until(() -> queued(ORDER_LIFECYCLE) == 0);
        assertThat(deadLetters(ORDER_LIFECYCLE)).isZero();
    }
}
