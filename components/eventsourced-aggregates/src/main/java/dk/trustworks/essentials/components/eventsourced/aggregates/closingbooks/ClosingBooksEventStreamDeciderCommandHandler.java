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

package dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks;

import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamDecider;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.AggregateEventStreamConfiguration;
import dk.trustworks.essentials.reactive.command.CommandHandler;
import dk.trustworks.essentials.shared.types.GenericType;
import org.slf4j.*;

import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * A command-bus {@link CommandHandler} for the {@link EventStreamDecider}s of one aggregate type whose
 * aggregate closes its books: commands address the stable logical aggregate id, and every command runs against the
 * open generation's event stream. Each decider receives only the events of the open generation - its opening events
 * first - so the {@link ClosingBooksDeciderRollover}'s opening events must carry everything any of the aggregate
 * type's deciders checks in its history.
 * <p>
 * The generation handling - first generation opened only when a decider emits an event, appends at the expected event
 * order, rollover with closing and opening events, the opt-in on-access policy, closed books refused - is
 * {@link ClosingBooksGenerationStreams}'s; see there. The state a policy and the rollover see
 * ({@link ClosingBooksDeciderState#state()}) is the generation's list of events.
 * <p>
 * Register it on the command bus yourself ({@code commandBus.addCommandHandler(handler)}) instead of through
 * {@code EventStreamDeciderAndAggregateTypeConfigurator}: the configurator registers the aggregate type on the event
 * store with the logical id type, while a closing-books aggregate type's streams are named by generation stream ids.
 * Every command must be handled inside a unit of work.
 *
 * @param <LOGICAL_ID> the logical aggregate id type
 * @param <STREAM_ID>  the generation stream id type, as configured on the event store for the aggregate type
 */
public final class ClosingBooksEventStreamDeciderCommandHandler<LOGICAL_ID, STREAM_ID> implements CommandHandler, ClosingBooksRolloverProvider {
    private static final Logger log = LoggerFactory.getLogger(ClosingBooksEventStreamDeciderCommandHandler.class);

    private final ClosingBooksGenerationStreams<LOGICAL_ID, STREAM_ID, Object, List<Object>> generationStreams;
    private final Function<Object, Optional<LOGICAL_ID>>                                    logicalAggregateIdFromCommandResolver;
    private final Function<Object, Optional<LOGICAL_ID>>                                    logicalAggregateIdFromEventResolver;
    private final List<EventStreamDecider<?, ?>>                                            deciders;

    private ClosingBooksEventStreamDeciderCommandHandler(Builder<LOGICAL_ID, STREAM_ID> builder) {
        this.logicalAggregateIdFromCommandResolver = requireNonNull(builder.logicalAggregateIdFromCommandResolver, "No logicalAggregateIdFromCommandResolver provided");
        this.logicalAggregateIdFromEventResolver = requireNonNull(builder.logicalAggregateIdFromEventResolver, "No logicalAggregateIdFromEventResolver provided");
        this.deciders = List.copyOf(requireNonNull(builder.deciders, "No deciders provided"));
        var streams = ClosingBooksGenerationStreams.<LOGICAL_ID, STREAM_ID, Object, List<Object>>builder()
                                                   .setEventStore(requireNonNull(builder.eventStore, "No eventStore provided"))
                                                   .setClosingBooksSetup(requireNonNull(builder.setup, "No closingBooksSetup provided"))
                                                   .setInitialState(List::of)
                                                   .setEvolver(ClosingBooksEventStreamDeciderCommandHandler::append)
                                                   .setRollover(requireNonNull(builder.rollover, "No rollover provided"));
        if (builder.streamIdType != null) {
            streams.setStreamIdType(builder.streamIdType);
        }
        if (builder.onAccessPolicy != null) {
            streams.setOnAccessPolicy(builder.onAccessPolicy);
        }
        this.generationStreams = streams.build();
    }

    private static List<Object> append(List<Object> events, Object event) {
        var appended = new ArrayList<>(events);
        appended.add(event);
        return Collections.unmodifiableList(appended);
    }

    /**
     * @return a new builder
     */
    public static <LOGICAL_ID, STREAM_ID> Builder<LOGICAL_ID, STREAM_ID> builder() {
        return new Builder<>();
    }

    public AggregateType aggregateType() {
        return generationStreams.aggregateType();
    }

    @Override
    public Class<?> aggregateImplementationType() {
        return generationStreams.aggregateImplementationType();
    }

    @Override
    public boolean canHandle(Class<?> commandType) {
        return deciders.stream().anyMatch(decider -> decider.canHandle(commandType));
    }

    @Override
    public Set<Class<?>> handledCommandTypes() {
        var commandTypes = new LinkedHashSet<Class<?>>();
        for (var decider : deciders) {
            var declared = new LinkedHashSet<Class<?>>();
            GenericType.resolveTypeArgument(decider.getClass(), EventStreamDecider.class, 0)
                       .ifPresent(type -> collectConcreteTypes(type, declared, new HashSet<>()));
            declared.removeIf(type -> !decider.canHandle(type));
            commandTypes.addAll(declared);
        }
        return Collections.unmodifiableSet(commandTypes);
    }

    private static void collectConcreteTypes(Class<?> type, Set<Class<?>> concreteTypes, Set<Class<?>> visited) {
        if (type == Object.class || !visited.add(type)) {
            return;
        }
        if (!type.isInterface() && !Modifier.isAbstract(type.getModifiers())) {
            concreteTypes.add(type);
        }
        if (type.isSealed()) {
            for (var permittedSubclass : type.getPermittedSubclasses()) {
                collectConcreteTypes(permittedSubclass, concreteTypes, visited);
            }
        }
    }

    /**
     * Handle {@code command} with the one decider that can handle it.
     *
     * @return the event the decider emitted and that was appended, or {@code null} when it emitted none
     */
    @Override
    @SuppressWarnings("unchecked")
    public Object handle(Object command) {
        requireNonNull(command, "No command provided");
        var applicable = deciders.stream().filter(decider -> decider.canHandle(command.getClass())).toList();
        if (applicable.size() != 1) {
            throw new IllegalStateException(msg("[{}] Expected exactly one EventStreamDecider for command type '{}', found {}",
                                                aggregateType(),
                                                command.getClass().getName(),
                                                applicable.size()));
        }
        var decider = (EventStreamDecider<Object, Object>) applicable.getFirst();
        var current = generationStreams.current(logicalAggregateIdFromCommandResolver.apply(command).map(LogicalAggregateId::new));
        var event   = decider.handle(command, current.state());
        if (event == null || event.isEmpty()) {
            log.debug("[{}] Command '{}' for logical aggregate '{}' resulted in no event", aggregateType(), command.getClass().getName(), current.logicalAggregateId());
            return null;
        }
        generationStreams.append(current, List.of(event.get()), logicalAggregateIdFromEventResolver);
        return event.get();
    }

    /**
     * Close the open generation of {@code logicalAggregateId} and open the next one with the rollover's closing and
     * opening events, under the generation lock and in the current unit of work.
     *
     * @return the newly opened generation
     */
    public AggregateGeneration<LOGICAL_ID> rollover(LogicalAggregateId<LOGICAL_ID> logicalAggregateId) {
        return generationStreams.rollover(logicalAggregateId);
    }

    /** The rollover for a scheduled scan, used together with {@link #aggregateLoader()}. */
    public ClosingBooksScanRollover<LOGICAL_ID, ClosingBooksDeciderState<List<Object>>> asScanRollover() {
        return generationStreams.asScanRollover();
    }

    /** Loads a generation's events for a scheduled scan; an empty stream loads as empty. */
    public ClosingBooksAggregateLoader<ClosingBooksDeciderState<List<Object>>> aggregateLoader() {
        return generationStreams.aggregateLoader();
    }

    /**
     * Builder for {@link ClosingBooksEventStreamDeciderCommandHandler}.
     */
    public static final class Builder<LOGICAL_ID, STREAM_ID> {
        private ConfigurableEventStore<? extends AggregateEventStreamConfiguration>             eventStore;
        private ClosingBooksSetup<LOGICAL_ID, STREAM_ID>                                       setup;
        private Class<STREAM_ID>                                                               streamIdType;
        private Function<Object, Optional<LOGICAL_ID>>                                         logicalAggregateIdFromCommandResolver;
        private Function<Object, Optional<LOGICAL_ID>>                                         logicalAggregateIdFromEventResolver;
        private List<EventStreamDecider<?, ?>>                                                 deciders;
        private ClosingBooksDeciderRollover<LOGICAL_ID, Object, List<Object>>                  rollover;
        private ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<List<Object>>> onAccessPolicy;

        private Builder() {
        }

        /** Required. Must share its unit-of-work factory with the {@link #setClosingBooksSetup setup}. */
        public Builder<LOGICAL_ID, STREAM_ID> setEventStore(ConfigurableEventStore<? extends AggregateEventStreamConfiguration> eventStore) {
            this.eventStore = requireNonNull(eventStore, "No eventStore provided");
            return this;
        }

        /** Required. */
        public Builder<LOGICAL_ID, STREAM_ID> setClosingBooksSetup(ClosingBooksSetup<LOGICAL_ID, STREAM_ID> setup) {
            this.setup = requireNonNull(setup, "No closingBooksSetup provided");
            return this;
        }

        /** Optional. Registers the aggregate type on the event store with this stream id type when it is not registered yet. */
        public Builder<LOGICAL_ID, STREAM_ID> setStreamIdType(Class<STREAM_ID> streamIdType) {
            this.streamIdType = requireNonNull(streamIdType, "No streamIdType provided");
            return this;
        }

        /** Required. The logical aggregate id a command addresses; empty for a command that creates an aggregate. */
        public Builder<LOGICAL_ID, STREAM_ID> setLogicalAggregateIdFromCommandResolver(Function<Object, Optional<LOGICAL_ID>> resolver) {
            this.logicalAggregateIdFromCommandResolver = requireNonNull(resolver, "No logicalAggregateIdFromCommandResolver provided");
            return this;
        }

        /** Required. The logical aggregate id of an event; used for a command whose id is empty. */
        public Builder<LOGICAL_ID, STREAM_ID> setLogicalAggregateIdFromEventResolver(Function<Object, Optional<LOGICAL_ID>> resolver) {
            this.logicalAggregateIdFromEventResolver = requireNonNull(resolver, "No logicalAggregateIdFromEventResolver provided");
            return this;
        }

        /** Required. The aggregate type's deciders; each command must be handled by exactly one. */
        public Builder<LOGICAL_ID, STREAM_ID> setDeciders(List<? extends EventStreamDecider<?, ?>> deciders) {
            this.deciders = List.copyOf(requireNonNull(deciders, "No deciders provided"));
            return this;
        }

        /** Required. The closing and opening events of a rollover; the state is the generation's list of events. */
        public Builder<LOGICAL_ID, STREAM_ID> setRollover(ClosingBooksDeciderRollover<LOGICAL_ID, Object, List<Object>> rollover) {
            this.rollover = requireNonNull(rollover, "No rollover provided");
            return this;
        }

        /** Optional. Evaluated before every command against an existing generation. */
        public Builder<LOGICAL_ID, STREAM_ID> setOnAccessPolicy(ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<List<Object>>> onAccessPolicy) {
            this.onAccessPolicy = requireNonNull(onAccessPolicy, "No onAccessPolicy provided");
            return this;
        }

        public ClosingBooksEventStreamDeciderCommandHandler<LOGICAL_ID, STREAM_ID> build() {
            return new ClosingBooksEventStreamDeciderCommandHandler<>(this);
        }
    }
}
