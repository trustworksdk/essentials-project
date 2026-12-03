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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.notify;

import dk.trustworks.essentials.components.foundation.postgresql.ListenConnectionReestablished;
import dk.trustworks.essentials.components.foundation.postgresql.TableChangeNotification;
import dk.trustworks.essentials.reactive.EventBus;
import dk.trustworks.essentials.reactive.EventHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Bridges the framework's {@code MultiTableChangeListener} output ({@link EventBus}
 * publishing {@link TableChangeNotification}s) into per-table epoch counters that
 * {@link NotifyAwareEventStorePollingOptimizer} reads.
 * <p>
 * Constructed with the framework's shared {@link EventBus}. On construction it subscribes
 * a <b>synchronous</b> event handler that:
 * <ul>
 *   <li>filters for {@link TableChangeNotification} events (the bus may carry other event
 *       types — durable-queue notifications, custom app events, etc.);</li>
 *   <li>bumps the {@link NotifyEpoch} counter for the notification's table name in a
 *       {@link ConcurrentHashMap};</li>
 *   <li>creates the counter lazily on first observation so we don't need to know the full
 *       set of event-stream tables up front.</li>
 * </ul>
 * Lookups via {@link #currentEpoch(String)} return {@code 0L} for tables we've never seen
 * a notification for — that's the correct "no notify since the optimizer started"
 * baseline because the optimizer's {@code lastSeenEpoch} also starts at {@code 0L}.
 * <p>
 * The handler is synchronous so that the epoch advances on the publishing thread - the
 * {@code MultiTableChangeListener}'s poll thread - before the bus hands the notification to
 * its asynchronous subscribers. An asynchronous handler shared the bus's multicast buffer with
 * every other asynchronous subscriber, and that buffer moves at the pace of the slowest one: a
 * slow application subscriber on the shared bus (in Spring the {@code EventStoreEventBus})
 * held back every subscription wake-up behind it. The handler only increments a counter, so
 * running it on the publishing thread costs that thread nothing noticeable; for every other
 * event the bus carries it is two {@code instanceof} checks.
 * <p>
 * Lost NOTIFYs: notifications sent while the listener's LISTEN connection is down are never delivered. When the
 * listener re-establishes the connection it publishes a {@link ListenConnectionReestablished}, and this source then
 * advances the epoch of every table it knows, so every waiting subscription polls once instead of sleeping out its
 * delay (up to {@code maxDelay}). A NOTIFY lost any other way - a bus that drops notifications on overflow - still
 * costs up to {@code maxDelay}: the next timed poll finds the events.
 * <p>
 * S2 (interruptible wake-up): a polling worker can also wait for a table's epoch to move with
 * {@link #awaitEpochChange(String, long, long)}; every advance wakes the workers waiting on that table.
 * <p>
 * Thread-safe by construction: the map and per-key counters are concurrent; the handler
 * runs on the publishing thread; optimizer reads happen from per-subscription
 * scheduler threads. No external synchronization is required.
 * <p>
 * The collapse from "N notifications" to "epoch incremented N times" is fine — the
 * optimizer only cares whether the epoch <em>changed</em> since its last poll, not the
 * absolute count. {@link NotifyEpoch#advance()} provides the strict-monotonicity
 * guarantee the optimizer's compare-and-update relies on.
 */
public final class NotifyEpochSource {
    private static final Logger log = LoggerFactory.getLogger(NotifyEpochSource.class);

    private final EventBus                          eventBus;
    private final EventHandler                      handler;
    private final ConcurrentMap<String, NotifyEpoch> epochByTable = new ConcurrentHashMap<>();

    public NotifyEpochSource(EventBus eventBus) {
        this.eventBus = requireNonNull(eventBus, "eventBus cannot be null");
        // Inline handler so we hold a reference for later unsubscribe. Anonymous-class
        // handlers can't be used with EventBus#removeSyncSubscriber (instance equality).
        this.handler = event -> {
            if (event instanceof TableChangeNotification notification) {
                String table = notification.getTableName();
                if (table != null) {
                    epochFor(table).advance();
                    if (log.isTraceEnabled()) {
                        log.trace("Notify epoch advanced: table='{}' op='{}' newEpoch='{}'",
                                  table, notification.getOperation(),
                                  epochByTable.get(table).current());
                    }
                }
            } else if (event instanceof ListenConnectionReestablished) {
                advanceAllEpochs();
            }
        };
        // Synchronous: see the class Javadoc - an asynchronous handler waits for the slowest asynchronous subscriber on the bus
        eventBus.addSyncSubscriber(this.handler);
        log.info("NotifyEpochSource subscribed (synchronously) to EventBus for TableChangeNotification events");
    }

    /**
     * Current epoch for {@code tableName}. Returns {@code 0L} when no notification has yet
     * been observed for that table — semantically "no notify since the optimizer's
     * baseline".
     */
    public long currentEpoch(String tableName) {
        NotifyEpoch epoch = epochByTable.get(tableName);
        return epoch == null ? 0L : epoch.current();
    }

    /**
     * S2: wait until the epoch of {@code tableName} is no longer {@code seenEpoch}, or until {@code timeoutMs} has passed -
     * see {@link NotifyEpoch#awaitChangeFrom(long, long)}. Waits on the calling thread; creates no thread.
     *
     * @param tableName the event-stream table
     * @param seenEpoch the epoch the caller read with {@link #currentEpoch(String)} before the poll it waits after
     * @param timeoutMs the longest time to wait
     * @return {@code true} if the epoch moved (also when it already had on entry), {@code false} on timeout
     * @throws InterruptedException if the waiting thread is interrupted
     */
    public boolean awaitEpochChange(String tableName, long seenEpoch, long timeoutMs) throws InterruptedException {
        return epochFor(tableName).awaitChangeFrom(seenEpoch, timeoutMs);
    }

    /**
     * The listener's LISTEN connection was lost and is open again: every NOTIFY sent in between is gone, so advance every
     * epoch - each waiting subscription polls once instead of sleeping out its delay. Runs once per reconnect, never per
     * notification or poll
     */
    private void advanceAllEpochs() {
        epochByTable.values().forEach(NotifyEpoch::advance);
        log.debug("LISTEN connection re-established - advanced the notify epoch of {} table(s) so their subscriptions poll at once",
                  epochByTable.size());
    }

    private NotifyEpoch epochFor(String tableName) {
        return epochByTable.computeIfAbsent(tableName, ignored -> new NotifyEpoch());
    }

    /**
     * Unsubscribe from the bus — used at shutdown to release the handler. Calling this
     * leaves the epoch map intact (subsequent reads are static), so any in-flight
     * optimizer calls that come after shutdown still return a sane value.
     */
    public void close() {
        try {
            eventBus.removeSyncSubscriber(handler);
            log.info("NotifyEpochSource unsubscribed from EventBus");
        } catch (Exception e) {
            log.debug("Failed to unsubscribe NotifyEpochSource handler (likely already removed) '{}'",
                      e.toString());
        }
    }
}
