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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.AggregateEventStreamConfiguration;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventOrder;
import org.slf4j.*;

import java.util.*;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.*;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * The generation handling every decider-style closing-books command handler shares, whatever the decider's shape:
 * {@link ClosingBooksDeciderCommandHandler} folds a generation's events into the typed decider's state, and the
 * {@code EventStreamDecider} and Kotlin handlers "fold" them into the list of events their deciders receive. A command
 * handler calls {@link #current} before its decider decides and {@link #append} with the decider's events:
 * <ul>
 *     <li><b>First generation:</b> {@link #append} opens generation 1 for a logical aggregate that has none, in the
 *     caller's unit of work, so a decider that emits nothing - or a command that fails - opens nothing. A logical
 *     aggregate whose generations are all closed is refused with an {@link IllegalStateException}.</li>
 *     <li><b>Expected event order:</b> events are appended at the event order {@link #current} folded the stream to,
 *     so a command racing a rollover or another command fails with an optimistic append conflict.</li>
 *     <li><b>Rollover:</b> {@link #rollover(LogicalAggregateId)}, the on-access policy evaluated by {@link #current}
 *     and {@link #asScanRollover()} append the {@link ClosingBooksDeciderRollover}'s closing events to the old stream
 *     at its expected event order, swap the generation (guarded) and append the opening events to the new stream -
 *     under the generation lock, in one unit of work.</li>
 * </ul>
 * The {@link ClosingBooksSetup} and the event store must share one unit-of-work factory. Every method must be called
 * inside a unit of work.
 *
 * @param <LOGICAL_ID> the logical aggregate id type
 * @param <STREAM_ID>  the generation stream id type, as configured on the event store for the aggregate type
 * @param <EVENT>      the event type
 * @param <STATE>      what a generation's events are folded into
 */
public final class ClosingBooksGenerationStreams<LOGICAL_ID, STREAM_ID, EVENT, STATE> implements ClosingBooksRolloverProvider {
    private static final Logger log = LoggerFactory.getLogger(ClosingBooksGenerationStreams.class);

    private final ConfigurableEventStore<? extends AggregateEventStreamConfiguration>     eventStore;
    private final AggregateType                                                          aggregateType;
    private final Class<?>                                                               aggregateImplementationType;
    private final ClosingBooksCoordinator<LOGICAL_ID>                                    coordinator;
    private final ClosingBooksGenerationRepository<LOGICAL_ID>                           generationRepository;
    private final ClosingBooksIdSerializer<STREAM_ID>                                    streamIdSerializer;
    private final Supplier<STATE>                                                        initialState;
    private final BiFunction<STATE, EVENT, STATE>                                        evolver;
    private final ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE>                  rollover;
    private final ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<STATE>> onAccessPolicy;

    private ClosingBooksGenerationStreams(Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> builder) {
        this.eventStore = requireNonNull(builder.eventStore, "No eventStore provided");
        var setup = requireNonNull(builder.setup, "No closingBooksSetup provided");
        this.aggregateType = setup.aggregateType();
        this.aggregateImplementationType = setup.aggregateImplementationType();
        this.coordinator = setup.coordinator();
        this.generationRepository = setup.generationRepository();
        this.streamIdSerializer = setup.streamIdSerializer();
        this.initialState = requireNonNull(builder.initialState, "No initialState provided");
        this.evolver = requireNonNull(builder.evolver, "No evolver provided");
        this.rollover = requireNonNull(builder.rollover, "No rollover provided");
        this.onAccessPolicy = builder.onAccessPolicy;

        if (eventStore.findAggregateEventStreamConfiguration(aggregateType).isEmpty()) {
            requireNonNull(builder.streamIdType, msg("The event store has no configuration for aggregateType '{}': register one, or call setStreamIdType(...) so it can be registered",
                                                     aggregateType));
            eventStore.addAggregateEventStreamConfiguration(aggregateType, builder.streamIdType);
        }
    }

    /**
     * @return a new builder
     */
    public static <LOGICAL_ID, STREAM_ID, EVENT, STATE> Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> builder() {
        return new Builder<>();
    }

    public AggregateType aggregateType() {
        return aggregateType;
    }

    /**
     * The class the {@link ClosingBooksSetup} was built for - for a decider, normally its state class.
     */
    @Override
    public Class<?> aggregateImplementationType() {
        return aggregateImplementationType;
    }

    /**
     * What a command's decider decides on: the open generation of {@code logicalAggregateId} and its folded state, after
     * the on-access policy (when configured) has had its say. Without a logical id, or for a logical aggregate with no
     * generation yet, the state is the initial state and no generation is opened.
     *
     * @param logicalAggregateId the logical id the command addresses; empty for a command that creates an aggregate
     * @throws IllegalStateException when the logical aggregate has generations but none is open
     */
    public Current<LOGICAL_ID, STATE> current(Optional<LogicalAggregateId<LOGICAL_ID>> logicalAggregateId) {
        requireNonNull(logicalAggregateId, "No logicalAggregateId provided");
        eventStore.getUnitOfWorkFactory().getRequiredUnitOfWork();
        var generation = logicalAggregateId.flatMap(this::openGenerationOrRefuseClosedBooks);
        if (generation.isEmpty()) {
            return new Current<>(logicalAggregateId, Optional.empty(), initialState.get(), EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED);
        }
        var loaded = load(generation.get().streamAggregateId());
        if (onAccessPolicy != null) {
            var afterPolicy = coordinator.evaluatePolicy(generation.get(), loaded, ClosingBooksTriggerMode.ON_ACCESS, onAccessPolicy, asScanRollover());
            if (!afterPolicy.isOpen()) {
                throw closedBooks(afterPolicy.logicalAggregateId());
            }
            if (!afterPolicy.streamAggregateId().equals(generation.get().streamAggregateId())) {
                generation = Optional.of(afterPolicy);
                loaded = load(afterPolicy.streamAggregateId());
            }
        }
        return new Current<>(logicalAggregateId, generation, loaded.state(), loaded.eventOrderOfLastEvent());
    }

    /**
     * Append a decider's events for a command that {@code current} was resolved for: to the open generation at the
     * expected event order, or - for a new logical aggregate - as the first events of a newly opened generation 1.
     *
     * @param current                             what {@link #current} returned for the command
     * @param events                              the decider's events; nothing happens when empty
     * @param logicalAggregateIdFromEventResolver the logical id of an event, used when {@code current} has no logical id
     */
    public void append(Current<LOGICAL_ID, STATE> current,
                       List<EVENT> events,
                       Function<EVENT, Optional<LOGICAL_ID>> logicalAggregateIdFromEventResolver) {
        requireNonNull(current, "No current provided");
        requireNonNull(events, "No events provided");
        requireNonNull(logicalAggregateIdFromEventResolver, "No logicalAggregateIdFromEventResolver provided");
        if (events.isEmpty()) {
            return;
        }
        if (current.generation().isPresent()) {
            appendToStream(current.generation().get().streamAggregateId(), current.eventOrderOfLastEvent(), events);
            return;
        }
        var logicalAggregateId = current.logicalAggregateId().orElseGet(() -> {
            var fromEvent = logicalAggregateIdFromEventResolver.apply(events.getFirst())
                                                               .map(LogicalAggregateId::new)
                                                               .orElseThrow(() -> new IllegalStateException(msg("[{}] Neither the command nor its first event '{}' resolved a logical aggregate id",
                                                                                                                aggregateType,
                                                                                                                events.getFirst().getClass().getName())));
            // Resolved from the event only, so current() has not checked it for closed books
            openGenerationOrRefuseClosedBooks(fromEvent);
            return fromEvent;
        });
        // If another caller opened generation 1 meanwhile and appended to it, appending as the stream's first events
        // conflicts - the duplicate creation fails instead of being merged into that stream.
        var firstGeneration = coordinator.resolveOrOpenCurrentGeneration(logicalAggregateId);
        appendToStream(firstGeneration.streamAggregateId(), EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED, events);
    }

    /**
     * Close the open generation of {@code logicalAggregateId} and open the next one with the rollover's closing and
     * opening events, under the generation lock and in the current unit of work.
     *
     * @return the newly opened generation
     * @throws IllegalStateException if the logical aggregate has no open generation
     */
    public AggregateGeneration<LOGICAL_ID> rollover(LogicalAggregateId<LOGICAL_ID> logicalAggregateId) {
        requireNonNull(logicalAggregateId, "No logicalAggregateId provided");
        eventStore.getUnitOfWorkFactory().getRequiredUnitOfWork();
        return generationRepository.withGenerationLock(aggregateType, logicalAggregateId, () -> {
            var open = coordinator.resolveCurrentGeneration(logicalAggregateId)
                                  .orElseThrow(() -> new IllegalStateException(msg("[{}] Logical aggregate '{}' has no open generation to roll over", aggregateType, logicalAggregateId)));
            return coordinator.evaluatePolicy(open,
                                              load(open.streamAggregateId()),
                                              ClosingBooksTriggerMode.EXPLICIT_COMMAND,
                                              ClosingBooksDecisionPolicies.closeAndOpenNext(),
                                              asScanRollover());
        });
    }

    /**
     * The rollover for a scheduled scan's {@code CLOSE_AND_OPEN_NEXT}, used together with {@link #aggregateLoader()}.
     */
    public ClosingBooksScanRollover<LOGICAL_ID, ClosingBooksDeciderState<STATE>> asScanRollover() {
        return this::rollWithin;
    }

    /**
     * Folds a generation's stream into a {@link ClosingBooksDeciderState}, for a scheduled scan. An empty stream loads
     * as empty.
     */
    public ClosingBooksAggregateLoader<ClosingBooksDeciderState<STATE>> aggregateLoader() {
        return streamAggregateId -> {
            var loaded = load(streamAggregateId);
            return loaded.eventCount() == 0 ? Optional.empty() : Optional.of(loaded);
        };
    }

    /**
     * Runs under the generation lock, in a unit of work, with {@code context.aggregate()} folded from
     * {@code context.currentGeneration()}.
     */
    private void rollWithin(ClosingBooksEvaluationContext<LOGICAL_ID, ClosingBooksDeciderState<STATE>> context) {
        var closing = rollover.closingEvents(context);
        requireTrue(closing != null && !closing.isEmpty(),
                    msg("[{}] The ClosingBooksDeciderRollover returned no closing events for '{}': at least one is required, so that a command racing the rollover conflicts instead of landing in the closed generation",
                        aggregateType,
                        context.currentGeneration().streamAggregateId()));
        var closingGeneration = context.currentGeneration();
        appendToStream(closingGeneration.streamAggregateId(), context.aggregate().eventOrderOfLastEvent(), closing);

        var closedState = context.aggregate().state();
        for (var event : closing) {
            closedState = evolver.apply(closedState, event);
        }

        // Guarded: refuses if the generation was rolled by someone else since the state was folded
        var nextGeneration = coordinator.closeAndOpenNextGeneration(closingGeneration);
        var opening        = rollover.openingEvents(context.logicalAggregateId(), nextGeneration, closedState);
        if (opening != null && !opening.isEmpty()) {
            appendToStream(nextGeneration.streamAggregateId(), EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED, opening);
        }
        log.debug("[{}] Rolled '{}' over to '{}' with {} closing and {} opening event(s)",
                  aggregateType,
                  closingGeneration.streamAggregateId(),
                  nextGeneration.streamAggregateId(),
                  closing.size(),
                  opening == null ? 0 : opening.size());
    }

    /**
     * The open generation of {@code logicalAggregateId}; empty when it has none and never had one.
     *
     * @throws IllegalStateException when it has generations but none is open
     */
    private Optional<AggregateGeneration<LOGICAL_ID>> openGenerationOrRefuseClosedBooks(LogicalAggregateId<LOGICAL_ID> logicalAggregateId) {
        var open = coordinator.resolveCurrentGeneration(logicalAggregateId);
        if (open.isEmpty() && !coordinator.loadGenerations(logicalAggregateId).isEmpty()) {
            throw closedBooks(logicalAggregateId);
        }
        return open;
    }

    private IllegalStateException closedBooks(LogicalAggregateId<LOGICAL_ID> logicalAggregateId) {
        return new IllegalStateException(msg("[{}] The books of logical aggregate '{}' are closed: it has generations, but none is open",
                                             aggregateType,
                                             logicalAggregateId));
    }

    @SuppressWarnings("unchecked")
    private ClosingBooksDeciderState<STATE> load(String streamAggregateId) {
        var state                 = initialState.get();
        var eventOrderOfLastEvent = EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED;
        var stream                = eventStore.fetchStream(aggregateType, streamIdSerializer.deserialize(streamAggregateId));
        if (stream.isPresent()) {
            for (var persistedEvent : stream.get().events().toList()) {
                state = evolver.apply(state, (EVENT) persistedEvent.event().deserialize());
                eventOrderOfLastEvent = persistedEvent.eventOrder();
            }
        }
        return new ClosingBooksDeciderState<>(streamAggregateId, state, eventOrderOfLastEvent);
    }

    private void appendToStream(String streamAggregateId, EventOrder expectedEventOrderOfLastEvent, List<EVENT> events) {
        eventStore.appendToStream(aggregateType,
                                  streamIdSerializer.deserialize(streamAggregateId),
                                  expectedEventOrderOfLastEvent,
                                  events);
    }

    /**
     * What a command's decider decides on, from {@link #current}.
     *
     * @param logicalAggregateId    the logical id the command addressed, if any
     * @param generation            the open generation, or empty for a logical aggregate without one (or no logical id)
     * @param state                 the generation's folded state, or the initial state when there is no generation
     * @param eventOrderOfLastEvent the event order the state was folded to
     */
    public record Current<LOGICAL_ID, STATE>(Optional<LogicalAggregateId<LOGICAL_ID>> logicalAggregateId,
                                             Optional<AggregateGeneration<LOGICAL_ID>> generation,
                                             STATE state,
                                             EventOrder eventOrderOfLastEvent) {
        public Current {
            requireNonNull(logicalAggregateId, "No logicalAggregateId provided");
            requireNonNull(generation, "No generation provided");
            requireNonNull(state, "No state provided");
            requireNonNull(eventOrderOfLastEvent, "No eventOrderOfLastEvent provided");
        }
    }

    /**
     * Builder for {@link ClosingBooksGenerationStreams}.
     */
    public static final class Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> {
        private ConfigurableEventStore<? extends AggregateEventStreamConfiguration>      eventStore;
        private ClosingBooksSetup<LOGICAL_ID, STREAM_ID>                                setup;
        private Class<STREAM_ID>                                                        streamIdType;
        private Supplier<STATE>                                                         initialState;
        private BiFunction<STATE, EVENT, STATE>                                         evolver;
        private ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE>                   rollover;
        private ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<STATE>> onAccessPolicy;

        private Builder() {
        }

        /** Required. Must share its unit-of-work factory with the {@link #setClosingBooksSetup setup}. */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setEventStore(ConfigurableEventStore<? extends AggregateEventStreamConfiguration> eventStore) {
            this.eventStore = requireNonNull(eventStore, "No eventStore provided");
            return this;
        }

        /** Required. Supplies the aggregate type, the coordinator, the generation repository and the stream id serializer. */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setClosingBooksSetup(ClosingBooksSetup<LOGICAL_ID, STREAM_ID> setup) {
            this.setup = requireNonNull(setup, "No closingBooksSetup provided");
            return this;
        }

        /**
         * Optional. The stream id type to register the aggregate type with on the event store, when the event store has
         * no configuration for it yet. Without it such a configuration must already exist.
         */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setStreamIdType(Class<STREAM_ID> streamIdType) {
            this.streamIdType = requireNonNull(streamIdType, "No streamIdType provided");
            return this;
        }

        /** Required. The state of a generation with no events. */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setInitialState(Supplier<STATE> initialState) {
            this.initialState = requireNonNull(initialState, "No initialState provided");
            return this;
        }

        /** Required. Applies one event to the state. */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setEvolver(BiFunction<STATE, EVENT, STATE> evolver) {
            this.evolver = requireNonNull(evolver, "No evolver provided");
            return this;
        }

        /** Required. The closing and opening events of a rollover. */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setRollover(ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE> rollover) {
            this.rollover = requireNonNull(rollover, "No rollover provided");
            return this;
        }

        /**
         * Optional. Evaluated by {@link #current} against an existing generation; {@code CLOSE_AND_OPEN_NEXT} rolls over
         * with the {@link #setRollover rollover} first. Without it, nothing is evaluated on access.
         */
        public Builder<LOGICAL_ID, STREAM_ID, EVENT, STATE> setOnAccessPolicy(ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<STATE>> onAccessPolicy) {
            this.onAccessPolicy = requireNonNull(onAccessPolicy, "No onAccessPolicy provided");
            return this;
        }

        public ClosingBooksGenerationStreams<LOGICAL_ID, STREAM_ID, EVENT, STATE> build() {
            return new ClosingBooksGenerationStreams<>(this);
        }
    }
}
