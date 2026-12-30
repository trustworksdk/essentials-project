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
package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.test_data.Added;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.EventMetaData;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.types.*;
import org.junit.jupiter.api.Test;
import org.mockito.*;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * {@link EventLogInboxProcessor}'s hooks, metadata and inbox consumer without a database; forwarding itself is
 * {@link EventLogInboxProcessorIT}'s.
 */
class EventLogInboxProcessorTest {
    private final EventLog                                eventLog          = EventLog.builder().setDataSource(new PGSimpleDataSource()).build();
    private final EventLogProcessorDependencies           dependencies      = new EventLogProcessorDependencies(eventLog, EssentialsJSONEventSerializers.create(),
                                                                                                                 mock(PageTransactionSource.class));
    private final Inboxes                                 inboxes           = mock(Inboxes.class);
    @SuppressWarnings("unchecked")
    private final UnitOfWorkFactory<UnitOfWork>           unitOfWorkFactory = mock(UnitOfWorkFactory.class);

    class Handlers extends EventLogInboxProcessor {
        final List<String> seen = new CopyOnWriteArrayList<>();
        final List<String> keys = new CopyOnWriteArrayList<>();
        int                pageSize;

        Handlers() {
            super("handlers", List.of("Orders"), dependencies, inboxes, unitOfWorkFactory);
        }

        @Override
        protected int forwardPageSize() {
            return pageSize > 0 ? pageSize : super.forwardPageSize();
        }

        @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
        void on(Added added, OrderedMessage message) {
            keys.add(message.getKey());
            seen.add(added.orderId() + " caused by " + CausationContext.current().map(Object::toString).orElse("nothing"));
        }
    }

