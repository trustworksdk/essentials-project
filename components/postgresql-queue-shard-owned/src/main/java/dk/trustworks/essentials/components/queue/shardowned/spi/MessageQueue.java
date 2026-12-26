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

import dk.trustworks.essentials.shared.Lifecycle;

import java.sql.*;
import java.time.Duration;
import java.util.*;

/**
 * The queue contract for the shard-owned engine.
 * <p>
 * A new interface rather than an implementation of the existing {@code DurableQueues}, because
 * roughly two fifths of that interface encodes decisions this design does not make. Adopting it
 * would not be compatibility, it would be reintroducing the mechanism the design exists to remove.
 * The reasoning, member by member, is recorded here so that a future reader can disagree with it on
 * the merits rather than assume it was never considered.
 *
 * <h2>What the existing interface required that this one does not</h2>
 * <dl>
 *     <dt>{@code parallelConsumers} on the consume operation</dt>
 *     <dd>Concurrency here is a product of shard count and per-key parallelism, both decided by the
 *         engine. A consumer-supplied thread count would be a no-op, and a knob that does nothing is
 *         worse than an absent one.</dd>
 *
 *     <dt>{@code TransactionalMode}</dt>
 *     <dd>Its two values exist because the old design could give either transactional atomicity or
 *         working retries, not both: joining the caller's transaction made a rollback revert the
 *         attempt count. Under a lease, the acknowledgement can join the caller's unit of work while
 *         attempt counting and dead-lettering stay outside its rollback scope, so both properties are
 *         available at once and there is nothing to choose between.</dd>
 *
 *     <dt>{@code getNextMessageReadyForDelivery}</dt>
 *     <dd>Named as a query, implemented as a claim-and-return. It bundles three separate requirements
 *         — a caller-controlled transaction boundary, a caller-driven loop, and a long-running
 *         handler — behind one signature. {@link #openSession} serves them explicitly instead.</dd>
 *
 *     <dt>Acknowledging a message by id from any caller</dt>
 *     <dd>Acknowledgement is what the owner does when a handler returns, and letting an arbitrary
 *         caller do it means the engine cannot know whether the work was done. That one stays a
 *         {@link QueueSession} operation, which is the thing that actually holds the right.
 * <p>
 *         <b>The rest of the by-id family is now supported, and an earlier version of this javadoc
 *         was wrong to exclude it.</b> It argued that acting on a message by id requires a per-message
 *         claim flag, which conflated two different things: addressing a row, and knowing whether
 *         someone is working on it. A {@link MessageId} is {@code (lane, shard, seq)} and the primary
 *         key is {@code (queue_id, shard, seq)}, so addressing costs a point lookup and no flag at
 *         all. The claim write the design removes is paid once per <em>delivery</em>; an
 *         administrative write is paid once per <em>administrator</em>. Those are not the same
 *         frequency and should never have been priced as if they were.</dd>
 * </dl>
 *
 * <h2>What it required that this one keeps</h2>
 * Transactional enqueue, handler-driven consumption, per-key ordering, retry policy and dead letters,
 * depth and dead-letter inspection, and purge. Those are consumer needs rather than artefacts of
 * either implementation, and dropping them would be building a different product.
 *
 * <h2>{@code isStarted()} says whether the queue is started, not whether anything runs</h2>
 * {@link #isStarted()} reads whether the queue is marked started - by {@link #start()}, or by a {@link #consume} made
 * while no subscription is registered - and false again after a {@link #stop()}. After that stop, a {@link Subscription#start()}, or a
 * {@code consume()} of another subscription, runs that subscription's consumers and leaves the queue marked not
 * started, so the queue's {@code start()} still starts every subscription the stop stopped. The queue is then partly
 * started: {@code isStarted()} reads false while a subscription leases units and handles messages. The queue's
 * {@code stop()} and {@code close()} stop every subscription registered with it whatever {@code isStarted()} reads.
 * <p>
 * <b>A {@code Lifecycle} manager that calls {@code stop()} only on a bean reporting itself started skips a partly
 * started queue</b>, as {@code Lifecycle}'s contract lets it - {@code foundation}'s {@code DefaultLifecycleManager} does
 * at shutdown - and the running subscription goes on leasing units and handling messages after the manager has
 * moved on. Stop such a queue whatever {@code isStarted()} reads (the Spring starter's {@code ShardOwnedQueueFactory}
 * does on {@code close()}), or bring it back to started with its own {@code start()} first. Reading
 * {@code isStarted()} as "any subscription is running" would fail the other way: a manager calling {@code start()}
 * only on a bean reporting itself not started would then never restart the subscriptions the queue's stop stopped.
 * {@link Subscription#isStarted()} answers for one subscription.
 */
