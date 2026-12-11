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

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Per-step options for an activity.
 *
 * @param retry                the retry schedule
 * @param startToCloseTimeout  how long one attempt may take, including an asynchronous wait for its result
 * @param leaseDuration        how long a claimed attempt may go without a heartbeat
 */
public record ActivityOptions(RetrySchedule retry, Duration startToCloseTimeout, Duration leaseDuration) {
    public ActivityOptions {
        requireNonNull(retry, "No retry provided");
        requireNonNull(startToCloseTimeout, "No startToCloseTimeout provided");
        requireNonNull(leaseDuration, "No leaseDuration provided");
    }

    public static ActivityOptions defaults() {
        return new ActivityOptions(RetrySchedule.defaults(), Duration.ofMinutes(10), Duration.ofMinutes(1));
    }

    public ActivityOptions withRetry(RetrySchedule retry) {
        return new ActivityOptions(retry, startToCloseTimeout, leaseDuration);
    }

    public ActivityOptions withStartToCloseTimeout(Duration timeout) {
        return new ActivityOptions(retry, timeout, leaseDuration);
    }

    public ActivityOptions withLeaseDuration(Duration leaseDuration) {
        return new ActivityOptions(retry, startToCloseTimeout, leaseDuration);
    }
}
