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

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * A transition, an activity result or an asynchronous completion broke one of the engine's limits (G49):
 * {@code maxScheduledPerTransition} or {@code maxPayloadBytes}. Retrying cannot help, so it is an
 * {@link IllegalArgumentException}: a queued transition that throws it is dead-lettered on its first delivery by both
 * {@code PostgresqlDurableQueues} and the shard-owned queues (their built-in permanent-error list), unless the error
 * handler of the engine's redelivery policy answers {@code MessageDeliveryVerdict.RETRY} for it, as
 * {@code alwaysRetryOn(...)} does for the types it lists ({@code alwaysRetry()} does not). Raise the limit or fix the
 * definition, then resurrect the message. An activity result that breaks a limit fails the step non-retryably instead.
 */
public final class WorkflowLimitExceededException extends IllegalArgumentException {
    private final String limit;

    public WorkflowLimitExceededException(String limit, String message) {
        super(message);
        this.limit = requireNonNull(limit, "No limit provided");
    }

    /**
     * @return the name of the limit that was broken, e.g. {@code maxPayloadBytes}
     */
    public String limit() {
        return limit;
    }
}
