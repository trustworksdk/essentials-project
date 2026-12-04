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

import dk.trustworks.essentials.components.foundation.IOExceptionUtil;
import dk.trustworks.essentials.shared.concurrent.ThreadFactoryBuilder;
import org.slf4j.*;

import java.time.*;
import java.time.temporal.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Implementation support for a {@link DurableQueues} that recovers claimed messages by age
 * ({@code PostgresqlDurableQueues}, {@code MongoDurableQueues}) - not an application API.
 * <p>
 * Keeps the claims of the messages one queue instance is handling from being taken back as stuck while their handlers
 * still run. Recovery of a claimed message is by age: the stuck-message reset takes back any claim whose delivery
 * timestamp is older than {@code messageHandlingTimeout}. Without a refresh, a handler that runs longer than that on a
 * live instance gets its message delivered a second time beside it. This class remembers each message the instance has
 * claimed and not yet finished with (acknowledged, retried, dead-lettered, released or deleted), and on every
 * {@link #interval()} asks the {@link Refresher} to set the delivery timestamp to now, in one batched write, for those
 * that have gone {@link #interval()} without a write - so a handler faster than the interval costs no database write
 * at all. Tracking is in memory only: {@link #track(QueuedMessage)} and {@link #release(QueueEntryId)} are a map put
 * and remove.
 * <p>
 * The refresh must be fenced by the {@link Refresher}: a message is only updated while it is still being delivered with
 * the delivery timestamp this instance last wrote, so it never extends a claim another instance has taken since. A
 * message the refresh does not find any more is forgotten. After {@link #maxRefreshDuration()} a message is no longer
 * refreshed and a WARN is logged once, so a handler that hangs is still taken back by the reset.
 * <p>
 * Timing margin: a claim is refreshed by the first tick that finds it at least {@link #interval()} (a third of the
 * message-handling timeout) without a write, and ticks run {@link #interval()} apart (fixed delay, so plus the duration
 * of the previous refresh). A claim written just after a tick is therefore not due on the next one, so the worst-case
 * gap between two writes of the same claim is about two intervals - about two thirds of the message-handling timeout -
 * plus the duration of a refresh. The remaining third of the timeout must absorb a slow or failed refresh, the
 * heartbeat thread being scheduled late, and the clock difference between this instance (which writes the delivery
 * timestamp from its own clock) and the instance running the stuck-message reset (which compares it with its own).
 * A clock skew between instances approaching a third of the timeout, or a refresh that fails, can let a live handler's
 * message be taken back and delivered a second time; a failed refresh is logged at WARN (once per run of failures).
 */
public final class ClaimHeartbeat {
    private static final Logger log = LoggerFactory.getLogger(ClaimHeartbeat.class);

    /**
     * A common choice for how many {@code messageHandlingTimeout}s a running handler's claim is kept alive, once the heartbeat is enabled
     * ({@code setMaxClaimRefreshDuration} on the queue builders, which leave the heartbeat off by default)
     */
    public static final int DEFAULT_MAX_REFRESH_TIMEOUT_MULTIPLIER = 10;

    /**
     * Writes the heartbeat: for each claim, set the delivery timestamp to {@code now} where the message is still being
     * delivered with the given delivery timestamp
     */
    @FunctionalInterface
    public interface Refresher {
        /**
         * @param claims the claims to refresh - id to the delivery timestamp this instance last wrote
         * @param now    the new delivery timestamp, truncated to the database's precision
         * @return the ids that were refreshed; a claim left out is no longer held by this instance
         */
        Set<QueueEntryId> refresh(Map<QueueEntryId, Instant> claims, Instant now);
    }

    private static final class Claim {
        final QueueName queueName;
        final long      claimedAtNanos;
        volatile Instant deliveryTs;
        volatile long    lastWrittenNanos;

        Claim(QueueName queueName, Instant deliveryTs, long claimedAtNanos) {
            this.queueName = queueName;
            this.deliveryTs = deliveryTs;
            this.claimedAtNanos = claimedAtNanos;
            this.lastWrittenNanos = claimedAtNanos;
        }
    }

    private final ConcurrentMap<QueueEntryId, Claim> claims = new ConcurrentHashMap<>();
    private final Duration                           interval;
    private final Duration                           maxRefreshDuration;
    private final Refresher                          refresher;
    private final LongSupplier                       nanoClock;
    private final Supplier<Instant>                  clock;
    private final TemporalUnit                       precision;
    private final String                             threadName;
    private       ScheduledExecutorService           executor;
    /**
     * Only touched by the heartbeat thread: refreshes failed in a row, so a failure is logged at WARN once per run of
     * failures
     */
    private       long                               consecutiveFailures;

    /**
     * The common max refresh duration: {@link #DEFAULT_MAX_REFRESH_TIMEOUT_MULTIPLIER} x the timeout
     *
     * @param messageHandlingTimeout the queue's message-handling timeout
     * @return that max refresh duration
     */
    public static Duration defaultMaxRefreshDuration(Duration messageHandlingTimeout) {
        return requireNonNull(messageHandlingTimeout, "No messageHandlingTimeout provided").multipliedBy(DEFAULT_MAX_REFRESH_TIMEOUT_MULTIPLIER);
    }

    /**
     * What a queue reports as {@link DurableQueues#messageHandlingTimeout()} with this heartbeat: how long a handler may
     * run before its message may be delivered again beside it - the larger of the timeout and the max refresh duration
     *
     * @param messageHandlingTimeout the queue's message-handling timeout
     * @param maxRefreshDuration     the max refresh duration ({@link Duration#ZERO} when the heartbeat is disabled)
     * @return the larger of the two
     */
    public static Duration effectiveMessageHandlingTimeout(Duration messageHandlingTimeout, Duration maxRefreshDuration) {
        return maxRefreshDuration.compareTo(messageHandlingTimeout) > 0 ? maxRefreshDuration : messageHandlingTimeout;
    }

    /**
     * A heartbeat for a queue with the given message-handling timeout: it runs, and refreshes a claim that has gone
     * that long without a write, every third of the timeout.
     * <p>
     * The worst-case gap between two writes of a claim is about two thirds of the timeout plus the duration of a
     * refresh (see the class documentation); the last third must absorb a slow or failed refresh, scheduling delay and
     * the clock skew between this instance and the one running the stuck-message reset.
     *
     * @param messageHandlingTimeout the queue's message-handling timeout
     * @param maxRefreshDuration     how long after its claim a message stops being refreshed; {@link Duration#ZERO} disables the heartbeat
     * @param refresher              writes the heartbeat, fenced on the delivery timestamp this instance last wrote
     * @param precision              the precision the database stores the delivery timestamp with (e.g. {@link ChronoUnit#MICROS}
     *                               for PostgreSQL, {@link ChronoUnit#MILLIS} for MongoDB), so the value the refresh writes is the
     *                               value the next refresh fences on
     * @param threadName             name of the heartbeat thread
     * @return the heartbeat; {@link #start()} it with the queue
     */
    public static ClaimHeartbeat forMessageHandlingTimeout(Duration messageHandlingTimeout,
                                                           Duration maxRefreshDuration,
                                                           Refresher refresher,
                                                           TemporalUnit precision,
                                                           String threadName) {
        requireNonNull(messageHandlingTimeout, "No messageHandlingTimeout provided");
        return new ClaimHeartbeat(Duration.ofMillis(Math.max(1, messageHandlingTimeout.toMillis() / 3)),
                                  maxRefreshDuration,
                                  refresher,
                                  System::nanoTime,
                                  Instant::now,
                                  precision,
                                  threadName);
    }

    /**
     * @param interval           how often the heartbeat runs, and how long a claim may go without a write before it is refreshed
     * @param maxRefreshDuration how long after its claim a message stops being refreshed; {@link Duration#ZERO} disables the heartbeat
     * @param refresher          writes the heartbeat
     * @param nanoClock          {@link System#nanoTime()}, or a test clock
     * @param clock              {@link Instant#now()}, or a test clock
     * @param precision          the precision the database stores the delivery timestamp with
     * @param threadName         name of the heartbeat thread
     */
    ClaimHeartbeat(Duration interval,
                   Duration maxRefreshDuration,
                   Refresher refresher,
                   LongSupplier nanoClock,
                   Supplier<Instant> clock,
                   TemporalUnit precision,
                   String threadName) {
        this.interval = requireNonNull(interval, "No interval provided");
        requireTrue(interval.toMillis() > 0, "interval must be at least 1 ms");
        this.maxRefreshDuration = requireNonNull(maxRefreshDuration, "No maxRefreshDuration provided");
        requireFalse(maxRefreshDuration.isNegative(), "maxRefreshDuration must not be negative");
        this.refresher = requireNonNull(refresher, "No refresher provided");
        this.nanoClock = requireNonNull(nanoClock, "No nanoClock provided");
        this.clock = requireNonNull(clock, "No clock provided");
        this.precision = requireNonNull(precision, "No precision provided");
        this.threadName = requireNonNull(threadName, "No threadName provided");
    }

    public boolean isEnabled() {
        return !maxRefreshDuration.isZero();
    }

    public Duration interval() {
        return interval;
    }

    public Duration maxRefreshDuration() {
        return maxRefreshDuration;
    }

    /**
     * Remember a message this instance has just claimed. Cheap: one map put, no database access
     */
    public void track(QueuedMessage claimed) {
        if (!isEnabled() || claimed == null || !claimed.isBeingDelivered() || claimed.getDeliveryTimestamp() == null) {
            return;
        }
        claims.put(claimed.getId(), new Claim(claimed.getQueueName(), claimed.getDeliveryTimestamp().toInstant(), nanoClock.getAsLong()));
    }

    public void track(Optional<QueuedMessage> claimed) {
        claimed.ifPresent(this::track);
    }

    public void track(Collection<QueuedMessage> claimed) {
        if (!isEnabled()) {
            return;
        }
        claimed.forEach(this::track);
    }

    /**
     * Forget a message: its delivery ended (acknowledged, retried, dead-lettered, released or deleted). O(1), no
     * database access.
     * <p>
     * Releasing by id alone is correct even when this instance holds a newer claim of the same message (the message
     * was taken back as stuck and claimed again while the first handler still ran): acknowledge, retry and dead-letter
     * act on the message's row/document by its id alone, so the operation that ends one delivery overwrites the newer
     * claim in the database as well. A refresh of that newer claim would no longer match its fence anyway, so there is
     * nothing left to keep alive.
     *
     * @param queueEntryId the id of the message whose delivery ended; {@code null} is ignored
     */
    public void release(QueueEntryId queueEntryId) {
        if (queueEntryId != null) {
            claims.remove(queueEntryId);
        }
    }

    public int trackedCount() {
        return claims.size();
    }

    public boolean isTracked(QueueEntryId queueEntryId) {
        return claims.containsKey(queueEntryId);
    }

    public synchronized void start() {
        if (!isEnabled() || executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(ThreadFactoryBuilder.builder()
                                                                                  .nameFormat(threadName + "-%d")
                                                                                  .daemon(true)
                                                                                  .build());
        executor.scheduleWithFixedDelay(this::tickSafely, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        log.debug("Started the claim heartbeat '{}' with interval {} ms, refreshing a claim for at most {} ms",
                  threadName, interval.toMillis(), maxRefreshDuration.toMillis());
    }

    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("The claim heartbeat '{}' did not stop within 5 seconds", threadName);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
        claims.clear();
    }

    public synchronized boolean isRunning() {
        return executor != null && !executor.isShutdown();
    }

    private void tickSafely() {
        try {
            tick();
            if (consecutiveFailures > 0) {
                log.info("The claim heartbeat '{}' refreshes claims again after {} failed attempt(s)", threadName, consecutiveFailures);
                consecutiveFailures = 0;
            }
        } catch (Throwable e) {
            if (consecutiveFailures++ == 0 && !IOExceptionUtil.isIOException(e)) {
                log.error("The claim heartbeat '{}' failed with an unexpected error ({} claims tracked). Until a refresh succeeds, a running " +
                                  "handler's message may be taken back as stuck once its claim is older than the message-handling-timeout, " +
                                  "and delivered again beside the running handler", threadName, claims.size(), e);
            } else if (consecutiveFailures == 1) {
                log.warn("The claim heartbeat '{}' could not refresh the claims of the messages being handled ({} tracked). Until a refresh " +
                                 "succeeds, a running handler's message may be taken back as stuck once its claim is older than the " +
                                 "message-handling-timeout, and delivered again beside the running handler. Further failures are " +
                                 "logged at DEBUG until a refresh succeeds", threadName, claims.size(), e);
            } else {
                log.debug("The claim heartbeat '{}' failed ({} failures in a row)", threadName, consecutiveFailures, e);
            }
        }
    }

    /**
     * One heartbeat: refresh, in one statement, every tracked claim that has gone {@link #interval} without a write,
     * and stop tracking the ones past {@link #maxRefreshDuration} and the ones no longer held
     *
     * @return the number of claims refreshed
     */
    int tick() {
        if (claims.isEmpty()) {
            return 0;
        }
        var nowNanos      = nanoClock.getAsLong();
        var intervalNanos = interval.toNanos();
        var maxNanos      = maxRefreshDuration.toNanos();
        var due           = new HashMap<QueueEntryId, Claim>();
        for (var entry : claims.entrySet()) {
            var claim = entry.getValue();
            if (nowNanos - claim.claimedAtNanos >= maxNanos) {
                if (claims.remove(entry.getKey(), claim)) {
                    log.warn("[{}] The handler of message '{}' has run for {} ms, longer than the {} ms its claim is kept alive " +
                                     "(max claim refresh duration). Its claim is no longer refreshed, so once it is older than the " +
                                     "message-handling-timeout the message is taken back as stuck and can be delivered again beside " +
                                     "the running handler. Make the handler shorter or raise the max claim refresh duration",
                             claim.queueName, entry.getKey(), TimeUnit.NANOSECONDS.toMillis(nowNanos - claim.claimedAtNanos),
                             maxRefreshDuration.toMillis());
                }
            } else if (nowNanos - claim.lastWrittenNanos >= intervalNanos) {
                due.put(entry.getKey(), claim);
            }
        }
        if (due.isEmpty()) {
            return 0;
        }

        var now      = clock.get().truncatedTo(precision);
        var fencedOn = new HashMap<QueueEntryId, Instant>(due.size() * 2);
        due.forEach((id, claim) -> fencedOn.put(id, claim.deliveryTs));
        var refreshed = refresher.refresh(fencedOn, now);
        due.forEach((id, claim) -> {
            if (refreshed.contains(id)) {
                claim.deliveryTs = now;
                claim.lastWrittenNanos = nowNanos;
            } else {
                // Finished meanwhile, or taken back and possibly claimed by another instance: never refresh it again.
                // remove(key, value) keeps a newer claim of the same message by this instance
                claims.remove(id, claim);
            }
        });
        log.trace("[{}] Refreshed {} of {} due claim(s)", threadName, refreshed.size(), due.size());
        return refreshed.size();
    }
}
