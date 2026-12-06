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
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.EventMetaData;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.MessageHandlerInterceptor;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.operation.InvokeMessageHandlerMethod;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.shared.interceptor.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link MessageHandlerDispatch} runs the {@link MessageHandlerInterceptor}s around each handler call, as foundation's
 * {@code PatternMatchingMessageHandler} does, without changing what the engine sees of a handler's exception.
 */
class MessageHandlerDispatchInterceptorTest {
    record Placed(String orderId) {}

    record Cancelled(String orderId) {}

    static final class Handlers {
        final List<Object>         handled = new CopyOnWriteArrayList<>();
        final List<DeliveredEvent> events  = new CopyOnWriteArrayList<>();
        RuntimeException           throwOnPlaced;
        Exception                  throwCheckedOnCancelled;

        @MessageHandler
        void on(Placed placed, DeliveredEvent event) {
            if (throwOnPlaced != null) {
                throw throwOnPlaced;
            }
            handled.add(placed);
            events.add(event);
        }

        @MessageHandler
        void on(Cancelled cancelled) throws Exception {
            if (throwCheckedOnCancelled != null) {
                throw throwCheckedOnCancelled;
            }
            handled.add(cancelled);
        }
    }

    /** Records its name before and after proceeding */
    static class Recording implements MessageHandlerInterceptor {
        private final String       name;
        private final List<String> calls;

        Recording(String name, List<String> calls) {
            this.name = name;
            this.calls = calls;
        }

        @Override
        public void intercept(InvokeMessageHandlerMethod operation, InterceptorChain<InvokeMessageHandlerMethod, Void, MessageHandlerInterceptor> chain) {
            calls.add(name + ">");
            chain.proceed();
            calls.add("<" + name);
        }
    }

    @InterceptorOrder(10)
    static final class First extends Recording {
        First(List<String> calls) {
            super("first", calls);
        }
    }

    @InterceptorOrder(20)
    static final class Second extends Recording {
        Second(List<String> calls) {
            super("second", calls);
        }
    }

    @Test
    void the_interceptors_run_around_the_handler_in_their_order() {
        var handlers = new Handlers();
        var calls    = new CopyOnWriteArrayList<String>();
        var dispatch = new MessageHandlerDispatch(handlers, List.of(new Second(calls), new First(calls)));

        dispatch.dispatch(deliveredEvent(new Placed("o1")));

        assertThat(calls).containsExactly("first>", "second>", "<second", "<first");
        assertThat(handlers.handled).containsExactly(new Placed("o1"));
    }

    @Test
    void an_interceptor_sees_the_event_as_an_ordered_message_keyed_by_aggregate_id_with_its_metadata_and_event_id() {
        var seen = new ArrayList<InvokeMessageHandlerMethod>();
        var dispatch = new MessageHandlerDispatch(new Handlers(), List.of(new MessageHandlerInterceptor() {
            @Override
            public void intercept(InvokeMessageHandlerMethod operation, InterceptorChain<InvokeMessageHandlerMethod, Void, MessageHandlerInterceptor> chain) {
                seen.add(operation);
                chain.proceed();
            }
        }));
        var event = deliveredEvent(new Placed("o1"));

        dispatch.dispatch(event);

        assertThat(seen).hasSize(1);
        var operation = seen.get(0);
        assertThat(operation.getPayload()).isEqualTo(new Placed("o1"));
        assertThat(operation.getMethodToInvoke().getName()).isEqualTo("on");
        assertThat(operation.getMessage()).isInstanceOf(OrderedMessage.class);
        var message = (OrderedMessage) operation.getMessage();
        assertThat(message.getKey()).isEqualTo("o1");
        assertThat(message.getOrder()).isEqualTo(4);
        assertThat(message.getMetaData()).containsEntry("trace", "t-1")
                                         .containsEntry(EventLogInboxProcessor.EVENT_ID_METADATA_KEY, event.eventId().toString());
    }

