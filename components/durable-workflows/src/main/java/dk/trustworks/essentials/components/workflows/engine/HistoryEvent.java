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

package dk.trustworks.essentials.components.workflows.engine;

import dk.trustworks.essentials.components.workflows.*;

import java.time.Instant;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * One entry in an instance's history, as the transition loop records it.
 * <p>
 * Three kinds: a {@link FactEvent} records a fact that was applied (folded with {@code evolve} and passed to
 * {@code decide}); the effect events record what {@code decide} asked for; {@link WorkflowDiverged} and
 * {@link FactIgnored} are the engine's own bookkeeping.
 * <p>
 * <b>Not yet a JSON contract.</b> In phase 1 the history lives in memory only. Phase 3 persists these through the event
 * log and gives each a golden document; from then on their shape is frozen.
 */
public sealed interface HistoryEvent {
    /**
     * @return the timestamp of the transition that recorded this entry
     */
    Instant at();

    /**
     * A history entry that records an applied fact.
     */
    sealed interface FactEvent extends HistoryEvent {
        /**
         * @return the fact as {@code evolve} and {@code decide} see it
         */
        Fact fact();
    }

    // ------------------------------------------------------------------------------------------------ facts

    record WorkflowStarted(WorkflowType type, Object input, Instant at) implements FactEvent {
        public WorkflowStarted {
            requireNonNull(type, "No type provided");
            requireNonNull(at, "No at provided");
        }

        @Override
        public Fact fact() {
            return new Fact.Started(input);
        }
    }

    record ActivityCompleted(StepId step, Object result, Instant at) implements FactEvent {
        @Override
        public Fact fact() {
            return new Fact.ActivityCompleted(step, result);
        }
    }

    record ActivityFailed(StepId step, Failure failure, Instant at) implements FactEvent {
        @Override
        public Fact fact() {
            return new Fact.ActivityFailed(step, failure);
        }
    }

    record TimerFired(TimerId timer, Instant at) implements FactEvent {
        @Override
        public Fact fact() {
            return new Fact.TimerFired(timer);
        }
    }

    record SignalReceived(Object signal, Instant at) implements FactEvent {
        @Override
        public Fact fact() {
            return new Fact.SignalReceived(signal);
        }
    }

    record CancelRequested(String reason, Instant at) implements FactEvent {
        @Override
        public Fact fact() {
            return new Fact.CancelRequested(reason);
        }
    }

    // ------------------------------------------------------------------------------------------------ effects

    /**
     * @param activityType the activity type the request resolved to at this transition (decision G5)
     */
    record ActivityScheduled(StepId step, String activityType, Object request, ActivityOptions options, Instant at) implements HistoryEvent {
    }

    /**
     * @param dueAt the transition's timestamp plus the timer's duration
     */
    record TimerStarted(TimerId timer, Instant dueAt, Instant at) implements HistoryEvent {
    }

    record TimerCancelled(TimerId timer, Instant at) implements HistoryEvent {
    }

    record WorkflowCompleted(Object result, Instant at) implements HistoryEvent {
    }

    record WorkflowFailed(String reason, Instant at) implements HistoryEvent {
    }

    // ------------------------------------------------------------------------------------------------ engine

    /**
     * {@code decide} asked for something that contradicts the history. The instance stops; every later fact is
     * recorded as {@link FactIgnored}.
     */
    record WorkflowDiverged(String reason, Instant at) implements HistoryEvent {
    }

    /**
     * A fact that arrived when the instance could not take it: after it stopped, for a step that is not open, or for a
     * timer that is not pending. Recorded, so nothing is lost, but neither folded nor decided.
     */
    record FactIgnored(Fact fact, String reason, Instant at) implements HistoryEvent {
    }

    /**
     * @return the history entry that records {@code fact} at {@code at}
     */
    static FactEvent of(Fact fact, WorkflowType type, Instant at) {
        requireNonNull(fact, "No fact provided");
        requireNonNull(at, "No at provided");
        return switch (fact) {
            case Fact.Started started -> new WorkflowStarted(type, started.input(), at);
            case Fact.ActivityCompleted completed -> new ActivityCompleted(completed.step(), completed.result(), at);
            case Fact.ActivityFailed failed -> new ActivityFailed(failed.step(), failed.failure(), at);
            case Fact.TimerFired fired -> new TimerFired(fired.timer(), at);
            case Fact.SignalReceived signal -> new SignalReceived(signal.signal(), at);
            case Fact.CancelRequested cancel -> new CancelRequested(cancel.reason(), at);
        };
    }
}
