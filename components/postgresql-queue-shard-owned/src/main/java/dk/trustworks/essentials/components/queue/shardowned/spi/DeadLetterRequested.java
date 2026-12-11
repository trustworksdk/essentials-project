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

package dk.trustworks.essentials.components.queue.shardowned.spi;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Thrown by a {@link MessageHandler} to have the message dead-lettered now, on this attempt, whatever the redelivery
 * policy still allows - for a failure that can never succeed on a retry. The counterpart of
 * {@link RedeliveryRequested}.
 * <p>
 * Unlike {@code RedeliveryRequested} it <em>is</em> a failure: the attempt is counted and the {@code QueueObserver} is
 * told of it, and the message then takes the same path as one whose attempts are used up - moved to the dead-letter
 * table under the owner's lease fence, and on the ordered lane its key is blocked behind it. The dead letter's error,
 * and what the observer is told, is {@link #failure()} - what the handler actually threw - not this request.
 * <p>
 * The {@code DurableQueues} adapter throws it for a failure the classic queue would dead-letter on its first delivery:
 * one the consumer's {@code RedeliveryPolicy} classifies as permanent.
 */
public class DeadLetterRequested extends RuntimeException {
    /**
     * @param failure what the handler threw, recorded as the dead letter's error
     */
    public DeadLetterRequested(Throwable failure) {
        super("Dead letter requested: " + requireNonNull(failure, "No failure provided"), failure, false, false);
    }

    /**
     * @return what the handler threw, the reason the message is dead-lettered
     */
    public Throwable failure() {
        return getCause();
    }
}
