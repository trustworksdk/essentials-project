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

import org.slf4j.*;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs claimed external and asynchronous activity attempts (decision G36): one virtual thread per attempt, bounded by a
 * global permit count and a per-activity-type one ({@code @WorkflowActivity(maxConcurrent)}). A claim takes its
 * permits before it commits, so an application instance never claims more attempts than it can run; the permits are
 * given back when the attempt's code returns, or when the claim does not commit.
 */
final class ActivityExecutor {
    private static final Logger log = LoggerFactory.getLogger(ActivityExecutor.class);

    private final int                                  maxConcurrentActivities;
    private final Semaphore                            global;
    private final ConcurrentHashMap<String, Semaphore> perType = new ConcurrentHashMap<>();
    private volatile ExecutorService                   executor;
    private volatile boolean                           abandoned;

    ActivityExecutor(int maxConcurrentActivities) {
        if (maxConcurrentActivities < 1) {
            throw new IllegalArgumentException("maxConcurrentActivities must be 1 or higher");
        }
        this.maxConcurrentActivities = maxConcurrentActivities;
        this.global = new Semaphore(maxConcurrentActivities);
    }

    synchronized void start() {
        if (executor == null) {
            abandoned = false;
            executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("wf-activity-", 0).factory());
        }
    }

    /**
     * Stops taking attempts and gives the running ones {@code gracePeriod} to finish and record their results
     * (decision G45). Attempts still running after it are interrupted and {@link #isAbandoned() abandoned}: their
     * results are not recorded, so each times out at its deadline.
     */
    synchronized void stop(Duration gracePeriod) {
        var current = executor;
        if (current == null) {
            return;
        }
        current.shutdown();
        try {
            if (!gracePeriod.isZero() && !gracePeriod.isNegative() && current.awaitTermination(gracePeriod.toMillis(), TimeUnit.MILLISECONDS)) {
                executor = null;
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        abandoned = true;
        var running = current.shutdownNow();
        log.info("Interrupted the activity attempts still running after the shutdown grace period of {}; they time out at their deadlines ({} not started)",
                 gracePeriod, running.size());
        executor = null;
    }

    /**
     * @return true once {@link #stop(Duration)} has interrupted the attempts still running after its grace period;
     * their results are not recorded
     */
    boolean isAbandoned() {
        return abandoned;
    }

    boolean isRunning() {
        var current = executor;
        return current != null && !current.isShutdown();
    }

    /**
     * @return a permit for one attempt of {@code activityType}; empty when this application instance already runs
     * {@code maxConcurrentOfType} attempts of the type, or its global maximum
     */
    Optional<Permit> tryAcquire(String activityType, int maxConcurrentOfType) {
        if (!global.tryAcquire()) {
            return Optional.empty();
        }
        var ofType = perType.computeIfAbsent(activityType, t -> new Semaphore(maxConcurrentOfType));
        if (!ofType.tryAcquire()) {
            global.release();
            return Optional.empty();
        }
        return Optional.of(new Permit(ofType));
    }

    /**
     * @return whether {@link #tryAcquire} would have found a permit just now; takes none, so another claim may take it first
     */
    boolean hasFreePermit(String activityType) {
        var ofType = perType.get(activityType);
        return global.availablePermits() > 0 && (ofType == null || ofType.availablePermits() > 0);
    }

    /**
     * Runs {@code attempt} on a virtual thread and gives the permit back when it returns. When the executor is not
     * running, the permit is given back at once and nothing runs.
     *
     * @return true when the attempt was handed to a thread
     */
    boolean submit(Permit permit, Runnable attempt) {
        var current = executor;
        if (current == null) {
            permit.release();
            return false;
        }
        try {
            current.execute(() -> {
                try {
                    attempt.run();
                } catch (Throwable t) {
                    log.error("An activity attempt failed outside the engine's handling", t);
                } finally {
                    permit.release();
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            permit.release();
            return false;
        }
    }

    /**
     * @return the global permits not in use
     */
    int availablePermits() {
        return global.availablePermits();
    }

    /**
     * @return the permits of {@code activityType} not in use, or {@code -1} before its first attempt
     */
    int availablePermits(String activityType) {
        var ofType = perType.get(activityType);
        return ofType == null ? -1 : ofType.availablePermits();
    }

    int maxConcurrentActivities() {
        return maxConcurrentActivities;
    }

    /**
     * One attempt's permits; {@link #release()} is idempotent.
     */
    final class Permit {
        private final Semaphore     ofType;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(Semaphore ofType) {
            this.ofType = ofType;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                ofType.release();
                global.release();
            }
        }
    }
}
