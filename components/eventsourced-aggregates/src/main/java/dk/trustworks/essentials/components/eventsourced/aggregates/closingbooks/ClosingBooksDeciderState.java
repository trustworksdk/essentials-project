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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventOrder;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The state of one generation of a decider-based aggregate, as {@link ClosingBooksDeciderCommandHandler} folded it from
 * that generation's event stream. This is the {@code AGGREGATE} a {@link ClosingBooksDecisionPolicy} decides on for a
 * decider, so the built-in evaluator and custom policies work unchanged, e.g.
 * <pre>{@code
 * BuiltInClosingBooksPolicyEvaluator.<ClosingBooksDeciderState<MyState>>builder()
 *         .setEventCountProvider(ClosingBooksDeciderState::eventCount)
 *         .setCurrentPeriodIdProvider(generation -> generation.state().periodId())
 *         ...
 * }</pre>
 *
 * When {@code STATE} implements {@link HasClosingBooksPeriodId}, so does this record, by delegating to it - so the
 * evaluator's {@code HasClosingBooksPeriodId} shortcut works for a decider too.
 *
 * @param streamAggregateId     the stream id of the generation the state was folded from, e.g. {@code Order-17#3}
 * @param state                 the decider state after applying every event of the generation's stream
 * @param eventOrderOfLastEvent the event order of the last event folded, or
 *                              {@link EventOrder#NO_EVENTS_PREVIOUSLY_PERSISTED} for an empty stream
 * @param <STATE>               the decider state type
 */
public record ClosingBooksDeciderState<STATE>(String streamAggregateId,
                                              STATE state,
                                              EventOrder eventOrderOfLastEvent) implements HasClosingBooksPeriodId {
    public ClosingBooksDeciderState {
        requireNonNull(streamAggregateId, "No streamAggregateId provided");
        requireNonNull(state, "No state provided");
        requireNonNull(eventOrderOfLastEvent, "No eventOrderOfLastEvent provided");
    }

    /**
     * @return the number of events in this generation's stream
     */
    public long eventCount() {
        return eventOrderOfLastEvent.longValue() + 1;
    }

    /**
     * @return the state's period id
     * @throws IllegalStateException if {@code STATE} does not implement {@link HasClosingBooksPeriodId}
     */
    @Override
    public String closingBooksPeriodId() {
        if (state instanceof HasClosingBooksPeriodId hasPeriodId) {
            return hasPeriodId.closingBooksPeriodId();
        }
        throw new IllegalStateException("The decider state '" + state.getClass().getName() + "' of '" + streamAggregateId + "' does not implement " +
                                        HasClosingBooksPeriodId.class.getName() + ": implement it, or give the evaluator a currentPeriodIdProvider");
    }
}