public interface MessageQueue extends Lifecycle, AutoCloseable {

    /**
     * Enqueue a batch. Batching is in the signature rather than hidden behind a single-message
     * convenience, because the measurements are unambiguous: batching is worth 4 percentage points of
     * write volume and roughly 29× in wall-clock time, and an API that makes the batch the exception
     * teaches callers to pay that.
     */
    List<MessageId> enqueue(List<Message> messages) throws SQLException;

    default MessageId enqueue(Message message) throws SQLException {
        return enqueue(List.of(message)).getFirst();
    }

    /**
     * Enqueue inside a transaction the caller controls — the outbox case.
     * <p>
     * The messages are written on {@code connection} and nothing is committed here: <b>the caller's
     * commit decides</b>, so business writes and the enqueue land together or not at all. A rollback
     * takes the messages with it, and the wake-up notification goes with them, because it is issued
     * inside the same transaction rather than sent alongside it.
     * <p>
     * A {@code java.sql.Connection} rather than a unit-of-work type, deliberately. A connection is what
     * every caller can produce — Spring's {@code DataSourceUtils.getConnection}, a JDBI handle's
     * {@code getConnection}, or a plain {@code DataSource} — and taking one framework's transaction
     * abstraction here would shut out callers that use another.
     * <p>
     * The connection must already be in a transaction ({@code autoCommit == false}). A connection in
     * autocommit mode cannot express "together with my business writes", which is the entire point,
     * so passing one is a programming error rather than a slower path.
     */
    List<MessageId> enqueue(Connection connection, List<Message> messages) throws SQLException;

    default MessageId enqueue(Connection connection, Message message) throws SQLException {
        return enqueue(connection, List.of(message)).getFirst();
    }

    /**
     * As {@link #enqueue(Connection, List)}, but without the wake-up notification: the caller wakes the owners with
     * {@link #wakeUp(Collection)} once its transaction has committed, and does nothing if it rolls back.
     * <p>
     * A transaction that sends {@code NOTIFY} takes, at commit, a lock every notifying transaction in the cluster
     * shares, and holds it through its WAL flush, so those commits run one at a time. Issued inside every enqueue
     * transaction, that lock was a third of the database's active time at the trading demo's peaks. Woken after commit
     * instead, an owner in this process is signalled in memory and needs no notification at all, and the rest are
     * sent batched, outside the business transaction.
     * <p>
     * The rows are still written in the caller's transaction, so the enqueue is exactly as transactional; only the
     * wake-up moves. A caller that never calls {@link #wakeUp(Collection)} loses no messages - owners find them on
     * their head sweep - only latency.
     * <p>
     * The default enqueues with the notification, for implementations that do not separate the two; their
     * {@link #wakeUp(Collection)} then has nothing to do.
     *
     * @return the ids to pass to {@link #wakeUp(Collection)} after commit
     */
    default List<MessageId> enqueueWithoutWakeup(Connection connection, List<Message> messages) throws SQLException {
        return enqueue(connection, messages);
    }

