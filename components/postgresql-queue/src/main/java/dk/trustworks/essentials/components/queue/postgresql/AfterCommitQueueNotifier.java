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

package dk.trustworks.essentials.components.queue.postgresql;

import dk.trustworks.essentials.components.foundation.messaging.queue.QueueName;
import org.slf4j.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The sending side of {@link QueueChangeNotification#AFTER_COMMIT}: one daemon thread that announces the queue names
 * handed to {@link #queued(QueueName)} - by transactions that have already committed - to the consumers on other
 * instances.
 * <p>
 * Callers only add the queue name to a set and wake the thread, so they never wait for the database. The thread drains
 * the set and gives everything drained to the {@link Sender} at once: while one send is under way, queue names from any
 * number of producers collect in the set and go out together in the next one. A failed send is logged and dropped -
 * notifications are hints, polling is the source of truth.
 * <p>
 * {@link #stop()} sends what is still pending before the thread ends. Queue names handed over while it is stopped are
 * kept and sent after the next {@link #start()}. Each {@link #start()} runs a thread with its own stop signal, so a
 * thread a timed-out {@link #stop()} left behind (stuck in a send) ends after that send and never keeps draining beside
 * the thread of a later {@link #start()}.
 * <p>
 * The thread also runs an optional periodic check - first when it starts, then every {@code periodicCheckInterval} -
 * which {@link PostgresqlDurableQueues} uses to notice the change-notification trigger being installed on the queue
 * table again. It never runs on a producer's thread.
 */
final class AfterCommitQueueNotifier {
    private static final Logger   log                = LoggerFactory.getLogger(AfterCommitQueueNotifier.class);
    /**
     * How long the thread waits for a wake-up before it looks at the set anyway
     */
    private static final Duration IDLE_RECHECK       = Duration.ofMillis(500);
    static final         Duration STOP_JOIN_TIMEOUT  = Duration.ofSeconds(5);

    /**
     * Sends one notification per queue name, in a single statement outside any caller's transaction
     */
    @FunctionalInterface
    interface Sender {
        void send(List<String> queueNames);
    }

    /**
     * One {@link #start()}'s thread and its own stop signal
     */
    private static final class Worker {
        volatile boolean stopRequested;
        /**
         * Only touched by this worker's thread
         */
        long             consecutiveFailures;
        long             nextPeriodicCheckAtNanos;
        Thread           thread;
    }

    private final String      threadName;
    private final Sender      sender;
    private final Runnable    periodicCheck;
    private final Duration    periodicCheckInterval;
    private final Duration    stopJoinTimeout;
    private final Set<String> pending       = ConcurrentHashMap.newKeySet();
    private final Semaphore   wakeUp        = new Semaphore(0);
    private final AtomicLong  sends         = new AtomicLong();
    private final AtomicLong  failedSends   = new AtomicLong();
    /**
     * The current {@link #start()}'s worker; {@code null} while stopped
     */
    private volatile Worker   worker;

    AfterCommitQueueNotifier(String threadName, Sender sender) {
        this(threadName, sender, () -> {
        }, Duration.ofMinutes(5), STOP_JOIN_TIMEOUT);
    }

    /**
     * @param threadName            name of the notifier thread
     * @param sender                sends the notifications
     * @param periodicCheck         run by the notifier thread when it starts and then every {@code periodicCheckInterval};
     *                              a failure is logged at DEBUG and ignored
     * @param periodicCheckInterval how often {@code periodicCheck} runs
     * @param stopJoinTimeout       how long {@link #stop()} waits for the thread to end
     */
    AfterCommitQueueNotifier(String threadName, Sender sender, Runnable periodicCheck, Duration periodicCheckInterval, Duration stopJoinTimeout) {
        this.threadName = requireNonNull(threadName, "No threadName provided");
        this.sender = requireNonNull(sender, "No sender provided");
        this.periodicCheck = requireNonNull(periodicCheck, "No periodicCheck provided");
        this.periodicCheckInterval = requireNonNull(periodicCheckInterval, "No periodicCheckInterval provided");
        this.stopJoinTimeout = requireNonNull(stopJoinTimeout, "No stopJoinTimeout provided");
    }

    /**
     * A transaction that queued a deliverable message to {@code queueName} has committed
     */
    void queued(QueueName queueName) {
        pending.add(requireNonNull(queueName, "No queueName provided").toString());
        wakeUp.release();
    }

    synchronized void start() {
        if (worker != null) {
            return;
        }
        var started = new Worker();
        started.nextPeriodicCheckAtNanos = System.nanoTime();
        worker = started;
        started.thread = Thread.ofPlatform().daemon(true).name(threadName).unstarted(() -> run(started));
        started.thread.start();
    }

    /**
     * Sends what is pending, then stops the thread
     */
    synchronized void stop() {
        var stopping = worker;
        if (stopping == null) {
            return;
        }
        worker = null;
        stopping.stopRequested = true;
        wakeUp.release();
        try {
            stopping.thread.join(stopJoinTimeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (stopping.thread.isAlive()) {
            // It has its own stop signal: it sends what is pending once its current send returns, then ends - it never
            // keeps draining beside the thread of a later start()
            log.warn("'{}' did not stop within {}", threadName, stopJoinTimeout);
        }
    }

    boolean isRunning() {
        return worker != null;
    }

    /**
     * @return how many sends have completed - for tests and benchmarks
     */
    long sends() {
        return sends.get();
    }

    /**
     * @return how many sends have failed - for tests
     */
    long failedSends() {
        return failedSends.get();
    }

    private void run(Worker self) {
        while (true) {
            var stopping = self.stopRequested;
            if (!stopping) {
                runPeriodicCheckIfDue(self);
                try {
                    wakeUp.tryAcquire(IDLE_RECHECK.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    // Only stop() ends the thread; it flushes first
                    Thread.interrupted();
                }
            }
            wakeUp.drainPermits();
            sendPending(self);
            if (stopping) {
                return;
            }
        }
    }

    private void runPeriodicCheckIfDue(Worker self) {
        var now = System.nanoTime();
        if (now - self.nextPeriodicCheckAtNanos < 0) {
            return;
        }
        self.nextPeriodicCheckAtNanos = now + periodicCheckInterval.toNanos();
        try {
            periodicCheck.run();
        } catch (Throwable e) {
            log.debug("'{}' periodic check failed", threadName, e);
        }
    }

    private void sendPending(Worker self) {
        var drained = new ArrayList<String>();
        for (var iterator = pending.iterator(); iterator.hasNext(); ) {
            drained.add(iterator.next());
            iterator.remove();
        }
        if (drained.isEmpty()) {
            return;
        }
        try {
            sender.send(drained);
            sends.incrementAndGet();
            self.consecutiveFailures = 0;
        } catch (Throwable e) {
            failedSends.incrementAndGet();
            // Not re-queued: the consumers find the messages by polling, and a database that is down would otherwise
            // be retried in a tight loop. WARN once per run of failures, so an outage does not flood the log
            if (self.consecutiveFailures++ == 0) {
                log.warn("'{}' could not notify other instances about queues {} - their consumers find the messages by polling. " +
                         "Further failures are logged at DEBUG until a send succeeds", threadName, drained, e);
            } else {
                log.debug("'{}' could not notify other instances about queues {}", threadName, drained, e);
            }
        }
    }
}
