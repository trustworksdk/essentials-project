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
 * {@link WorkflowLimitExceededException}.
 */
public final class TransitionLimits {
    public static final int DEFAULT_MAX_SCHEDULED_PER_TRANSITION = 1000;
    public static final int DEFAULT_MAX_PAYLOAD_BYTES            = 256 * 1024;

    private static final TransitionLimits NONE = new TransitionLimits(Integer.MAX_VALUE, Integer.MAX_VALUE, payload -> 0);

    private final int                   maxScheduledPerTransition;
    private final int                   maxPayloadBytes;
    private final ToIntFunction<Object> sizer;

    private TransitionLimits(int maxScheduledPerTransition, int maxPayloadBytes, ToIntFunction<Object> sizer) {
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
        return new TransitionLimits(maxScheduledPerTransition, maxPayloadBytes, sizer);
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

    @Override
    public String toString() {
        return this == NONE ? "TransitionLimits[none]"
                            : "TransitionLimits[maxScheduledPerTransition=" + maxScheduledPerTransition + ", maxPayloadBytes=" + maxPayloadBytes + "]";
    }
}
