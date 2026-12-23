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

package dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.decider;

import dk.trustworks.essentials.components.eventsourced.aggregates.decider.*;

/**
 * A deliberately neutral decider for the closing-books decider tests: a named counter that is opened, incremented and,
 * at a closing-books boundary, closed with its running total and reopened in the next generation with that total
 * carried forward.
 */
public class CounterDecider implements Decider<CounterDecider.CounterCommand, CounterDecider.CounterEvent, String, CounterDecider.CounterState> {

    public sealed interface CounterCommand {
        String counterId();
    }

    public record OpenCounter(String counterId) implements CounterCommand {
    }

    public record Increment(String counterId, long amount) implements CounterCommand {
    }

    public sealed interface CounterEvent {
        String counterId();
    }

    public record CounterOpened(String counterId) implements CounterEvent {
    }

    public record Incremented(String counterId, long amount) implements CounterEvent {
    }

    /** Closing event: the last event of a generation. */
    public record CounterPeriodClosed(String counterId, long total) implements CounterEvent {
    }

    /** Opening event: the first event of the next generation, carrying the state forward. */
    public record CounterCarriedForward(String counterId, long total) implements CounterEvent {
    }

    public record CounterState(boolean opened, long total, boolean periodClosed) {
        public static final CounterState INITIAL = new CounterState(false, 0, false);
    }

    @Override
    public HandlerResult<String, CounterEvent> handle(CounterCommand cmd, CounterState state) {
        return switch (cmd) {
            case OpenCounter open -> state.opened()
                                     ? HandlerResult.error("Counter '" + open.counterId() + "' is already opened")
                                     : HandlerResult.events(new CounterOpened(open.counterId()));
            case Increment increment -> {
                if (!state.opened()) {
                    yield HandlerResult.error("Counter '" + increment.counterId() + "' is not opened");
                }
                if (state.periodClosed()) {
                    yield HandlerResult.error("Counter '" + increment.counterId() + "' belongs to a closed period");
                }
                yield HandlerResult.events(new Incremented(increment.counterId(), increment.amount()));
            }
        };
    }

    @Override
    public CounterState initialState() {
        return CounterState.INITIAL;
    }

    @Override
    public CounterState applyEvent(CounterEvent event, CounterState state) {
        return switch (event) {
            case CounterOpened ignored -> new CounterState(true, 0, false);
            case Incremented incremented -> new CounterState(true, state.total() + incremented.amount(), false);
            case CounterPeriodClosed closed -> new CounterState(true, closed.total(), true);
            case CounterCarriedForward carried -> new CounterState(true, carried.total(), false);
        };
    }

    @Override
    public boolean isFinal(CounterState state) {
        return false;
    }
}
