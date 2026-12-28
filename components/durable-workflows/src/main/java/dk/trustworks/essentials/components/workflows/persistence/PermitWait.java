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

package dk.trustworks.essentials.components.workflows.persistence;

import java.time.Duration;
import java.util.*;

/**
 * The wait of a {@link RunActivity} whose claim found no free permit (G35). It travels in the queue message's metadata,
 * so a later delivery can ask the {@link ActivityExecutor} for a free permit without locking the instance or loading
 * its history.
 * <p>
 * The activity type is a hint: an upgrade can change the step while its message waits. So every
 * {@value #WAITS_PER_TRANSITION}th wait goes through the locked transition, which reads the step's current activity type
 * from the history.
 *
 * @param activityType the activity type the claim found no permit for
 * @param waits        how many times the message has been queued again for want of a permit
 */
record PermitWait(String activityType, int waits) {
    /** Of a waiting message's deliveries, one in this many runs the locked transition although no permit is free */
    static final int         WAITS_PER_TRANSITION = 10;
    /** The delay stops growing after this many doublings: a message sleeps through a permit freed meanwhile */
    private static final int MAX_DOUBLINGS        = 2;

    /**
     * @return the wait recorded in {@code metaData}; empty for a message that has not waited for a permit yet
     */
    static Optional<PermitWait> of(Map<String, String> metaData) {
        var activityType = metaData == null ? null : metaData.get(EventLogDurableWorkflows.PERMIT_ACTIVITY_TYPE_METADATA_KEY);
        if (activityType == null) {
            return Optional.empty();
        }
        return Optional.of(new PermitWait(activityType, EventLogDurableWorkflows.waits(metaData, EventLogDurableWorkflows.PERMIT_WAITS_METADATA_KEY)));
    }

    /**
     * @return a copy of {@code metaData} that carries this wait; {@code metaData} itself may be immutable and is left as it is
     */
    Map<String, String> addedTo(Map<String, String> metaData) {
        var copy = new HashMap<>(metaData);
        copy.put(EventLogDurableWorkflows.PERMIT_ACTIVITY_TYPE_METADATA_KEY, activityType);
        copy.put(EventLogDurableWorkflows.PERMIT_WAITS_METADATA_KEY, String.valueOf(waits));
        return copy;
    }

    boolean needsTransition() {
        return waits % WAITS_PER_TRANSITION == 0;
    }

    PermitWait next() {
        return new PermitWait(activityType, waits + 1);
    }

    /**
     * @return the delay of the delivery after this wait: {@code backpressureDelay} for the first wait, doubled for each
     * later one, at most {@value #MAX_DOUBLINGS} times
     */
    Duration delay(Duration backpressureDelay) {
        return backpressureDelay.multipliedBy(1L << Math.clamp(waits - 1L, 0, MAX_DOUBLINGS));
    }
}
