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

import java.util.List;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The domain part of closing the books for a decider-based aggregate: which events end a generation, and which events
 * start the next one with the state that must survive the boundary. {@link ClosingBooksDeciderCommandHandler} does the
 * rest - the generation lock, the unit of work, the expected event order on the closing stream and the generation
 * swap.
 *
 * <pre>{@code
 * ClosingBooksDeciderRollover.of(
 *         context -> List.of(new PeriodClosed(id(context), context.aggregate().state().summary())),
 *         (logicalId, nextGeneration, closedState) -> List.of(new PeriodOpened(logicalId.value(), closedState.summary())))
 * }</pre>
 *
 * @param <LOGICAL_ID> the logical aggregate id type
 * @param <EVENT>      the decider's event type
 * @param <STATE>      the decider's state type
 */
public interface ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE> {
    /**
     * The events that end the generation being closed. They are appended to its stream at the event order its state
     * was folded to, so a command that appends to the same generation concurrently makes one of the two fail with an
     * optimistic append conflict instead of landing in a closed generation.
     *
     * @param context the logical id, the generation being closed and its folded state ({@code context.aggregate()})
     * @return at least one event; an empty list fails the rollover, because without a closing event the concurrent
     * command described above would not conflict
     */
    List<EVENT> closingEvents(ClosingBooksEvaluationContext<LOGICAL_ID, ClosingBooksDeciderState<STATE>> context);

    /**
     * The events that start the next generation. They are the first events of its stream, so they must carry
     * everything the decider needs from the earlier generations - the carried-forward state, and anything the decider
     * checks in its history (e.g. "already created"). An empty list leaves the next generation's stream empty, so its
     * state starts from {@code decider.initialState()}.
     *
     * @param logicalAggregateId the logical aggregate id
     * @param nextGeneration     the generation just opened
     * @param closedState        the state of the closed generation with the closing events applied
     * @return the opening events, possibly empty
     */
    List<EVENT> openingEvents(LogicalAggregateId<LOGICAL_ID> logicalAggregateId,
                              AggregateGeneration<LOGICAL_ID> nextGeneration,
                              STATE closedState);

    /**
     * Opening events with a signature this interface's {@link #openingEvents} method uses.
     */
    @FunctionalInterface
    interface OpeningEvents<LOGICAL_ID, EVENT, STATE> {
        List<EVENT> openingEvents(LogicalAggregateId<LOGICAL_ID> logicalAggregateId,
                                  AggregateGeneration<LOGICAL_ID> nextGeneration,
                                  STATE closedState);
    }

    /**
     * Create a rollover from two functions.
     *
     * @param closingEvents the closing events, see {@link #closingEvents}
     * @param openingEvents the opening events, see {@link #openingEvents}
     */
    static <LOGICAL_ID, EVENT, STATE> ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, STATE> of(Function<ClosingBooksEvaluationContext<LOGICAL_ID, ClosingBooksDeciderState<STATE>>, List<EVENT>> closingEvents,
                                                                                               OpeningEvents<LOGICAL_ID, EVENT, STATE> openingEvents) {
        requireNonNull(closingEvents, "No closingEvents provided");
        requireNonNull(openingEvents, "No openingEvents provided");
        return new ClosingBooksDeciderRollover<>() {
            @Override
            public List<EVENT> closingEvents(ClosingBooksEvaluationContext<LOGICAL_ID, ClosingBooksDeciderState<STATE>> context) {
                return closingEvents.apply(context);
            }

            @Override
            public List<EVENT> openingEvents(LogicalAggregateId<LOGICAL_ID> logicalAggregateId,
                                             AggregateGeneration<LOGICAL_ID> nextGeneration,
                                             STATE closedState) {
                return openingEvents.openingEvents(logicalAggregateId, nextGeneration, closedState);
            }
        };
    }
}
