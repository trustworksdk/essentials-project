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
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.AggregateIdSerializer;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.JSONEventSerializer;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.TenantSerializer;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.MessageHandlerInterceptor;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.types.Tenant;

import java.util.List;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * What an {@link EventLogViewProcessor} or {@link EventLogReactor} is built with. The Spring Boot
 * starter declares one as a bean; without Spring, build it from the started {@link EventLog}.
 *
 * @param eventLog         the started engine the processors subscribe to
 * @param serializer       the application's serializer, from {@code EssentialsJSONEventSerializers}
 * @param pageTransactions where an {@link EventLogViewProcessor}'s page transactions come from - {@link UnitOfWorkPageTransactions}
 *                         or {@link SpringPageTransactions}, so a handler sees the page's unit of work or Spring transaction.
 *                         Not used by an {@link EventLogReactor}
 * @param aggregateIdSerializers the {@link AggregateIdSerializer} of each aggregate type, so a handler gets the typed id
 *                         ({@code OrderId}) the old engine gave it - the event store's per-type configuration
 *                         ({@code AggregateIdSerializer} of its {@code AggregateEventStreamConfiguration}). The
 *                         three-argument constructor delivers {@code String} ids
 * @param tenantSerializers the {@link TenantSerializer} of each aggregate type, so a handler gets the application's own
 *                         {@code Tenant} type - the one the event store wrote it with ({@code tenantSerializer} of the same
 *                         configuration). The three- and four-argument constructors deliver {@code TenantId} tenants
 * @param messageHandlerInterceptors the {@link MessageHandlerInterceptor}s every processor built with these dependencies runs
 *                         around each {@code @MessageHandler} call, as the old engine's processors do; empty from the
 *                         three-, four- and five-argument constructors. Use {@link #withMessageHandlerInterceptors(List)}
 *                         to give one processor a different list
 * @param unitOfWorkFactory where an {@link EventLogReactor} gets the unit of work of each {@code @MessageHandler} call
 *                         that declares (or defaults to) {@code UnitOfWorkMode.REQUIRED}, as the old engine's
 *                         {@code EventProcessor} does; a {@code UnitOfWorkMode.NONE} handler gets none. May be
 *                         {@code null} (the three- to five-argument constructors): every reactor handler then runs
 *                         without a unit of work, as before. Not used by the view processors, whose handlers run in
 *                         the page's transaction. The starter passes the application's {@code EventStoreUnitOfWorkFactory}
 */
public record EventLogProcessorDependencies(EventLog eventLog, JSONEventSerializer serializer, PageTransactionSource pageTransactions,
                                            Function<String, AggregateIdSerializer> aggregateIdSerializers,
                                            Function<String, TenantSerializer<? extends Tenant>> tenantSerializers,
                                            List<MessageHandlerInterceptor> messageHandlerInterceptors,
                                            UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory) {
    public EventLogProcessorDependencies {
        requireNonNull(eventLog, "No eventLog provided");
        requireNonNull(serializer, "No serializer provided");
        requireNonNull(pageTransactions, "No pageTransactions provided");
        requireNonNull(aggregateIdSerializers, "No aggregateIdSerializers provided");
        requireNonNull(tenantSerializers, "No tenantSerializers provided");
        messageHandlerInterceptors = List.copyOf(requireNonNull(messageHandlerInterceptors, "No messageHandlerInterceptors provided"));
    }

    /**
     * Typed aggregate ids and tenants per the given serializers, no {@link MessageHandlerInterceptor}s and no
     * {@link UnitOfWorkFactory} (reactor handlers run without a unit of work)
     */
    public EventLogProcessorDependencies(EventLog eventLog, JSONEventSerializer serializer, PageTransactionSource pageTransactions,
                                         Function<String, AggregateIdSerializer> aggregateIdSerializers,
                                         Function<String, TenantSerializer<? extends Tenant>> tenantSerializers) {
        this(eventLog, serializer, pageTransactions, aggregateIdSerializers, tenantSerializers, List.of(), null);
    }

    /**
     * @param messageHandlerInterceptors the interceptors to run around each {@code @MessageHandler} call instead of these
     * @return a copy of these dependencies with {@code messageHandlerInterceptors}
     */
    public EventLogProcessorDependencies withMessageHandlerInterceptors(List<MessageHandlerInterceptor> messageHandlerInterceptors) {
        return new EventLogProcessorDependencies(eventLog, serializer, pageTransactions, aggregateIdSerializers, tenantSerializers, messageHandlerInterceptors, unitOfWorkFactory);
    }

    /**
     * @param unitOfWorkFactory where an {@link EventLogReactor}'s {@code UnitOfWorkMode.REQUIRED} handlers get their unit of work
     * @return a copy of these dependencies with {@code unitOfWorkFactory}
     */
    public EventLogProcessorDependencies withUnitOfWorkFactory(UnitOfWorkFactory<? extends UnitOfWork> unitOfWorkFactory) {
        return new EventLogProcessorDependencies(eventLog, serializer, pageTransactions, aggregateIdSerializers, tenantSerializers, messageHandlerInterceptors,
                                                 requireNonNull(unitOfWorkFactory, "No unitOfWorkFactory provided"));
    }

    /**
     * Typed aggregate ids per {@code aggregateIdSerializers}, {@code TenantId} tenants for every type
     */
    public EventLogProcessorDependencies(EventLog eventLog, JSONEventSerializer serializer, PageTransactionSource pageTransactions,
                                         Function<String, AggregateIdSerializer> aggregateIdSerializers) {
        this(eventLog, serializer, pageTransactions, aggregateIdSerializers, aggregateType -> new TenantSerializer.TenantIdSerializer());
    }

    /**
     * {@code String} aggregate ids and {@code TenantId} tenants for every type
     */
    public EventLogProcessorDependencies(EventLog eventLog, JSONEventSerializer serializer, PageTransactionSource pageTransactions) {
        this(eventLog, serializer, pageTransactions, aggregateType -> new AggregateIdSerializer.StringIdSerializer());
    }

    /**
     * @return the deserializer of {@code aggregateType}'s events: its {@link AggregateIdSerializer} and {@link TenantSerializer}.
     * Resolved once per projection when it is built, never per event
     */
    public EventDeserializer deserializerFor(String aggregateType) {
        var idSerializer     = requireNonNull(aggregateIdSerializers.apply(aggregateType), "No AggregateIdSerializer for aggregate type " + aggregateType);
        var tenantSerializer = requireNonNull(tenantSerializers.apply(aggregateType), "No TenantSerializer for aggregate type " + aggregateType);
        return new EventDeserializer(serializer, idSerializer, tenantSerializer);
    }
}