    /**
     * As {@link #enqueue(Connection, List)}, but an ordered message whose key and {@code key_order} are already queued is
     * not enqueued again - and not refused. {@link #enqueue(Connection, List)} refuses it, so a reused {@code key_order}
     * never silently replaces or drops a queued message; this is for a producer whose key and order identify the
     * message, so that enqueuing it again while it is queued means nothing: an event processor's reader re-forwarding,
     * after an unclean failover, the events since its last resume point. Unordered messages are enqueued as by
     * {@link #enqueue(Connection, List)} - they carry no identity to compare.
     * <p>
     * The id returned for a message not enqueued again is the queued message's, or one with {@code seq} 0, which
     * addresses nothing, when that message was delivered and acknowledged meanwhile. The default enqueues as
     * {@link #enqueue(Connection, List)} does, refusal included.
     *
     * @param connection the caller's connection, inside the caller's transaction
     * @param messages   the messages
     * @return one id per message, in the order given
     * @throws SQLException when the enqueue fails
     */
    default List<MessageId> enqueueIfAbsent(Connection connection, List<Message> messages) throws SQLException {
        return enqueue(connection, messages);
    }

    /**
     * {@link #enqueueIfAbsent(Connection, List)} without the wake-up notification, as
     * {@link #enqueueWithoutWakeup(Connection, List)} is to {@link #enqueue(Connection, List)}. The default enqueues as
     * {@link #enqueueWithoutWakeup(Connection, List)} does.
     *
     * @param connection the caller's connection, inside the caller's transaction
     * @param messages   the messages
     * @return one id per message, in the order given
     * @throws SQLException when the enqueue fails
     */
    default List<MessageId> enqueueWithoutWakeupIfAbsent(Connection connection, List<Message> messages) throws SQLException {
        return enqueueWithoutWakeup(connection, messages);
    }

    /**
     * Wake the owners of the units {@code enqueued} were written to, after the transaction that wrote them by
     * {@link #enqueueWithoutWakeup(Connection, List)} has committed. Never blocks on the database: owners in this
     * process are signalled in memory, and the notifications for the rest are queued and sent batched.
     * <p>
     * The default does nothing, matching the default {@link #enqueueWithoutWakeup(Connection, List)}.
     *
     * @param enqueued ids returned by {@link #enqueueWithoutWakeup(Connection, List)}; only their lane and shard are used
     */
    default void wakeUp(Collection<MessageId> enqueued) {
    }

    /**
     * Consume with a handler. The engine leases shards, enforces per-key order, retries and
     * dead-letters according to {@code policy}, and acknowledges on the handler's behalf.
     * <p>
     * Each call is a subscription of its own, registered with the queue until it is
     * {@link Subscription#unsubscribe() unsubscribed} or {@link Subscription#close() closed}: stopped, it
     * stays registered, and the queue's {@code start()} starts it again. A second subscription registered
     * in one process is a competing consumer under an instance id of its own.
     *
     * @return a handle on the subscription; stopping it releases the leases and keeps it registered,
     * unsubscribing or closing it also takes it out of the queue
     */
    Subscription consume(MessageHandler handler, ConsumerOptions options) throws SQLException;

    /**
     * Take ownership explicitly and pull, for the cases the handler API cannot serve: a caller that
     * needs the message inside a transaction it controls, a caller that must drive its own loop, or a
     * handler that runs longer than any sensible lease.
     * <p>
     * A session, not a per-message claim, because the scope of ownership is the parameter that
     * matters and hiding it produces the wrong default. See {@link SessionScope}.
     */
    QueueSession openSession(SessionScope scope, Duration leaseDuration) throws SQLException;

    /**
     * Attach cross-cutting instrumentation — metrics, tracing, audit logging.
     * <p>
     * Must be called before {@link #consume}; observers are read when a subscription starts, so one
     * added afterwards would silently see nothing.
     */
    MessageQueue addObserver(QueueObserver observer);

    /**
     * Attach an interceptor to the enqueue and delivery paths.
     * <p>
     * Unlike an observer, an interceptor can change what happens — see
     * {@link MessageQueueInterceptor} for the distinction and for why only those two operations are
     * interceptable. Ordered by {@link dk.trustworks.essentials.shared.interceptor.InterceptorOrder}.
     * <p>
     * Must be called before {@link #consume}, for the same reason observers must.
     */
    MessageQueue addInterceptor(MessageQueueInterceptor interceptor);

