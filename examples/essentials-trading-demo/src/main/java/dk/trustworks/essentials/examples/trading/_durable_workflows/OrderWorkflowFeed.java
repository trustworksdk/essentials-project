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

package dk.trustworks.essentials.examples.trading._durable_workflows;

import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.queue.Message;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import dk.trustworks.essentials.examples.trading.orders.events.*;
import dk.trustworks.essentials.examples.trading.orders.types.OrdersAggregateTypes;
import org.springframework.stereotype.Service;

import java.math.*;
import java.time.Instant;
import java.util.List;

import static dk.trustworks.essentials.components.eventlog.processor.EventLogInboxProcessor.EVENT_ID_METADATA_KEY;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Drives one order process per order from the demo's own order flow: {@code OrderPlaced} starts it on the side
 * {@link GateModes} names (nothing when {@code OFF}), each {@code OrderFilled} is handed to the side that started it as
 * E2's {@code Fill} signal. The real order flow keeps doing the real work; the process runs its stub steps beside it.
 * <p>
 * The stub exchange fills an order at once, so a fill can reach a process before its own (stub) submit step. E2 takes
 * that as written: the full fill drops the not-yet-started day-close cancel and starts settlement; the day-close timer
 * still fires at the close, releases nothing and keeps the pending settlement. The baseline mirrors it.
 */
@WorkflowGate
@Service
public class OrderWorkflowFeed extends EventLogInboxProcessor {
    public static final String PROCESSOR_NAME = "OrderWorkflowFeed";

    private final EventStore eventStore;
    private final GateModes  modes;

    public OrderWorkflowFeed(EventLogProcessorDependencies dependencies, Inboxes inboxes,
                             EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory, EventStore eventStore, GateModes modes) {
        super(PROCESSOR_NAME, List.of(OrdersAggregateTypes.ORDERS.toString()), dependencies, inboxes, unitOfWorkFactory);
        this.eventStore = requireNonNull(eventStore, "No eventStore provided");
        this.modes = requireNonNull(modes, "No modes provided");
    }

    /**
     * The input is dated from the event's own timestamp, not from the delivery: the inbox redelivers an event whose
     * handling did not commit (a crash between the start and the inbox's acknowledgement), and a start repeated with
     * the same input is a no-op, while one with a different input is refused - and would dead-letter the order's key.
     */
    @MessageHandler
    void on(OrderPlaced e, Message message) {
        modes.current().ifPresent(side -> side.start(input(e, placedAt(message))));
    }

    /** @return E2's input for {@code e}, a function of the event and its placement time only */
    PlaceOrder input(OrderPlaced e, Instant placedAt) {
        var limit = e.limitPrice() != null
                    ? e.limitPrice().getAmount().value()
                    : e.holdAmount() != null ? e.holdAmount().getAmount().value().divide(BigDecimal.valueOf(e.quantity().longValue()), 2, RoundingMode.UP) : BigDecimal.ZERO;
        return modes.order(e.orderId().toString(), e.accountId().toString(), e.instrumentId().toString(),
                           Side.valueOf(e.side().name()), e.quantity().longValue(), limit, placedAt);
    }

    /** @return when the forwarded event was persisted, read back by the event id the forward carries */
    private Instant placedAt(Message message) {
        var eventId = requireNonNull(message.getMetaData().get(EVENT_ID_METADATA_KEY), "No " + EVENT_ID_METADATA_KEY + " on the forwarded OrderPlaced");
        return eventStore.loadEvent(OrdersAggregateTypes.ORDERS, EventId.of(eventId))
                         .orElseThrow(() -> new IllegalStateException("OrderPlaced " + eventId + " not found in " + OrdersAggregateTypes.ORDERS))
                         .timestamp()
                         .toInstant();
    }

    @MessageHandler
    void on(OrderFilled e) {
        var orderId = e.orderId().toString();
        var fill    = new Fill(e.executionId().toString(), e.quantity().longValue(), e.price().getAmount().value());
        for (var mode : StepJournal.Mode.values()) {
            var side = modes.side(mode);
            if (side.owns(orderId)) {
                side.fill(orderId, fill);
                return;
            }
        }
    }
}
