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

import dk.trustworks.essentials.components.eventsourced.aggregates.decider.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.AggregateEventStreamConfiguration;
import org.slf4j.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * A {@link CommandHandler} for a typed {@link Decider} whose aggregate closes its books: commands address the stable
 * logical aggregate id, and every command runs against the open generation's event stream.
 * <p>
 * Compared with {@link CommandHandler#deciderBasedCommandHandler}:
 * <ul>
 *     <li><b>First generation:</b> a command for a logical aggregate with no generation yet opens generation 1 - but
 *     only when the decider emits events, in the command's unit of work, so a rejected command leaves nothing behind.
 *     A logical aggregate whose generations are all closed (closed without a next one) is refused with an
 *     {@link IllegalStateException}, instead of being started again from the initial state.</li>
 *     <li><b>Expected event order:</b> events are appended at once, at the event order the state was folded to. A
 *     command that races a rollover, or another command, on the same generation fails with an optimistic append
 *     conflict and rolls back its unit of work; nothing lands after a generation's closing events.</li>
 *     <li><b>Rollover with carried-forward state:</b> {@link #rollover(LogicalAggregateId)}, the policy evaluated on
 *     access, and {@link #asScanRollover()} for the scheduled scan all close a generation the same way: under the
 *     generation lock and in one unit of work, the {@link ClosingBooksDeciderRollover}'s closing events are appended to
 *     the old stream at its expected event order, the generation is swapped, and the opening events are appended to
 *     the new stream.</li>
 *     <li><b>On-access policy (opt-in):</b> with {@link Builder#setOnAccessPolicy}, the policy is evaluated against the
 *     folded state before the decider handles a command, and the command then runs against the generation that is
 *     open afterwards.</li>
 * </ul>
 * Snapshots are not supported: closing the books is what keeps the streams short here.
 * <p>
 * The {@link ClosingBooksSetup} and the event store must share one unit-of-work factory, so the generation rows and the
 * events commit or roll back together. Every method must be called inside a unit of work.
 *
 * @param <LOGICAL_ID> the logical aggregate id type
 * @param <STREAM_ID>  the generation stream id type, as configured on the event store for the aggregate type
 * @param <COMMAND>    the decider's command type
 * @param <EVENT>      the decider's event type
 * @param <ERROR>      the decider's error type
 * @param <STATE>      the decider's state type
 */
public final class ClosingBooksDeciderCommandHandler<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> implements CommandHandler<COMMAND, EVENT, ERROR>, ClosingBooksRolloverProvider {
    private static final Logger log = LoggerFactory.getLogger(ClosingBooksDeciderCommandHandler.class);

    private final ConfigurableEventStore<? extends AggregateEventStreamConfiguration> eventStore;
    private final ClosingBooksGenerationStreams<LOGICAL_ID, STREAM_ID, EVENT, STATE>  generationStreams;
    private final AggregateIdResolver<COMMAND, LOGICAL_ID>                           logicalAggregateIdFromCommandResolver;
    private final AggregateIdResolver<EVENT, LOGICAL_ID>                             logicalAggregateIdFromEventResolver;
    private final Decider<COMMAND, EVENT, ERROR, STATE>                              decider;

    private ClosingBooksDeciderCommandHandler(Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> builder) {
        this.eventStore = requireNonNull(builder.eventStore, "No eventStore provided");
        this.logicalAggregateIdFromCommandResolver = requireNonNull(builder.logicalAggregateIdFromCommandResolver, "No logicalAggregateIdFromCommandResolver provided");
        this.logicalAggregateIdFromEventResolver = requireNonNull(builder.logicalAggregateIdFromEventResolver, "No logicalAggregateIdFromEventResolver provided");
        this.decider = requireNonNull(builder.decider, "No decider provided");
        var streams = ClosingBooksGenerationStreams.<LOGICAL_ID, STREAM_ID, EVENT, STATE>builder()
                                                   .setEventStore(eventStore)
                                                   .setClosingBooksSetup(requireNonNull(builder.setup, "No closingBooksSetup provided"))
                                                   .setInitialState(decider::initialState)
                                                   .setEvolver((state, event) -> decider.applyEvent(event, state))
                                                   .setRollover(requireNonNull(builder.rollover, "No rollover provided"));
        if (builder.streamIdType != null) {
            streams.setStreamIdType(builder.streamIdType);
        }
        if (builder.onAccessPolicy != null) {
            streams.setOnAccessPolicy(builder.onAccessPolicy);
        }
        this.generationStreams = streams.build();
    }

    /**
     * @return a new builder
     */
    public static <LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> builder() {
        return new Builder<>();
    }

    public AggregateType aggregateType() {
        return generationStreams.aggregateType();
    }

    /**
     * The class the {@link ClosingBooksSetup} was built for - for a decider, its state class. The Spring Boot starter's
     * lifecycle validator accepts a bean of this handler as the rollover for that class, in place of a
     * {@link TypedClosingBooksNextGenerationFactory}.
     */
    @Override
    public Class<?> aggregateImplementationType() {
        return generationStreams.aggregateImplementationType();
    }

    @Override
    public HandlerResult<ERROR, EVENT> handle(COMMAND cmd) {
        requireNonNull(cmd, "No command provided");
        var unitOfWork = eventStore.getUnitOfWorkFactory().getRequiredUnitOfWork();
        var current    = generationStreams.current(logicalAggregateIdFromCommandResolver.resolveFrom(cmd).map(LogicalAggregateId::new));
        var result     = decider.handle(cmd, current.state());
        if (result.isError()) {
            log.debug("[{}] Command '{}' for logical aggregate '{}' was rejected: {}", aggregateType(), cmd.getClass().getName(), current.logicalAggregateId(), result.asError().error());
            unitOfWork.markAsRollbackOnly();
            return result;
        }
        generationStreams.append(current, result.asSuccess().events(), logicalAggregateIdFromEventResolver::resolveFrom);
        return result;
    }

    /**
     * Close the open generation of {@code logicalAggregateId} and open the next one with the {@link ClosingBooksDeciderRollover}'s
     * closing and opening events, under the generation lock and in the current unit of work.
     *
     * @return the newly opened generation
     * @throws IllegalStateException if the logical aggregate has no open generation
     */
    public AggregateGeneration<LOGICAL_ID> rollover(LogicalAggregateId<LOGICAL_ID> logicalAggregateId) {
        return generationStreams.rollover(logicalAggregateId);
    }

    /**
     * The rollover for a scheduled scan's {@code CLOSE_AND_OPEN_NEXT}:
     * {@code DefaultClosingBooksScheduledScanProcessor.Builder.setScanRollover(handler.asScanRollover())}, together with
     * {@link #aggregateLoader()}.
     */
    public ClosingBooksScanRollover<LOGICAL_ID, ClosingBooksDeciderState<STATE>> asScanRollover() {
        return generationStreams.asScanRollover();
    }

    /**
     * Folds a generation's stream into a {@link ClosingBooksDeciderState}, for a scheduled scan:
     * {@code DefaultClosingBooksScheduledScanProcessor.Builder.setAggregateLoader(handler.aggregateLoader())}.
     * An empty stream loads as empty.
     */
    public ClosingBooksAggregateLoader<ClosingBooksDeciderState<STATE>> aggregateLoader() {
        return generationStreams.aggregateLoader();
    }

    /**
     * Builder for {@link ClosingBooksDeciderCommandHandler}.
     */
    public static final class Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> {
        private ConfigurableEventStore<? extends AggregateEventStreamConfiguration>      eventStore;
        private ClosingBooksSetup<LOGICAL_ID, STREAM_ID>                                setup;
        private Class<STREAM_ID>                                                        streamIdType;
        private AggregateIdResolver<COMMAND, LOGICAL_ID>                                logicalAggregateIdFromCommandResolver;
        private AggregateIdResolver<EVENT, LOGICAL_ID>                                  logicalAggregateIdFromEventResolver;
        private Decider<COMMAND, EVENT, ERROR, STATE>                                   decider;
        private ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE>                   rollover;
        private ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<STATE>> onAccessPolicy;

        private Builder() {
        }

        /** Required. Must share its unit-of-work factory with the {@link #setClosingBooksSetup setup}. */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setEventStore(ConfigurableEventStore<? extends AggregateEventStreamConfiguration> eventStore) {
            this.eventStore = requireNonNull(eventStore, "No eventStore provided");
            return this;
        }

        /** Required. Supplies the aggregate type, the coordinator, the generation repository and the stream id serializer. */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setClosingBooksSetup(ClosingBooksSetup<LOGICAL_ID, STREAM_ID> setup) {
            this.setup = requireNonNull(setup, "No closingBooksSetup provided");
            return this;
        }

        /**
         * Optional. The stream id type to register the aggregate type with on the event store, when the event store has
         * no configuration for it yet. Without it such a configuration must already exist.
         */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setStreamIdType(Class<STREAM_ID> streamIdType) {
            this.streamIdType = requireNonNull(streamIdType, "No streamIdType provided");
            return this;
        }

        /** Required. The logical aggregate id a command addresses; empty for a command that creates a new aggregate. */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setLogicalAggregateIdFromCommandResolver(AggregateIdResolver<COMMAND, LOGICAL_ID> resolver) {
            this.logicalAggregateIdFromCommandResolver = requireNonNull(resolver, "No logicalAggregateIdFromCommandResolver provided");
            return this;
        }

        /** Required. The logical aggregate id of an event; used for a command whose id is empty. */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setLogicalAggregateIdFromEventResolver(AggregateIdResolver<EVENT, LOGICAL_ID> resolver) {
            this.logicalAggregateIdFromEventResolver = requireNonNull(resolver, "No logicalAggregateIdFromEventResolver provided");
            return this;
        }

        /** Required. */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setDecider(Decider<COMMAND, EVENT, ERROR, STATE> decider) {
            this.decider = requireNonNull(decider, "No decider provided");
            return this;
        }

        /** Required. The closing and opening events of a rollover. */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setRollover(ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE> rollover) {
            this.rollover = requireNonNull(rollover, "No rollover provided");
            return this;
        }

        /**
         * Optional. Evaluated before every command against an existing generation; {@code CLOSE_AND_OPEN_NEXT} rolls
         * over with the {@link #setRollover rollover} before the command is handled. Without it, nothing is evaluated on
         * access.
         */
        public Builder<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> setOnAccessPolicy(ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<STATE>> onAccessPolicy) {
            this.onAccessPolicy = requireNonNull(onAccessPolicy, "No onAccessPolicy provided");
            return this;
        }

        public ClosingBooksDeciderCommandHandler<LOGICAL_ID, STREAM_ID, COMMAND, EVENT, ERROR, STATE> build() {
            return new ClosingBooksDeciderCommandHandler<>(this);
        }
    }
}