    /**
     * Whether the ordered lane already holds a message for this key.
     * <p>
     * For a producer deciding between handling an event inline and queueing it behind what is already
     * waiting — the question {@code ViewEventProcessor} asks before it forwards. A prefix seek on the
     * ordered table's primary key, called once per event on the producing thread, not on delivery.
     * <p>
     * Racy by nature and safe to be: a message may be delivered and removed the instant after this
     * returns true, and one may arrive the instant after it returns false. The caller's fallback for
     * the second case is the queue itself, which orders what it holds.
     */
    boolean hasOrderedMessagesForKey(String key) throws SQLException;

    /**
     * As {@link #hasOrderedMessagesForKey(String)}, on the caller's connection. A caller asking from inside its own
     * transaction must use this: the connection-less form takes a second connection from the pool while the
     * transaction's sits idle, which under pool pressure is how a pool runs dry - and, with every holder doing it at
     * once, deadlocks.
     *
     * @param connection the caller's connection; {@code null} to use one of the queue's own
     */
    default boolean hasOrderedMessagesForKey(Connection connection, String key) throws SQLException {
        return hasOrderedMessagesForKey(key);
    }

    /**
     * {@link #hasOrderedMessagesForKey(Connection, String)} asked once for many keys.
     *
     * @param connection the caller's connection; {@code null} to use one of the queue's own
     * @return the keys among {@code keys} the ordered lane holds a message for
     */
    default Set<String> keysWithOrderedMessages(Connection connection, Collection<String> keys) throws SQLException {
        var queued = new HashSet<String>();
        for (var key : keys) {
            if (hasOrderedMessagesForKey(connection, key)) {
                queued.add(key);
            }
        }
        return queued;
    }

    /**
     * What this process's consumers of this queue have done since they started — see
     * {@link QueueStatistics} for why the scope matters before the numbers do.
     * <p>
     * In-memory and free to call. An instance consuming none of this queue reports
     * {@link QueueStatistics#NONE}; that is "served elsewhere", not "stalled", and {@link #health()}
     * is what tells those apart because it reads the database.
     * <p>
     * The sum covers the subscriptions registered now. A subscription's counts leave it when the
     * subscription is {@link Subscription#unsubscribe() unsubscribed}, so the running totals of a
     * caller that unsubscribes and consumes anew start again from zero; a {@code stop()} and
     * {@code start()} of the queue keep them.
     */
    QueueStatistics statistics();

    /**
     * Messages enqueued and not yet acknowledged, per lane. Cheap enough to poll for monitoring.
     */
    QueueDepth depth() throws SQLException;

    /**
     * Whether this queue is being served — shards with a live owner, and instances alive.
     * <p>
     * Depth says how much work is waiting; this says whether anybody is doing it. They are different
     * questions and only the second catches a queue that has quietly stopped being consumed. Cheap
     * enough to poll: one query against the lease table and one against the membership table, both
     * of which hold a handful of rows per queue.
     */
    QueueHealth health() throws SQLException;

    /**
     * How many instances that no longer count as live ({@link QueueHealth#liveInstances()} leaves them out) still own a
     * unit of this queue: one that crashed, or one that stopped while a handler was running and kept the unit until it
     * returns. The two cannot be told apart from the database. A caller that must know no handler may still be running
     * anywhere - a partitioned processor's reset - asks this beside {@link QueueHealth#liveInstances()}.
     *
     * @return the number of departed instances still owning a unit
     * @throws SQLException                  if the count cannot be read
     * @throws UnsupportedOperationException (the default) if the implementation cannot tell
     */
    default int departedInstancesHoldingUnits() throws SQLException {
        throw new UnsupportedOperationException(getClass().getName() + " cannot tell which departed instances still hold units");
    }

