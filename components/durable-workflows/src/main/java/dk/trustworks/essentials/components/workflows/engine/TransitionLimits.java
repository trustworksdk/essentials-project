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

import java.util.function.ToIntFunction;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * The limits a {@link TransitionLoop} enforces on every transition (G49): how many activities one transition may
 * schedule, and how large a payload (workflow input, signal, activity request, workflow result, activity result) may be,
 * measured by {@code sizer} (the persistent engine: bytes of the payload serialized as JSON). A broken limit throws
 * {@link WorkflowLimitExceededException}. The size of an activity failure is limited too, but a larger one is cut, not
 * refused ({@link #bounded(Failure)}).
 */
public final class TransitionLimits {
    public static final int DEFAULT_MAX_SCHEDULED_PER_TRANSITION = 1000;
    public static final int DEFAULT_MAX_PAYLOAD_BYTES            = 256 * 1024;
    /** Default {@link #maxHistoryEvents()} (phase 8) */
    public static final int DEFAULT_MAX_HISTORY_EVENTS           = 10_000;
    /** The most characters of {@link Failure#message()} the persistent engine records ({@link #bounded(Failure)}) */
    public static final int MAX_FAILURE_MESSAGE_LENGTH           = 4096;
    /** The most characters of {@link Failure#exceptionType()} the persistent engine records ({@link #bounded(Failure)}) */
    public static final int MAX_FAILURE_TYPE_LENGTH              = 512;

    private static final TransitionLimits NONE = new TransitionLimits(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, payload -> 0);

    private final int                   maxScheduledPerTransition;
    private final int                   maxPayloadBytes;
    private final int                   maxHistoryEvents;
    private final ToIntFunction<Object> sizer;

    private TransitionLimits(int maxScheduledPerTransition, int maxPayloadBytes, int maxHistoryEvents, ToIntFunction<Object> sizer) {
        requireTrue(maxHistoryEvents >= 1, "maxHistoryEvents must be at least 1");
        this.maxHistoryEvents = maxHistoryEvents;
        requireTrue(maxScheduledPerTransition >= 1, "maxScheduledPerTransition must be at least 1");
        requireTrue(maxPayloadBytes >= 1, "maxPayloadBytes must be at least 1");
        this.maxScheduledPerTransition = maxScheduledPerTransition;
        this.maxPayloadBytes = maxPayloadBytes;
        this.sizer = requireNonNull(sizer, "No sizer provided");
    }

    /**
     * No limits: in-memory loops and shadow runs.
     */
    public static TransitionLimits none() {
        return NONE;
    }

    /**
     * @param sizer the size of a payload in bytes
     */
    public static TransitionLimits of(int maxScheduledPerTransition, int maxPayloadBytes, ToIntFunction<Object> sizer) {
        return new TransitionLimits(maxScheduledPerTransition, maxPayloadBytes, Integer.MAX_VALUE, sizer);
    }

    /**
     * @param maxScheduledPerTransition the most activities one transition may schedule
     * @param maxPayloadBytes           the largest input, signal, request or result, in bytes of JSON
     * @param maxHistoryEvents          the most entries an instance's history (one generation) may hold (phase 8)
     * @param sizer                     a payload's size in bytes of JSON
     */
    public static TransitionLimits of(int maxScheduledPerTransition, int maxPayloadBytes, int maxHistoryEvents, ToIntFunction<Object> sizer) {
        return new TransitionLimits(maxScheduledPerTransition, maxPayloadBytes, maxHistoryEvents, sizer);
    }

    /**
     * @return the most entries one generation's history may hold
     */
    public int maxHistoryEvents() {
        return maxHistoryEvents;
    }

    /**
     * Fails a transition that would grow the history past {@link #maxHistoryEvents()}.
     *
     * @param size  the history size before the transition
     * @param added the entries the transition appends
     * @throws WorkflowLimitExceededException when {@code size + added} is above {@code maxHistoryEvents}
     */
    public void checkHistorySize(WorkflowName type, WorkflowId id, int size, int added) {
        if ((long) size + added > maxHistoryEvents) {
            throw new WorkflowLimitExceededException("maxHistoryEvents",
                                                     "A transition of workflow " + type + "/" + id + " would grow its history from " + size + " to " +
                                                     ((long) size + added) + " entries, above maxHistoryEvents (" + maxHistoryEvents + "). A workflow " +
                                                     "that runs for many rounds (a renewal, a polling loop) should end each round with continueAsNew (ctx.continueAsNew(input) in the " +
                                                     "step DSL, Effect.ContinueAsNew(input) from decide), " +
                                                     "which starts the instance again with a fresh history under a new generation");
        }
    }

    public int maxScheduledPerTransition() {
        return maxScheduledPerTransition;
    }

    public int maxPayloadBytes() {
        return maxPayloadBytes;
    }

    /**
     * @param what what the payload is, e.g. {@code "result of step 'charge'"}
     * @throws WorkflowLimitExceededException when {@code payload} is larger than {@link #maxPayloadBytes()}
     */
    public void checkPayload(String what, WorkflowName type, WorkflowId id, Object payload) {
        if (payload == null || this == NONE) {
            return;
        }
        int size = sizer.applyAsInt(payload);
        if (size > maxPayloadBytes) {
            throw new WorkflowLimitExceededException("maxPayloadBytes",
                                                     "The " + what + " of workflow " + type + "/" + id + " is " + size + " bytes as JSON, above maxPayloadBytes (" +
                                                     maxPayloadBytes + "); pass large data by reference");
        }
    }

    /**
     * @throws WorkflowLimitExceededException when {@code scheduled} is above {@link #maxScheduledPerTransition()}
     */
    public void checkScheduled(WorkflowName type, WorkflowId id, int scheduled) {
        if (scheduled > maxScheduledPerTransition) {
            throw new WorkflowLimitExceededException("maxScheduledPerTransition",
                                                     "A transition of workflow " + type + "/" + id + " schedules " + scheduled +
                                                     " new activities, above maxScheduledPerTransition (" + maxScheduledPerTransition +
                                                     "); split the work into chunks (StepContext.forEachChunk) or child workflows");
        }
    }

    /**
     * An activity failure as the persistent engine records it: a longer message or exception type is cut and ends in a
     * marker giving its original length. It is cut and not refused because a refused failure would leave its step open.
     *
     * @return {@code failure} itself when its message is at most {@link #MAX_FAILURE_MESSAGE_LENGTH} characters and its
     * exception type at most {@link #MAX_FAILURE_TYPE_LENGTH}; otherwise a copy within both, the marker included
     */
    public static Failure bounded(Failure failure) {
        requireNonNull(failure, "No failure provided");
        if (fits(failure.message(), MAX_FAILURE_MESSAGE_LENGTH) && fits(failure.exceptionType(), MAX_FAILURE_TYPE_LENGTH)) {
            return failure;
        }
        return new Failure(cut(failure.exceptionType(), MAX_FAILURE_TYPE_LENGTH), cut(failure.message(), MAX_FAILURE_MESSAGE_LENGTH), failure.timedOut());
    }

    private static boolean fits(String text, int maxLength) {
        return text == null || text.length() <= maxLength;
    }

    private static String cut(String text, int maxLength) {
        if (fits(text, maxLength)) {
            return text;
        }
        var marker = " [cut from " + text.length() + " characters]";
        int end = maxLength - marker.length();
        // never cut a surrogate pair in half: valid Unicode stays valid
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + marker;
    }

    @Override
    public String toString() {
        return this == NONE ? "TransitionLimits[none]"
                            : "TransitionLimits[maxScheduledPerTransition=" + maxScheduledPerTransition + ", maxPayloadBytes=" + maxPayloadBytes +
                              ", maxHistoryEvents=" + maxHistoryEvents + "]";
    }
}
