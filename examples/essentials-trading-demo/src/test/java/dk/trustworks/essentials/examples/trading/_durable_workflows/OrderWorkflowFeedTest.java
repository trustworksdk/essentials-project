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

import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import dk.trustworks.essentials.examples.trading.accounts.types.*;
import dk.trustworks.essentials.examples.trading.market_data.types.InstrumentId;
import dk.trustworks.essentials.examples.trading.orders.events.OrderPlaced;
import dk.trustworks.essentials.examples.trading.orders.types.*;
import dk.trustworks.essentials.types.Money;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A redelivered {@code OrderPlaced} (the inbox redelivers an event whose handling did not commit, e.g. after a crash)
 * must start the process with exactly the input of the first delivery: the engine refuses a start of an existing id
 * with a different input, which dead-lettered the order's inbox key in fault run F-3.
 */
class OrderWorkflowFeedTest {
    private static final Duration CLOSE_AFTER  = Duration.ofMinutes(1);
    private static final Duration SETTLE_AFTER = Duration.ofMinutes(2);

    private final List<PlaceOrder> starts     = new CopyOnWriteArrayList<>();
    private final EventStore       eventStore = mock(EventStore.class);
    private final OrderWorkflowFeed feed       = feed();

    @Test
    void a_redelivered_order_placed_starts_the_process_with_the_same_input() throws InterruptedException {
        var placedAt = OffsetDateTime.parse("2026-12-16T09:30:00.123456Z");
        var eventId  = EventId.random();
        var stored   = mock(PersistedEvent.class);
        when(stored.timestamp()).thenReturn(placedAt);
        when(eventStore.loadEvent(OrdersAggregateTypes.ORDERS, eventId)).thenReturn(Optional.of(stored));
        var event = orderPlaced();

        feed.on(event, forwarded(event, eventId));
        Thread.sleep(5); // the redelivery comes later on the wall clock
        feed.on(event, forwarded(event, eventId));

        assertThat(starts).hasSize(2);
        assertThat(starts.get(1)).isEqualTo(starts.get(0));
        assertThat(starts.get(0).closesAt()).isEqualTo(placedAt.toInstant().plus(CLOSE_AFTER));
        assertThat(starts.get(0).settlesAt()).isEqualTo(placedAt.toInstant().plus(SETTLE_AFTER));
    }

    private OrderWorkflowFeed feed() {
        var dependencies = new EventLogProcessorDependencies(EventLog.builder().setDataSource(new PGSimpleDataSource()).build(),
                                                             EssentialsJSONEventSerializers.create(), mock(PageTransactionSource.class));
        var side = new OrderProcesses() {
            @Override
            public StepJournal.Mode mode() {
                return StepJournal.Mode.E2;
            }

            @Override
            public void start(PlaceOrder order) {
                starts.add(order);
            }

            @Override
            public void fill(String orderId, Fill fill) {
            }

            @Override
            public boolean owns(String orderId) {
                return false;
            }
        };
        var modes = new GateModes(List.of(side), GateModes.Mode.E2, CLOSE_AFTER, SETTLE_AFTER);
        @SuppressWarnings("unchecked")
        EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> unitOfWorkFactory = mock(EventStoreUnitOfWorkFactory.class);
        return new OrderWorkflowFeed(dependencies, mock(Inboxes.class), unitOfWorkFactory, eventStore, modes);
    }

    private static OrderPlaced orderPlaced() {
        return new OrderPlaced(OrderId.of("ORD-1"), AccountId.of("ACC-1"), InstrumentId.of("ACME"), TradeSide.BUY, OrderType.LIMIT,
                               Quantity.of(10), Money.of(new BigDecimal("100.00"), "USD"), TimeInForce.DAY, null);
    }

    private static Message forwarded(OrderPlaced event, EventId eventId) {
        return OrderedMessage.of(event, event.orderId().toString(), 0,
                                 new MessageMetaData(Map.of(EventLogInboxProcessor.EVENT_ID_METADATA_KEY, eventId.toString())));
    }
}
