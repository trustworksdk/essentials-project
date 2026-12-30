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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.time.Instant;
import java.util.List;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * One entry in an instance's history, as the transition loop records it.
 * <p>
 * Three kinds: a {@link FactEvent} records a fact that was applied (folded with {@code evolve} and passed to
 * {@code decide}); the effect events record what {@code decide} asked for; {@link WorkflowDiverged} and
 * {@link FactIgnored} are the engine's own bookkeeping.
 * <p>
 * <b>A JSON contract since phase 3.</b> Each record is the payload of one event in the instance's event-log stream
 * (aggregate type {@code wf_<name>}), serialized by the mapper of
 * {@code dk.trustworks.essentials.components.workflows.persistence.WorkflowJson} and persisted under a stable event name,
 * {@code wf.<RecordName>}, from the table in {@code HistoryEventNames} (decision G32), not its class name: a record may
 * be moved or renamed, as long as its table entry keeps its name. Every record has a golden document in the module's
 * tests that is never regenerated: never rename a component or change a nested type's JSON here. An application
 * object inside a record (an input, a request, a result, a signal) is written wrapped in its class name,
 * {@code {"com.acme.PlaceOrder": {...}}}, so it obeys the Jackson 3 constructor-parameter-name rule like any event
 * payload; a {@code String} or a number is written as it is.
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

    /**
     * @param businessKey the optional business key given to {@code start} ({@link StartOptions}), or {@code null}; added
     *                    in phase 6 and written only when present, so a history written before it reads as having none
     * @param previousSignalIds the signal ids this generation was started with, handed on by a
     *                          {@code continueAsNew} so a redelivery of one of them is still recognised (G156); written
     *                          only when there are any. They are the ids the generation before this one received and,
     *                          when that one started and ended within one continue, the ids it was started with
     */
    record WorkflowStarted(WorkflowType type, @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object input, Instant at,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String businessKey,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> previousSignalIds) implements FactEvent {
        public WorkflowStarted {
            requireNonNull(type, "No type provided");
            requireNonNull(at, "No at provided");
            previousSignalIds = previousSignalIds == null ? List.of() : List.copyOf(previousSignalIds);
        }

        /** A start that carries no signal ids over */
        public WorkflowStarted(WorkflowType type, Object input, Instant at, String businessKey) {
            this(type, input, at, businessKey, List.of());
        }

        /** A start without a business key */
        public WorkflowStarted(WorkflowType type, Object input, Instant at) {
            this(type, input, at, null);
        }

        @Override
        public Fact fact() {
            return new Fact.Started(input);
        }
    }

    record ActivityCompleted(StepId step, @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object result, Instant at) implements FactEvent {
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

    /**
     * @param signalId the optional id the sender gave the signal, or {@code null} (G156); written only when present
     */
    record SignalReceived(@SuppressFBWarnings(value = "JACKSON_UNSAFE_DESERIALIZATION",
                                              justification = "The mapper (WorkflowJson) does not limit the class name read back, but no caller supplies it: Jackson writes it from "
                                                              + "the signal's own class, and it is read from the application's own database. The admin API takes a payload type "
                                                              + "from a caller only through the allow-list in WorkflowPayloadTypes")
                          @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object signal, Instant at,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String signalId) implements FactEvent {
        /** A signal without an id */
        public SignalReceived(Object signal, Instant at) {
            this(signal, at, null);
        }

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
    record ActivityScheduled(StepId step, String activityType, @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object request, ActivityOptions options,
                             Instant at) implements HistoryEvent {
    }

    /**
     * @param dueAt the transition's timestamp plus the timer's duration
     */
    record TimerStarted(TimerId timer, Instant dueAt, Instant at) implements HistoryEvent {
    }

    record TimerCancelled(TimerId timer, Instant at) implements HistoryEvent {
    }

    record WorkflowCompleted(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object result, Instant at) implements HistoryEvent {
    }

    record WorkflowFailed(String reason, Instant at, @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean byEngine) implements HistoryEvent {
        /** A failure {@code decide} asked for ({@code Effect.Fail}) */
        public WorkflowFailed(String reason, Instant at) {
            this(reason, at, false);
        }

        /**
         * A failure the engine itself records, not asked for by {@code decide} (phase 9, e.g. for a limit breach). The
         * replay checks of an upgrade and a shadow run skip it, as they skip the engine's other records
         */
        public static WorkflowFailed byEngine(String reason, Instant at) {
            return new WorkflowFailed(reason, at, true);
        }
    }

    /**
     * An attempt of an activity began (decision G1). Appended by the claim of an external activity (phase 4); the
     * attempt number is the attempt's fencing token.
     *
     * @param attempt    the attempt, starting at 1
     * @param worker     the application instance that claimed the attempt
     * @param leaseUntil when the attempt's lease runs out unless a heartbeat renews it
     */
    record ActivityStarted(StepId step, int attempt, String worker, Instant leaseUntil, Instant at) implements HistoryEvent {
    }

    /**
     * One attempt of an activity failed and the step's {@code RetrySchedule} has attempts left: the next attempt is
     * queued with the backoff as its delivery delay. Not a fact: the definition sees only the step's final
     * {@link ActivityFailed} or {@link ActivityCompleted}.
     *
     * @param attempt     the attempt that failed, starting at 1
     * @param nextAttempt when the next attempt is due
     */
    record ActivityAttemptFailed(StepId step, int attempt, Failure failure, Instant nextAttempt, Instant at) implements HistoryEvent {
    }

    /**
     * The instance was stopped by an operator (decision G1): no compensation runs and its pending timers are dropped.
     * Every later fact is recorded as {@link FactIgnored}.
     */
    record WorkflowTerminated(String reason, Instant at) implements HistoryEvent {
    }

    /**
     * This generation ended with {@code ContinueAsNew}; generation {@code nextGeneration} starts with {@code input}
     * (decisions G3, G9, phase 8). The last entry of its generation, written in the transaction that starts the next.
     */
    record WorkflowContinuedAsNew(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object input, int nextGeneration, Instant at) implements HistoryEvent {
    }

    // ------------------------------------------------------------------------------------------------ engine

    /**
     * {@code decide} asked for something that contradicts the history. The instance stops; every later fact is
     * recorded as {@link FactIgnored}.
     */
    record WorkflowDiverged(String reason, Instant at) implements HistoryEvent {
    }

    /**
     * The instance moved from version {@code from} to version {@code to} (phase 7). From here on it is folded and decided
     * with {@code to}; the events before this one are read through {@code stepIds}, never rewritten. A diverged instance
     * runs again after it (the upgrade's replay proved the new version matches its history).
     */
    record WorkflowUpgraded(WorkflowType from, WorkflowType to, StepIdMap stepIds, Instant at,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ConvertedPayload> payloads) implements HistoryEvent {
        /**
         * @param payloads the values the upgrade's {@code PayloadConversion} changed (design *Versioning* point 3b,
         *                 G143); the entries before this one are read through them. Written only when there are any,
         *                 so an upgrade recorded before conversions existed reads as having none
         */
        public WorkflowUpgraded {
            requireNonNull(from, "No from provided");
            requireNonNull(to, "No to provided");
            requireNonNull(stepIds, "No stepIds provided");
            requireNonNull(at, "No at provided");
            payloads = payloads == null ? List.of() : List.copyOf(payloads);
        }

        /** An upgrade that converts no values */
        public WorkflowUpgraded(WorkflowType from, WorkflowType to, StepIdMap stepIds, Instant at) {
            this(from, to, stepIds, at, List.of());
        }
    }

    /**
     * The fact that the instance was upgraded from {@code from} to {@code to}, delivered to the newer version right
     * after the {@link WorkflowUpgraded} it follows (design *Versioning* point 3b, G145): the point where the newer
     * version can schedule a step that fetches data the older version never held. Unlike {@link WorkflowUpgraded} it
     * changes nothing about how the history is read; it is folded and decided like any other fact.
     */
    record UpgradeAnnounced(WorkflowType from, WorkflowType to, Instant at) implements FactEvent {
        public UpgradeAnnounced {
            requireNonNull(from, "No from provided");
            requireNonNull(to, "No to provided");
            requireNonNull(at, "No at provided");
        }

        @Override
        public Fact fact() {
            return new Fact.Upgraded(from, to);
        }
    }

    /**
     * A diverged instance was resumed on the same version after a fix (G30, G72): {@code decide} ran again for the
     * fact that diverged and matched the history this time. The instance runs again; the new decision's effects follow
     * this record.
     */
    record WorkflowResumed(String reason, Instant at) implements HistoryEvent {
    }

    /**
     * A fact that arrived when the instance could not take it: after it stopped, for a step that is not open, for a
     * timer that is not pending, or a signal whose id was already received. Recorded, but neither folded nor decided. Of
     * the answers given from outside for one attempt of a step only the first ignored one is recorded (G105).
     *
     * @param attempt for an answer given from outside ({@code completeActivity} or {@code failActivity}): the attempt
     *                its token names, else {@code null}; written only when present
     */
    record FactIgnored(Fact fact, String reason, Instant at, @JsonInclude(JsonInclude.Include.NON_NULL) Integer attempt) implements HistoryEvent {
        /** An ignored fact that is not an answer from outside */
        public FactIgnored(Fact fact, String reason, Instant at) {
            this(fact, reason, at, null);
        }
    }

    /**
     * @return the history entry that records {@code fact} at {@code at}, without {@link FactDetails}
     */
    static FactEvent of(Fact fact, WorkflowType type, Instant at) {
        return of(fact, type, at, FactDetails.none());
    }

    /**
     * @param details recorded with a start or a signal; ignored for any other fact
     * @return the history entry that records {@code fact} at {@code at}
     */
    static FactEvent of(Fact fact, WorkflowType type, Instant at, FactDetails details) {
        requireNonNull(fact, "No fact provided");
        requireNonNull(at, "No at provided");
        requireNonNull(details, "No details provided");
        return switch (fact) {
            case Fact.Started started -> new WorkflowStarted(type, started.input(), at, details.businessKey(), details.previousSignalIds());
            case Fact.ActivityCompleted completed -> new ActivityCompleted(completed.step(), completed.result(), at);
            case Fact.ActivityFailed failed -> new ActivityFailed(failed.step(), failed.failure(), at);
            case Fact.TimerFired fired -> new TimerFired(fired.timer(), at);
            case Fact.SignalReceived signal -> new SignalReceived(signal.signal(), at, details.signalId());
            case Fact.CancelRequested cancel -> new CancelRequested(cancel.reason(), at);
            case Fact.Upgraded upgraded -> new UpgradeAnnounced(upgraded.from(), upgraded.to(), at);
        };
    }
}
