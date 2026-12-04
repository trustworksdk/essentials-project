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

import dk.trustworks.essentials.components.foundation.postgresql.MultiTableChangeListener;

/**
 * How a {@link PostgresqlDurableQueues} announces queue changes to the consumers on <em>other</em> instances, which
 * listen for them through a {@link MultiTableChangeListener} and reset their polling backoff when one arrives.
 * Consumers in the same JVM are always told directly, after the enqueuing transaction commits, whichever mode is chosen.
 * <p>
 * Only meaningful when the {@link PostgresqlDurableQueues} has a {@link MultiTableChangeListener}; without one neither
 * mode installs, drops or sends anything. Notifications are hints: polling stays the source of truth, so a missed
 * notification delays a message by at most the polling backoff ceiling and never loses it.
 * <p>
 * Set with {@link PostgresqlDurableQueuesBuilder#setChangeNotification(QueueChangeNotification)}, or in Spring Boot with
 * {@code essentials.durable-queues.change-notification}.
 */
public enum QueueChangeNotification {
    /**
     * The default, and the only behaviour before this option existed: an {@code AFTER INSERT OR UPDATE ... FOR EACH ROW}
     * trigger on the queue table sends one {@code pg_notify} per changed row, inside the transaction that changed it.
     * <p>
     * Every row change is announced, including claims, retries, dead letters and rows inserted by hand-written SQL, and
     * code subscribed to {@link QueueTableNotification} on the listener's event bus receives each one. The cost: every
     * enqueuing transaction takes PostgreSQL's global notify lock while it commits, so many small concurrent enqueue
     * transactions (the outbox shape) queue up behind each other on it.
     */
    TABLE_TRIGGER,
    /**
     * No trigger. After a transaction that queued a deliverable message commits - {@code queueMessage(s)},
     * {@code retryMessage}, {@code releaseUndeliveredMessage}, {@code resurrectDeadLetterMessage} - the queue name is
     * handed to a single background thread per {@link PostgresqlDurableQueues}, which sends one {@code pg_notify} per
     * queue name for everything queued since its previous send, in one statement of its own outside any caller's
     * transaction. Enqueuing transactions no longer take the notify lock, and notifications are coalesced across
     * producers. A failed send is logged and dropped.
     * <p>
     * The payload carries {@code table_name}, {@code sql_operation} ({@code INSERT}), {@code queue_name} and
     * {@code added_ts}, which is what earlier releases' consumers need to be woken, so instances still running an older
     * release keep being woken by this one's enqueues.
     * <p>
     * What changes: the trigger is dropped from the queue table (by the schema contribution, so not in
     * {@code essentials.schema.mode=validate} until the emitted script has been run); claims, acknowledgements, dead
     * letters and messages scheduled for later are no longer announced, so code subscribed to
     * {@link QueueTableNotification} only sees one notification per queue name per send; and rows inserted into the
     * queue table without going through {@link PostgresqlDurableQueues} are not announced at all - they are found by
     * polling. Enable it once every instance sharing the queue table runs a release that has this option: an older
     * instance re-installs the trigger when it starts, which costs the commit lock again but breaks nothing.
     * <p>
     * The same happens when an instance of this release is left at {@link #TABLE_TRIGGER} (the default): whether the
     * trigger exists is a property of the shared table, not of an instance. To make that mixed configuration visible,
     * an {@code AFTER_COMMIT} instance looks the trigger up in {@code pg_trigger} on its notifier thread - when it
     * starts and then every five minutes, never per enqueue or poll - and logs a WARN, once each time it finds it back,
     * naming the table. The trigger is dropped again the next time an {@code AFTER_COMMIT} instance starts.
     */
    AFTER_COMMIT
}
