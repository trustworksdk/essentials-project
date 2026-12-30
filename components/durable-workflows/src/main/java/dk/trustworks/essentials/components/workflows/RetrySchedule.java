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

package dk.trustworks.essentials.components.workflows;

import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.FailFast.requireTrue;

/**
 * How an activity's failed attempts are retried. Retries belong to the workflow, not the queue: every attempt is
 * recorded in the history.
 *
 * @param initialDelay  the delay before the second attempt
 * @param multiplier    the factor the delay grows by per attempt
 * @param maxDelay      the largest delay
 * @param maxAttempts   the number of attempts in all, 1 or more
 * @param nonRetryable  exception types that stop the retries at once
 */
public record RetrySchedule(Duration initialDelay,
                            double multiplier,
                            Duration maxDelay,
                            int maxAttempts,
                            Set<Class<? extends Throwable>> nonRetryable) {
    public RetrySchedule {
        requireNonNull(initialDelay, "No initialDelay provided");
        requireNonNull(maxDelay, "No maxDelay provided");
        requireTrue(multiplier >= 1.0, "multiplier must be 1.0 or higher");
        requireTrue(maxAttempts >= 1, "maxAttempts must be 1 or higher");
        nonRetryable = Set.copyOf(requireNonNull(nonRetryable, "No nonRetryable provided"));
    }

    /**
     * One second, doubling, at most five minutes, ten attempts.
     */
    public static RetrySchedule defaults() {
        return new RetrySchedule(Duration.ofSeconds(1), 2.0, Duration.ofMinutes(5), 10, Set.of());
    }

    public static RetrySchedule noRetries() {
        return new RetrySchedule(Duration.ZERO, 1.0, Duration.ZERO, 1, Set.of());
    }

    public RetrySchedule withMaxAttempts(int maxAttempts) {
        return new RetrySchedule(initialDelay, multiplier, maxDelay, maxAttempts, nonRetryable);
    }

    /**
     * A copy of this schedule whose non-retryable types also include {@code types}
     *
     * @param types exception types that stop the retries at once, in addition to this schedule's own
     * @return the copy; this schedule is unchanged
     */
    @SafeVarargs
    public final RetrySchedule withNonRetryable(Class<? extends Throwable>... types) {
        requireNonNull(types, "No types provided");
        var combined = new HashSet<Class<? extends Throwable>>(nonRetryable);
        for (var type : types) {
            combined.add(requireNonNull(type, "types contains null"));
        }
        return new RetrySchedule(initialDelay, multiplier, maxDelay, maxAttempts, combined);
    }
}
