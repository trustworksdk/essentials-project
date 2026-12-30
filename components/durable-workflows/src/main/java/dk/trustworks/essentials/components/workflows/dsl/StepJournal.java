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

import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.time.Instant;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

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
    private       int                       cancelSeq  = -1;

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
            case Fact.Upgraded ignored -> {
                // the step code asks for what it asks for; an upgrade adds no journal entry of its own
            }
            case Fact.ActivityCompleted completed -> closures.putIfAbsent(completed.step(), new Closure(seq, completed.result(), null));
            case Fact.ActivityFailed failed -> closures.putIfAbsent(failed.step(), new Closure(seq, null, failed.failure()));
            case Fact.TimerFired fired -> firedTimers.putIfAbsent(fired.timer(), seq);
            case Fact.SignalReceived signal -> signals.add(new Signal(seq, signal.signal()));
            case Fact.CancelRequested cancel -> {
                if (cancelReason == null) {
                    cancelReason = cancel.reason() != null ? cancel.reason() : "";
                    cancelSeq = seq;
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
     * @return the cancellation reason once a {@code CancelRequested} was folded (the DSL then compensates and fails, G46)
     */
    public Optional<String> cancelRequested() {
        return Optional.ofNullable(cancelReason);
    }

    /**
     * The journal as it was before the fact at {@code seq} was folded: what {@code run} saw at that point.
     */
    StepJournal before(int seq) {
        var copy = new StepJournal(id, input);
        copy.timestamps.addAll(timestamps.subList(0, seq));
        closures.forEach((step, closure) -> {
            if (closure.seq() < seq) {
                copy.closures.put(step, closure);
            }
        });
        firedTimers.forEach((timer, firedSeq) -> {
            if (firedSeq < seq) {
                copy.firedTimers.put(timer, firedSeq);
            }
        });
        signals.stream().filter(signal -> signal.seq() < seq).forEach(copy.signals::add);
        if (cancelSeq >= 0 && cancelSeq < seq) {
            copy.cancelReason = cancelReason;
            copy.cancelSeq = cancelSeq;
        }
        return copy;
    }

    /**
     * @return the position of the first {@code CancelRequested} in the journal, or -1
     */
    int cancelSeq() {
        return cancelSeq;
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

    /**
     * The journal as plain data, for a history snapshot (phase 8); {@link #of(Memento)} gives back an equal journal.
     * Not a public JSON contract: a snapshot carries a format number and is ignored when the format changes.
     */
    public record Memento(WorkflowId id,
                          @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object input,
                          List<Instant> timestamps,
                          List<ClosedStep> closures,
                          List<FiredTimer> firedTimers,
                          List<ReceivedSignal> signals,
                          String cancelReason,
                          int cancelSeq) {
    }

    /** A completed or failed step in a {@link Memento} */
    public record ClosedStep(StepId step, int seq,
                             @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object result,
                             Failure failure) {
    }

    /** A fired timer in a {@link Memento} */
    public record FiredTimer(TimerId timer, int seq) {
    }

    /** A received signal in a {@link Memento} */
    public record ReceivedSignal(int seq, @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object payload) {
    }

    /**
     * @return this journal as plain data
     */
    public Memento memento() {
        return new Memento(id, input, List.copyOf(timestamps),
                           closures.entrySet().stream().sorted(Comparator.comparingInt(e -> e.getValue().seq()))
                                   .map(e -> new ClosedStep(e.getKey(), e.getValue().seq(), e.getValue().result(), e.getValue().failure())).toList(),
                           firedTimers.entrySet().stream().sorted(Map.Entry.comparingByValue())
                                      .map(e -> new FiredTimer(e.getKey(), e.getValue())).toList(),
                           signals.stream().map(signal -> new ReceivedSignal(signal.seq(), signal.payload())).toList(),
                           cancelReason, cancelSeq);
    }

    /**
     * @return a journal equal to the one {@code memento} was taken from
     */
    public static StepJournal of(Memento memento) {
        requireNonNull(memento, "No memento provided");
        var journal = new StepJournal(memento.id(), memento.input());
        journal.timestamps.addAll(memento.timestamps());
        memento.closures().forEach(c -> journal.closures.put(c.step(), new Closure(c.seq(), c.result(), c.failure())));
        memento.firedTimers().forEach(t -> journal.firedTimers.put(t.timer(), t.seq()));
        memento.signals().forEach(signal -> journal.signals.add(new Signal(signal.seq(), signal.payload())));
        journal.cancelReason = memento.cancelReason();
        journal.cancelSeq = memento.cancelSeq();
        return journal;
    }

    @Override
    public String toString() {
        return "StepJournal[" + id + ", " + timestamps.size() + " facts, " + closures.size() + " closed steps, " + firedTimers.size() +
               " fired timers, " + signals.size() + " signals]";
    }
}