    @Test
    void an_interceptor_that_replaces_the_message_replaces_the_payload_the_handler_gets() {
        var handlers = new Handlers();
        var dispatch = new MessageHandlerDispatch(handlers, List.of(new MessageHandlerInterceptor() {
            @Override
            public void intercept(InvokeMessageHandlerMethod operation, InterceptorChain<InvokeMessageHandlerMethod, Void, MessageHandlerInterceptor> chain) {
                var original = (OrderedMessage) operation.getMessage();
                operation.setMessage(OrderedMessage.of(new Placed("replaced"), original.getKey(), original.getOrder(), original.getMetaData()));
                chain.proceed();
            }
        }));
        var event = deliveredEvent(new Placed("o1"));

        dispatch.dispatch(event);

        assertThat(handlers.handled).containsExactly(new Placed("replaced"));
        // The DeliveredEvent parameter is the event as delivered
        assertThat(handlers.events).containsExactly(event);
    }

    @Test
    void a_replaced_payload_the_handler_cannot_take_fails_with_a_message_naming_both() {
        var dispatch = new MessageHandlerDispatch(new Handlers(), List.of(new MessageHandlerInterceptor() {
            @Override
            public void intercept(InvokeMessageHandlerMethod operation, InterceptorChain<InvokeMessageHandlerMethod, Void, MessageHandlerInterceptor> chain) {
                operation.setMessage(OrderedMessage.of(new Cancelled("o1"), "o1", 4));
                chain.proceed();
            }
        }));

        assertThatThrownBy(() -> dispatch.dispatch(deliveredEvent(new Placed("o1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Cancelled.class.getName())
                .hasMessageContaining("MessageHandlerInterceptor");
    }

    @Test
    void a_handlers_exception_reaches_the_engine_and_the_interceptors_unchanged() {
        var handlers = new Handlers();
        var park     = new ParkEventException("poison");
        handlers.throwOnPlaced = park;
        var seenByInterceptor = new ArrayList<Throwable>();
        var dispatch = new MessageHandlerDispatch(handlers, List.of(new MessageHandlerInterceptor() {
            @Override
            public void intercept(InvokeMessageHandlerMethod operation, InterceptorChain<InvokeMessageHandlerMethod, Void, MessageHandlerInterceptor> chain) {
                try {
                    chain.proceed();
                } catch (RuntimeException e) {
                    seenByInterceptor.add(e);
                    throw e;
                }
            }
        }));

        assertThatThrownBy(() -> dispatch.dispatch(deliveredEvent(new Placed("o1")))).isSameAs(park);
        assertThat(seenByInterceptor).containsExactly(park);
    }

    @Test
    void a_handlers_checked_exception_passes_through_the_interceptors_unwrapped() {
        var handlers = new Handlers();
        var failure  = new IOException("disk");
        handlers.throwCheckedOnCancelled = failure;
        var dispatch = new MessageHandlerDispatch(handlers, List.of(new MessageHandlerInterceptor() {
        }));

        assertThatThrownBy(() -> dispatch.dispatch(deliveredEvent(new Cancelled("o1")))).isSameAs(failure);
    }

    @Test
    void without_interceptors_the_handler_is_called_directly() {
        var handlers = new Handlers();
        var dispatch = new MessageHandlerDispatch(handlers, List.of());

        dispatch.dispatch(deliveredEvent(new Placed("o1")));

        assertThat(handlers.handled).containsExactly(new Placed("o1"));
    }

    @Test
    void an_event_without_a_handler_is_ignored_and_reaches_no_interceptor() {
        var calls    = new CopyOnWriteArrayList<String>();
        var dispatch = new MessageHandlerDispatch(new Handlers(), List.of(new Recording("only", calls)));

        dispatch.dispatch(deliveredEvent("an unhandled payload"));

        assertThat(calls).isEmpty();
    }

    private static DeliveredEvent deliveredEvent(Object payload) {
        var eventId  = EventId.random();
        var metaData = EventMetaData.of("trace", "t-1");
        var raw = new StoredEvent("Orders", 9, 4, UUID.fromString(eventId.toString()), null, null, "FQCN:" + payload.getClass().getName(), 1,
                                  OffsetDateTime.now(), "o1", "{}", "{}", null);
        return new DeliveredEvent(AggregateType.of("Orders"), "o1", EventOrder.of(4), GlobalEventOrder.of(9), eventId, Optional.empty(), Optional.empty(),
                                  EventTypeOrName.with(payload.getClass()), payload, metaData, OffsetDateTime.now(), Optional.empty(), raw);
    }
}