    /**
     * Read one message by id, for an admin surface or an operator with a support ticket.
     * <p>
     * A primary-key point lookup that costs delivery nothing. Returns empty if the message has been
     * handled, deleted, or moved to the dead letter lane — see {@link #deadLetters}.
     */
    Optional<QueuedMessage> getMessage(MessageId messageId) throws SQLException;

    /**
     * Remove one message without delivering it.
     * <p>
     * <b>Races a delivery in progress, and cannot be made not to.</b> Whether a message is currently
     * in a handler lives in the owner's memory, so nothing this call can read will tell it. Deleting
     * a message the owner is holding means the handler still runs to completion and its
     * acknowledgement then matches no row — which the engine already tolerates, because a fenced-out
     * owner produces the same thing. The message is gone either way; what is not guaranteed is that
     * its handler did not run.
     * <p>
     * A dead letter is deleted by the same id, the one {@link DeadLetter#id()} reports. Deleting the
     * dead letter that holds an ordered key releases the key once its owner next re-reads its blocks,
     * which it does on the sweep cadence while a block stands.
     *
     * @return false if it was already gone
     */
    boolean deleteMessage(MessageId messageId) throws SQLException;

    /**
     * As {@link #deleteMessage(MessageId)}, but on the caller's connection: the delete commits or rolls back with the
     * caller's transaction, which is neither committed nor rolled back here.
     * <p>
     * The deleted row stays locked until the caller's transaction ends. An owner acknowledging the same message in that
     * time waits for it, so keep such a transaction short.
     *
     * @param connection the caller's connection, in a transaction
     * @return false if it was already gone, or is not visible to the caller's transaction
     * @throws UnsupportedOperationException (the default) for an implementation that cannot delete on a given connection
     */
    default boolean deleteMessage(Connection connection, MessageId messageId) throws SQLException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot delete on the caller's connection");
    }

    /**
     * Make a message deliverable again after {@code delay}, resetting its attempt count.
     * <p>
     * For an operator releasing a message stuck behind a long backoff. Same race as
     * {@link #deleteMessage}: if a handler is running, it may complete and acknowledge, and the retry
     * is then lost rather than doubled.
     *
     * @return false if the message no longer exists
     */
    boolean retryMessage(MessageId messageId, Duration delay) throws SQLException;

    /**
     * Park a message in the dead letter lane whatever its attempt count, for a poison message an
     * operator wants out of the way now rather than after the policy is exhausted.
     *
     * @return false if the message no longer exists
     */
    boolean markAsDeadLetter(MessageId messageId, String reason) throws SQLException;

    /**
     * A page of the messages currently in this queue, across both lanes, for an operator browsing it.
     * <p>
     * <b>Ordered by {@code (lane, shard, sequence)}, which is stable rather than chronological.</b>
     * There is no global arrival order to report — each shard carries its own sequence and the design
     * is that no reader needs a total order — so this reports the one property paging requires: a row
     * is never returned twice and never skipped. Do not present it to an operator as "oldest first".
     * <p>
     * An administrative operation, priced per administrator. A deep offset sorts this queue's rows;
     * delivery never does, and nothing here is on the delivery path.
     *
     * @param offset    rows to skip
     * @param limit     maximum rows to return
     * @param ascending direction over that ordering. Since the ordering <em>is</em> the message id,
     *                  this is exactly "sort by id", which is what {@code DurableQueues} asks for
     */
    List<QueuedMessage> messages(int offset, int limit, boolean ascending) throws SQLException;

    List<DeadLetter> deadLetters(int offset, int limit) throws SQLException;

    /**
     * One dead letter by the id its message had in its lane - a dead letter keeps that id when it is parked, so the id
     * an operator saw in {@link #deadLetters} or a log line addresses it. {@link #getMessage} finds live messages only.
     *
     * @return the dead letter, or empty if no dead letter has that id. The default finds none; an engine that parks
     * dead letters overrides it
     */
    default Optional<DeadLetter> getDeadLetter(MessageId messageId) throws SQLException {
        return Optional.empty();
    }

    /**
     * The error of a live message's latest recorded failure - why a message that keeps failing has not been delivered
     * yet, before it is dead-lettered. A by-id read for an admin surface or an operator, like {@link #getMessage}; not
     * on {@link QueuedMessage}, and therefore not on {@link #messages} either: a page of messages carries no errors.
     * <p>
     * Rendered as a dead letter's {@link DeadLetter#lastError()}: the failing exception as {@code <type>: <message>},
     * preceded by a {@code Root cause: ...} summary when the exception wraps another. Written by the owner's retry and by
     * a session's {@link QueueSession#fail}, never on the delivery path.
     *
     * @return the stored error; empty when the message is not in its lane (handled, deleted, dead-lettered - see
     * {@link #getDeadLetter}), has not failed, or failed under a release before 0.61.1, which stored no error on a live
     * message. The default finds none; an engine that stores the error overrides it
     * @since 0.61.1
     */
    default Optional<String> lastError(MessageId messageId) throws SQLException {
        return Optional.empty();
    }

    /**
     * Return a dead letter to its lane for redelivery, resetting its attempt count.
     *
     * @return true if it was still parked and has been resurrected
     */
    boolean resurrect(MessageId messageId) throws SQLException;

    /**
     * Return <b>every</b> dead letter of one ordered key to its lane, in {@code key_order}, resetting
     * their attempt counts.
     * <p>
     * This is the operation to reach for after a key has stopped. A key never advances past a dead
     * letter, so the messages that arrived while it was stopped are dead letters too — and putting
     * them back one at a time only works in ascending {@code key_order}, since a higher one restored
     * first is parked again immediately by the block still standing below it. This restores the whole
     * key in one transaction, which is also what makes the redelivery order right: the rows become
     * visible together, so the owner holds all of them before it dispatches the first.
     * <p>
     * It restores only what is parked. Messages already delivered before the failure are not re-sent,
     * so the key resumes exactly where it stopped. If the handler is still broken the first message
     * fails its way back and the block re-forms behind it — with a fresh attempt count, so that costs a
     * full retry cycle.
     *
     * @param key the ordering key
     * @return how many messages were put back; zero when the key has no dead letters
     */
    int resurrectKey(String key) throws SQLException;

    /**
     * Release ordered unit {@code unit} now, if a stop of a subscription of this queue in <b>this process</b> running under
     * instance id {@code instanceId} kept it - accepting that a key of it may be in two handlers at once.
     * <p>
     * A stop keeps an ordered unit, its lease row still naming the subscription's instance id, when a key of it is still
     * in its handler {@code shedGrace} after the stop began: a successor taking the unit then could start that key while
     * it still runs here. The unit is released once that handler returns; until then nothing serves the unit's other
     * keys, and nothing takes the unit before the instance's liveness lapses or the handler has been there longer than
     * the queue's {@code stuckHandlerTimeout}. This is the operator's way out before then, for a handler known to be hung:
     * the unit's acknowledgements are flushed under the fence it was kept under and its lease row released, so any
     * instance below its fair share may take it under a new fence. Before the release each message still in a handler is
     * charged an attempt, as a takeover would charge one, and a message that reaches {@code maxAttempts} by it is
     * dead-lettered: a message whose handler hangs on every delivery, released this way each time, reaches the
     * dead-letter table. <b>Whoever takes it delivers the messages still in a handler again, bar those dead-lettered,
     * possibly while those handlers still run them</b> - the reordering and duplicate delivery the wait exists to prevent. A unit whose handler
     * has returned meanwhile is simply handed back, as it would have been, and nothing is charged. The answer names what
     * was charged and which keys were dead-lettered ({@link KeptUnitRelease#charged()},
     * {@link KeptUnitRelease#deadLetteredKeys()}): such a key is blocked behind its dead letter until it is resurrected
     * ({@link #resurrectKey}) or deleted.
     * <p>
     * Only a unit a stop of a subscription running under {@code instanceId} kept, and whose lease row still names that
     * instance id under that fence, is touched; every other unit, this process's included - one a subscription under
     * another instance id kept among them - is left alone. Kept units live in the memory of the process whose stop kept
     * them, so ask the process named in the WARN that reported the unit kept, with the instance id that WARN names:
     * anywhere else, or with another instance id, this releases nothing, and the answer's
     * {@link KeptUnitReleases#answeredBy()} names the instance ids this process has for the queue, so the caller can tell
     * which process answered. Each subscription registered with this queue is asked, and each that a {@code consume()}
     * is still starting; and each that has ended - unsubscribed, or a {@code consume()} that failed - while its lanes'
     * stops are still under way, or while this queue still keeps its instance id out of use because of a unit it kept.
     * <p>
     * Nothing passes the request on to another process, through the database or otherwise, deliberately: the kept owner,
     * its fence and the keys in its handler exist only in the memory of the process whose stop kept the unit, the lane
     * whose stop kept it runs no heartbeat while it stays stopped - and an ended subscription's lanes never run again -
     * so nothing would pick up a recorded request, and the answer is what the caller's
     * follow-up is decided from, so it is given at once. A caller behind a load balancer therefore sends the request to
     * that process directly. Design notes: {@code docs/design/durable-queue-shard-owned.md} §13.7 and §18.3.
     *
     * @param instanceId the instance id the stop's WARN names - the subscription's, which may carry a suffix
     * @param unit       the ordered unit, as the stop's WARN names it; from {@code 0} to the queue's ordered unit count,
     *                   exclusive
     * @return the instance ids that answered, and what was done: one entry per subscription under {@code instanceId}
     * that had kept the unit, none when none had; {@link KeptUnitReleases#NONE} - the default - for an implementation
     * that keeps no units
     * @throws SQLException when a step of the release - its acknowledgement flush, its charge, the release of the lease
     *                      row - fails, or waits for the database longer than the implementation's bound; the unit is
     *                      then left kept, as far as this instance knows: a statement whose answer the bound stopped
     *                      waiting for may still go through on the server, and a later request then answers
     *                      {@link KeptUnitRelease.Outcome#ALREADY_TAKEN}, or nothing for the unit, for a release that
     *                      did. A charge that gave up waiting for another release of the unit's lease row to end is
     *                      not thrown: it is answered {@link KeptUnitRelease.Outcome#CLAIM_WAIT_TIMED_OUT}. A
     *                      statement that gave up waiting for a lock on the database (PostgreSQL's
     *                      {@code lock_timeout}) is thrown like any other failure; it was rolled back, and asking
     *                      again is safe: a later request does not charge again a message this one charged
     */
    default KeptUnitReleases releaseKeptOrderedUnit(String instanceId, int unit) throws SQLException {
        return KeptUnitReleases.NONE;
    }

    /**
     * Remove everything, both lanes and dead letters. Administrative, not a delivery operation.
     *
     * @return the number of messages removed
     */
    long purge() throws SQLException;

    /**
     * As {@link #purge()}, but on the caller's connection: the removal commits or rolls back with the caller's
     * transaction, which is neither committed nor rolled back here.
     *
     * @param connection the caller's connection, in a transaction
     * @return the number of messages removed
     * @throws UnsupportedOperationException (the default) for an implementation that cannot purge on a given connection
     */
    default long purge(Connection connection) throws SQLException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot purge on the caller's connection");
    }

    /**
     * {@inheritDoc}
     * <p>
     * Equivalent to {@link #stop()}, so the queue can be used in a try-with-resources as well as
     * managed by a container. {@code Lifecycle} is the contract the rest of this project's long-lived
     * resources expose — {@code DurableQueues} and {@code DurableQueueConsumer} both extend it — and a
     * queue that only offered {@code close()} could not be started and stopped by whatever manages it.
     */
    @Override
    default void close() {
        stop();
    }
}
