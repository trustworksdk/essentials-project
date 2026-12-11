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

package dk.trustworks.essentials.components.workflows.dsl;

import dk.trustworks.essentials.components.workflows.*;

import java.time.Instant;
import java.util.*;

/**
 * The state of a {@link StepWorkflow}: the facts received so far, numbered in history order and indexed by step id.
 * Engine-owned.
 * <p>
 * {@code evolve} appends to the journal in place and returns it: a fold always starts from a fresh
 * {@code initialState}, so two folds never share a journal (the double run relies on that). A journal is never
 * changed by {@code decide}.
 */
public final class StepJournal {
    /**
     * A step's outcome: a result or a failure, and the position of the fact in the journal.
     */
    record Closure(int seq, Object result, Failure failure) {
        boolean failed() {
            return failure != null;
        }
    }

    record Signal(int seq, Object payload) {
    }

    private final WorkflowId                id;
    private final Object                    input;
    private final List<Instant>             timestamps = new ArrayList<>();
    private final Map<StepId, Closure>      closures   = new HashMap<>();
    private final Map<TimerId, Integer>     firedTimers = new HashMap<>();
    private final List<Signal>              signals    = new ArrayList<>();
    private       String                    cancelReason;

    StepJournal(WorkflowId id, Object input) {
        this.id = id;
        this.input = input;
    }

    void record(Fact fact, Instant at) {
        int seq = timestamps.size();
        timestamps.add(at);
        switch (fact) {
            case Fact.Started ignored -> {
            }
            case Fact.ActivityCompleted completed -> closures.putIfAbsent(completed.step(), new Closure(seq, completed.result(), null));
            case Fact.ActivityFailed failed -> closures.putIfAbsent(failed.step(), new Closure(seq, null, failed.failure()));
            case Fact.TimerFired fired -> firedTimers.putIfAbsent(fired.timer(), seq);
            case Fact.SignalReceived signal -> signals.add(new Signal(seq, signal.signal()));
            case Fact.CancelRequested cancel -> {
                if (cancelReason == null) {
                    cancelReason = cancel.reason() != null ? cancel.reason() : "";
                }
            }
        }
    }

    /**
     * @return the instance's id; empty when the journal was made by {@link StepWorkflow#initialState(Object)} without
     * an id (outside the engine)
     */
    public Optional<WorkflowId> workflowId() {
        return Optional.ofNullable(id);
    }

    public Object input() {
        return input;
    }

    /**
     * @return the number of facts folded into the journal, the start included
     */
    public int size() {
        return timestamps.size();
    }

    /**
     * @return the cancellation reason once a {@code CancelRequested} was folded (acted on from phase 5)
     */
    public Optional<String> cancelRequested() {
        return Optional.ofNullable(cancelReason);
    }

    Instant timestampAt(int seq) {
        return timestamps.get(seq);
    }

    Closure closure(StepId step) {
        return closures.get(step);
    }

    Integer timerFired(TimerId timer) {
        return firedTimers.get(timer);
    }

    List<Signal> signals() {
        return signals;
    }

    @Override
    public String toString() {
        return "StepJournal[" + id + ", " + timestamps.size() + " facts, " + closures.size() + " closed steps, " + firedTimers.size() +
               " fired timers, " + signals.size() + " signals]";
    }
}
