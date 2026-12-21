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
package dk.trustworks.essentials.components.foundation.messaging.queue;

import org.slf4j.Logger;

import java.time.Duration;
import java.util.concurrent.*;

/**
 * How a {@link DurableQueueConsumer} stops its delivery threads: it takes no new message, lets the handlers already
 * running finish - bounded by {@link DurableQueues#consumerStopTimeout()} - and only interrupts them once that has
 * passed. A handler interrupted inside its unit of work rolls it back, which keeps exactly-once (the message is
 * redelivered) but loses whatever the transaction drew on the way, such as the identity values of rows it was appending.
 * <p>
 * A {@code stop()} called from one of the consumer's own delivery threads - a handler cancelling its own consumer -
 * cannot wait for itself, so it interrupts at once, as every stop did before.
 */
final class GracefulConsumerStop {
    /** The consumer whose message the current thread is delivering, bound for the extent of the delivery */
    private static final ScopedValue<DurableQueueConsumer> DELIVERING_FOR = ScopedValue.newInstance();

    private GracefulConsumerStop() {
    }

    /** Runs {@code delivery} with the current thread marked as delivering for {@code consumer} */
    static void deliveringFor(DurableQueueConsumer consumer, Runnable delivery) {
        ScopedValue.where(DELIVERING_FOR, consumer).run(delivery);
    }

    /**
     * @param durableQueues the queues the consumer belongs to (may be a test double returning {@code null})
     * @return how long a stop waits for the running handlers
     */
    static Duration stopTimeoutOf(DurableQueues durableQueues) {
        var timeout = durableQueues != null ? durableQueues.consumerStopTimeout() : null;
        return timeout != null && !timeout.isNegative() ? timeout : DurableQueues.DEFAULT_CONSUMER_STOP_TIMEOUT;
    }

    /**
     * Shut {@code executor} down, letting the tasks it is running finish for up to {@code timeout}, then interrupt
     * whatever still runs.
     *
     * @return true when every task finished within the timeout
     */
    static boolean drain(ExecutorService executor, Duration timeout, DurableQueueConsumer consumer, Logger log) {
        if ((DELIVERING_FOR.isBound() && DELIVERING_FOR.get() == consumer) || timeout.isZero()) {
            executor.shutdownNow();
            return false;
        }
        executor.shutdown();
        try {
            if (executor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return true;
            }
            log.warn("[{}] '{}' - Message handlers still running {} ms after the consumer began stopping; interrupting them. Their units of work roll " +
                             "back and their messages are redelivered - raise the consumer stop timeout to let them finish",
                     consumer.queueName(), consumer.consumerName(), timeout.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[{}] '{}' - Interrupted while waiting for the running message handlers to finish; interrupting them",
                     consumer.queueName(), consumer.consumerName());
        }
        executor.shutdownNow();
        return false;
    }
}