    @Test
    void the_constructor_rejects_missing_arguments() {
        assertThatThrownBy(() -> new EventLogInboxProcessor("", List.of("Orders"), dependencies, inboxes, unitOfWorkFactory) {
        }).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> new EventLogInboxProcessor("p", List.of(), dependencies, inboxes, unitOfWorkFactory) {
        }).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> new EventLogInboxProcessor("p", List.of("Orders"), dependencies, null, unitOfWorkFactory) {
        }).isInstanceOf(RuntimeException.class);
    }

    @Test
    void the_consumption_mode_follows_whether_the_queues_keep_key_order_across_instances() {
        when(inboxes.keepsKeyOrderAcrossInstances()).thenReturn(false);
        assertThat(new Handlers().inboxMessageConsumptionMode()).isEqualTo(MessageConsumptionMode.SingleGlobalConsumer);
        when(inboxes.keepsKeyOrderAcrossInstances()).thenReturn(true);
        assertThat(new Handlers().inboxMessageConsumptionMode()).isEqualTo(MessageConsumptionMode.GlobalCompetingConsumers);
    }

    @Test
    void the_defaults_are_one_consumer_a_redelivery_policy_and_the_engines_page_size() {
        when(inboxes.maxUnservedAfterInstanceLoss()).thenReturn(Optional.empty());
        var processor = new Handlers();
        assertThat(processor.numberOfParallelInboxMessageConsumers()).isEqualTo(1);
        assertThat(processor.inboxRedeliveryPolicy()).isNotNull();
        assertThat(processor.forwardPageSize()).isEqualTo(Math.min(eventLog.settings().pageSize(), ErrorSettings.MAX_PAGE_SIZE));
        assertThat(processor.inbox()).isEmpty();
        assertThat(processor.projections()).isEmpty();
        assertThat(processor.isStarted()).isFalse();
    }

    @Test
    void an_out_of_range_page_size_fails_the_start_and_stops_the_inbox_consumer() {
        var inbox = mock(Inbox.class);
        when(inbox.hasAMessageConsumer()).thenReturn(true);
        when(inboxes.getOrCreateInbox(any(InboxConfig.class), any(java.util.function.Consumer.class))).thenReturn(inbox);
        when(inboxes.maxUnservedAfterInstanceLoss()).thenReturn(Optional.empty());
        var processor = new Handlers();
        processor.pageSize = ErrorSettings.MAX_PAGE_SIZE + 1;
        assertThatThrownBy(processor::start).isInstanceOf(IllegalArgumentException.class);
        assertThat(processor.isStarted()).isFalse();
        verify(inbox).stopConsuming();
    }

    @Test
    void a_page_is_queued_with_one_inbox_call_holding_its_handled_events_in_order() throws Exception {
        var inbox = mock(Inbox.class);
        var page  = List.of(storedEvent(1, "o1", 0, Added.class, "{\"orderId\":\"o1\",\"amount\":1}"),
                            storedEvent(2, "o2", 0, Added.class, "{\"orderId\":\"o2\",\"amount\":2}"),
                            storedEvent(3, "o1", 1, String.class, "\"no handler takes a String\""),
                            storedEvent(4, "o1", 2, Added.class, "{\"orderId\":\"o1\",\"amount\":3}"));

        startedOn(inbox).handle(page, mock(PageTransaction.class));

        verify(inbox, never()).addMessageReceived(any(Message.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Message>> queued = ArgumentCaptor.forClass(List.class);
        verify(inbox).addMessagesReceived(queued.capture());
        assertThat(queued.getValue()).extracting(message -> ((OrderedMessage) message).getKey() + "/" + ((OrderedMessage) message).getOrder(), Message::getPayload)
                                     .containsExactly(tuple("Orders|o1/0", new Added("o1", 1)), tuple("Orders|o2/0", new Added("o2", 2)), tuple("Orders|o1/2", new Added("o1", 3)));
        assertThat(queued.getValue()).extracting(message -> message.getMetaData().get(MessageMetaData.CAUSED_BY_EVENT_ID))
                                     .as("each message names its own event as the cause")
                                     .containsExactly(page.get(0).eventId().toString(), page.get(1).eventId().toString(), page.get(3).eventId().toString());
    }

    @Test
    void a_page_no_handler_takes_makes_no_inbox_call() throws Exception {
        var inbox = mock(Inbox.class);

        startedOn(inbox).handle(List.of(storedEvent(1, "o1", 0, String.class, "\"no handler takes a String\"")), mock(PageTransaction.class));

        verify(inbox, never()).addMessageReceived(any(Message.class));
        verify(inbox, never()).addMessagesReceived(any());
        assertThat(mockingDetails(inbox).getInvocations()).extracting(invocation -> invocation.getMethod().getName()).containsOnly("hasAMessageConsumer");
    }

    @Test
    void the_message_metadata_is_the_events_plus_its_event_id() {
        var event    = deliveredEvent(new Added("o1", 1), EventMetaData.of("traceId", "t-1"));
        var metaData = EventLogInboxProcessor.messageMetaData(event);
        assertThat(metaData).containsEntry("traceId", "t-1").containsEntry(EventLogInboxProcessor.EVENT_ID_METADATA_KEY, event.eventId().toString());
    }

    @Test
    void a_forwarded_event_is_keyed_by_aggregate_type_and_id_and_carries_both_metadata_keys() {
        var event   = deliveredEvent(new Added("o1", 1), EventMetaData.of("traceId", "t-1"));
        var message = EventLogInboxProcessor.toMessage(event);
        assertThat(message).isInstanceOf(IdentifiedByKeyAndOrder.class);
        assertThat(message.getKey()).isEqualTo("Orders|o1");
        assertThat(message.getOrder()).isZero();
        assertThat(message.getMetaData()).containsEntry("traceId", "t-1")
                                         .containsEntry(EventLogInboxProcessor.AGGREGATE_TYPE_METADATA_KEY, "Orders")
                                         .containsEntry(EventLogInboxProcessor.EVENT_ID_METADATA_KEY, event.eventId().toString());
    }

    @Test
    void the_inbox_consumer_hands_the_handlers_the_plain_aggregate_id() {
        var processor = new Handlers();
        var consumer  = processor.inboxConsumer();
        consumer.accept(EventLogInboxProcessor.toMessage(deliveredEvent(new Added("o1", 1), EventMetaData.empty())));
        consumer.accept(new OrderedMessage(new Added("o2", 2), "Orders|o2", 0, new MessageMetaData(Map.of())));
        assertThat(processor.keys).as("a message naming no aggregate type keeps its key").containsExactly("o1", "Orders|o2");
    }

    @Test
    void the_inbox_consumer_binds_the_forwarded_event_as_the_cause() {
        var processor = new Handlers();
        var eventId   = EventId.random();
        var consumer  = processor.inboxConsumer();
        consumer.accept(new OrderedMessage(new Added("o1", 1), "o1", 0, new MessageMetaData(Map.of(EventLogInboxProcessor.EVENT_ID_METADATA_KEY, eventId.toString()))));
        consumer.accept(new OrderedMessage(new Added("o2", 2), "o2", 0, new MessageMetaData(Map.of())));
        consumer.accept(new OrderedMessage("no handler takes a String", "o3", 0, new MessageMetaData(Map.of())));
        assertThat(processor.seen).containsExactly("o1 caused by " + eventId, "o2 caused by nothing");
        assertThat(CausationContext.current()).isEmpty();
        assertThat(consumer).isInstanceOf(UnitOfWorkBoundaryOwningMessageConsumer.class);
        assertThat(((UnitOfWorkBoundaryOwningMessageConsumer) consumer).hasNonTransactionalMessageHandlers()).isTrue();
    }

    /** @return what the engine calls with each page of a processor started on {@code inbox}, with no database behind it */
    private PageHandler startedOn(Inbox inbox) {
        var log = mock(EventLog.class, withSettings().mockMaker(MockMakers.INLINE)); // EventLog is final
        when(log.settings()).thenReturn(EventLogSettings.defaults());
        when(inbox.hasAMessageConsumer()).thenReturn(true);
        when(inboxes.getOrCreateInbox(any(InboxConfig.class), any(java.util.function.Consumer.class))).thenReturn(inbox);
        when(inboxes.maxUnservedAfterInstanceLoss()).thenReturn(Optional.empty());
        var processor = new EventLogInboxProcessor("handlers", List.of("Orders"),
                                                   new EventLogProcessorDependencies(log, EssentialsJSONEventSerializers.create(), mock(PageTransactionSource.class)),
                                                   inboxes, unitOfWorkFactory) {
            @MessageHandler
            void on(Added added) {
            }
        };
        var subscribed = new CopyOnWriteArrayList<PageHandler>();
        processor.seams(new ProcessorSeams(Set.of(), (eventLog, definition, handler, source) -> {
            subscribed.add((PageHandler) handler);
            return mock(SubscriptionHandle.class);
        }));
        processor.start();
        return subscribed.getFirst();
    }

    private static StoredEvent storedEvent(long globalOrder, String aggregateId, long eventOrder, Class<?> payloadType, String payload) {
        return new StoredEvent("Orders", globalOrder, eventOrder, UUID.randomUUID(), null, null, "FQCN:" + payloadType.getName(), 1,
                               OffsetDateTime.now(), aggregateId, payload, "{}", null);
    }

    private static DeliveredEvent deliveredEvent(Object payload, EventMetaData metaData) {
        var eventId = EventId.random();
        var raw = new StoredEvent("Orders", 1, 0, UUID.fromString(eventId.toString()), null, null, "FQCN:" + payload.getClass().getName(), 1,
                                  OffsetDateTime.now(), "o1", "{}", "{}", null);
        return new DeliveredEvent(AggregateType.of("Orders"), "o1", EventOrder.of(0), GlobalEventOrder.of(1), eventId, Optional.empty(), Optional.empty(),
                                  EventTypeOrName.with(payload.getClass()), payload, metaData, OffsetDateTime.now(), Optional.empty(), raw);
    }
}
