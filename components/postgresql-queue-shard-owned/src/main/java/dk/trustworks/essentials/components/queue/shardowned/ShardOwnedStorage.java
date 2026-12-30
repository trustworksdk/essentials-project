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

package dk.trustworks.essentials.components.queue.shardowned;

import org.postgresql.PGStatement;

import javax.sql.DataSource;
import java.sql.*;
import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.queue.shardowned.ShardOwnedSchema.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.FailFast.requireTrue;

/**
 * The storage seam of the shard-owned engine — every statement the design's hot path issues, and
 * nothing else. Policy (leases, cursors, hole chasing, retries) lives above this in
 * {@link ShardOwner}; SQL lives here.
 * <p>
 * The design's cost claim is visible in how few methods this has: an insert and a delete are the
 * only writes on the steady-state path. There is deliberately no claim or dequeue statement,
 * because ownership makes one unnecessary.
 *
 * <h2>{@code shard} is bound with {@code setInt}, against a {@code smallint} column</h2>
 * A shard is an {@code int} everywhere above this class — {@code shardCount}, the loop variables,
 * {@code MessageId.shard} — and every binding used to narrow it with a {@code (short)} cast to match
 * the column. Thirty-six of those read to a static analyser as an unchecked truncation, and they were
 * safe only because of an invariant it cannot see.
 * <p>
 * Binding the {@code int} directly is not a workaround for the warning; it is better on both counts
 * that mattered. PostgreSQL's {@code integer_ops} btree opfamily carries the cross-type
 * {@code int2 = int4} operators, so a comparison against a {@code smallint} column still uses the
 * index — verified on 17: identical {@code Index Only Scan} plans either way. And on the write side an
 * out-of-range value now raises {@code smallint out of range} instead of silently wrapping, which is
 * what {@code (short) 32768} did.
 * <p>
 * {@code queueId} is a real {@code short} and is still bound with {@code setShort}; nothing is cast
 * there.
 */
public final class ShardOwnedStorage {
    private final DataSource dataSource;
    private final short      queueId;

    public ShardOwnedStorage(DataSource dataSource, short queueId) {
        this.dataSource = requireNonNull(dataSource, "No dataSource provided");
        this.queueId = queueId;
    }


    /**
     * Run a batch as one transaction, whatever the caller's connection was set to.
     * <p>
     * Enqueue has to be all-or-nothing. Without this it is not: pgjdbc splits a large batch into
     * chunks and syncs each one, so PostgreSQL's implicit transaction covers a chunk rather than the
     * batch — a rejected row part way through leaves everything before it committed. Measured at
     * 2 295 of 5 000 rows persisted from a batch whose caller was told it had failed. A small batch
     * fits in one chunk and is atomic by accident, which is what makes this so easy to miss.
     * <p>
     * Partial enqueue is worst exactly where this design is aimed: a caller writing an outbox sees an
     * exception, reasonably assumes nothing was written, and retries — and half the batch is
     * delivered twice while the caller believes it was delivered once.
     */
    private <T> T inTransaction(Connection connection, SqlCall<T> work) throws SQLException {
        var autoCommit = connection.getAutoCommit();
        if (!autoCommit) {
            // Already inside the caller's transaction — the outbox case. Their commit decides, which
            // is the whole point of enqueueing transactionally.
            return work.call();
        }
        connection.setAutoCommit(false);
        try {
            var result = work.call();
            connection.commit();
            return result;
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /**
     * Give the current transaction its xid now, before it allocates an ordered-lane sequence value.
     * <p>
     * The ordered lane's watermark steps over a sequence value only once no transaction that could still
     * commit it is running, and it finds those transactions by their {@code backend_xid}. That holds only if
     * a writer has an xid by the time it holds a value, and PostgreSQL does not guarantee it: an xid is
     * assigned lazily, at the first heap write, and {@code nextval()} assigns one only on the calls that
     * WAL-log - one in every 32. For the other 31, {@code INSERT ... VALUES (..., nextval(...))} takes the
     * value first and the xid only when the row is written, and in between the writer is invisible. A second
     * producer committing a higher value into the same unit in that window let the watermark pass the first
     * one; its row landed below the cursor, reachable only by the head sweep, and a later {@code key_order}
     * of the same key was delivered first. Seen once in twenty minutes with two instances producing into
     * shared units; {@code ShardOwnedWatermarkXidWindowIT} holds the window open and reproduces it every time.
     * <p>
     * One extra statement per transaction. Harmless inside a caller's transaction, which is about to write
     * anyway.
     */
    private static void assignTransactionIdBeforeAllocating(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT pg_current_xact_id()")) {
            statement.execute();
        }
    }

    /**
     * A statement PostgreSQL plans afresh on every execution, from the parameters and the table as it is now - for the
     * shard-scoped reads and acknowledgements a pump or owner repeats on its one long-lived connection.
     * <p>
     * pgjdbc server-prepares a statement from its fifth use on a connection, and PostgreSQL then switches to a generic
     * plan if that costs no more than the custom ones it has made. A queue table vacuumed or analyzed while drained has
     * statistics saying it is empty ({@code relpages = 0, reltuples = 0}), which the planner trusts; the generic plan
     * made then is a sequential scan plus sort per shard, and it stays cached until the next analyze. When a burst
     * follows, a multi-shard read scans the whole table once per shard: 70 ms against 0.4 ms for 32 units of 1 000 rows
     * (the custom plan uses the {@code seq} index, planned in 0.08 ms). In the trading demo autovacuum drained-vacuumed
     * the ordered table just before the order flow in about half the runs, and one pump's queues then crawled at ~50
     * messages/s until auto-analyze 30-40 s later - so the flow ran at one of two speeds. Never server-prepared, each
     * execution is planned with the parameters and the table's current size. {@code ShardOwnedOrderedReadPlanIT}.
     */
    private static PreparedStatement prepareFreshlyPlanned(Connection connection, String sql) throws SQLException {
        var statement = connection.prepareStatement(sql);
        if (statement.isWrapperFor(PGStatement.class)) {
            statement.unwrap(PGStatement.class).setPrepareThreshold(0);
        }
        return statement;
    }

    @FunctionalInterface
    private interface SqlCall<T> {
        T call() throws SQLException;
    }

    /**
     * The queue every statement on this handle binds.
     */
    private volatile String queueLabel;

    /**
     * The queue's name for a log line - {@code 'Inbox:Orders:ExchangeReports' (id 30)} - read from the registry the first
     * time it is asked for and kept. The id alone ("Queue 30") told an operator nothing about where to look. Falls back
     * to the id when the registry cannot be read; never throws, since it is only ever called to log.
     */
    public String queueLabel() {
        var label = queueLabel;
        if (label != null) {
            return label;
        }
        try (var connection = open();
             var statement = connection.prepareStatement("SELECT queue_name FROM " + REGISTRY_TABLE + " WHERE queue_id = ?")) {
            statement.setShort(1, queueId);
            try (var resultSet = statement.executeQuery()) {
                label = resultSet.next() ? "'" + resultSet.getString(1) + "' (id " + queueId + ")" : "id " + queueId;
            }
        } catch (SQLException | RuntimeException e) {
            return "id " + queueId;
        }
        queueLabel = label;
        return label;
    }

    /**
     * Read one dead letter by the id its message had in its lane - the same id {@link #findMessage} answers for a live
     * message, and that a dead letter keeps when it is parked.
     */
    public Optional<DeadLetter> findDeadLetter(int shard, long seq, boolean ordered) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT source_lane, msg_key, seq, payload, attempts, last_error, shard, payload_type,"
                             + " blocked_by_key_order, COALESCE(key_order, 0) FROM " + DLQ_TABLE
                             + " WHERE queue_id = ? AND shard = ? AND seq = ? AND source_lane = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            statement.setString(4, ordered ? "ordered" : "unordered");
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                // wasNull() answers for the most recent get: read blocked_by_key_order first (see deadLetters)
                var blockedBy         = resultSet.getLong(9);
                var blockedByKeyOrder = resultSet.wasNull() ? null : blockedBy;
                return Optional.of(new DeadLetter(resultSet.getString(1), resultSet.getString(2), resultSet.getInt(7),
                                                  resultSet.getLong(3), resultSet.getBytes(4), resultSet.getInt(5),
                                                  resultSet.getString(6), resultSet.getInt(8),
                                                  blockedByKeyOrder, resultSet.getLong(10)));
            }
        }
    }

    public short queueId() {
        return queueId;
    }

    /**
     * A connection from the {@code DataSource}, bounded as {@link #open()} says. Close the connection this returns, never
     * one unwrapped from it to a driver's own type nor one a statement's {@link Statement#getConnection()} gives: inside
     * {@link NetworkWaitBound#during} or {@link NetworkWaitBound#call} only a close of the returned one sets its network
     * timeout back (see {@link NetworkWaitBound#bound}).
     */
    public Connection connection() throws SQLException {
        return open();
    }

    /**
     * Every connection this handle uses or hands out comes from here: the {@code DataSource}'s, bounded when the calling
     * thread runs inside {@link NetworkWaitBound#during} or {@link NetworkWaitBound#call} - a stop's database work on the
     * thread it may abandon, the hand-back of an ordered unit a stop kept, and a release of such a unit on request.
     */
    private Connection open() throws SQLException {
        return NetworkWaitBound.bound(dataSource.getConnection());
    }

    /**
     * Enqueue a batch as one multi-row insert. Sequence values come from the shard's own sequence
     * inside the same statement, so a message's identity is allocated and committed together.
     */
    public void enqueueBatch(Connection connection, int shard, List<byte[]> payloads, int payloadType) throws SQLException {
        enqueueRows(connection, shard, payloads.stream().map(payload -> new PayloadRow(payload, payloadType)).toList());
    }

    /**
     * As {@link #enqueueBatch}, but each row carries its own payload type.
     *
     * @return the allocated sequence values, ascending
     */
    public List<Long> enqueueRows(Connection connection, int shard, List<PayloadRow> rows) throws SQLException {
        return enqueueRows(connection, shard, rows, true);
    }

    /**
     * @param notify whether to issue the shard's wake-up notification inside the transaction. {@code false} leaves
     *               waking the owner to the caller, after commit - see {@code PostgresqlMessageQueue#wakeUp}
     */
    public List<Long> enqueueRows(Connection connection, int shard, List<PayloadRow> rows, boolean notify) throws SQLException {
        return inTransaction(connection, () -> enqueueBatchInternal(connection, shard, rows, notify));
    }

    private List<Long> enqueueBatchInternal(Connection connection, int shard, List<PayloadRow> rows, boolean notify) throws SQLException {
        // visible_at is now() plus the requested delay, computed by the SERVER. A client timestamp
        // here would make delayed delivery depend on the enqueueing node's clock, which is the one
        // thing the rest of this engine is careful never to do.
        var sql = "INSERT INTO " + UNORDERED_TABLE
                + " (queue_id, shard, seq, payload, payload_type, visible_at)"
                + " VALUES (?, ?, nextval(?::regclass), ?, ?, now() + make_interval(secs => ? / 1000.0))";
        var seqs = new ArrayList<Long>(rows.size());
        try (var statement = connection.prepareStatement(sql, new String[]{"seq"})) {
            for (var row : rows) {
                statement.setShort(1, queueId);
                statement.setInt(2, shard);
                statement.setString(3, ShardOwnedSchema.sequenceName(queueId, shard));
                statement.setBytes(4, row.payload());
                statement.setInt(5, row.payloadType());
                statement.setLong(6, row.delayMillis());
                statement.addBatch();
            }
            statement.executeBatch();
            try (var keys = statement.getGeneratedKeys()) {
                while (keys.next()) {
                    seqs.add(keys.getLong(1));
                }
            }
        }
        Collections.sort(seqs);
        // In the same transaction as the inserts: delivered at commit, discarded on rollback. One
        // hint per batch per shard rather than one per message — coalescing is what keeps the
        // notification queue from becoming the bottleneck it is famous for being.
        if (notify) {
            ShardWakeupListener.notifyShard(connection, queueId, "unordered", shard);
        }
        return seqs;
    }

    /**
     * Enqueue pre-claimed for local hand-off (§4.5 Tier 2).
     * <p>
     * The row is stamped with the enqueuing owner's fence, and that owner's cursor read excludes its
     * own fence — so the message is durable but invisible to the read path, because the owner already
     * has it in memory and is about to dispatch it directly. No read-back, and no extra write to
     * suppress one: the stamp rides along in the insert that was happening anyway.
     * <p>
     * On crash the lease expires and the fence changes, so the next owner's exclusion no longer
     * matches and the rows become visible again. The stamp is self-expiring.
     *
     * @return the allocated sequence values, ascending — which corresponds to payload order, because
     * {@code nextval} is applied in the ordinality order of the input array
     */
    public List<Long> enqueuePreClaimed(Connection connection, int shard, List<byte[]> payloads, int payloadType, long fence) throws SQLException {
        // A FIXED single-row statement batched with addBatch, not a multi-row VALUES list built per
        // call. The dynamic form worked, but its SQL text changed with the batch size, so pgjdbc's
        // prepared-statement cache never hit and every enqueue paid a fresh parse and plan. That
        // showed up as a p99 of 266 ms on the producer side while delivery itself was 2 ms — the
        // mechanism was fine and the statement was not.
        //
        // Generated keys rather than RETURNING, because they survive batching.
        var sql = "INSERT INTO " + UNORDERED_TABLE
                + " (queue_id, shard, seq, payload, payload_type, lease)"
                + " VALUES (?, ?, nextval(?::regclass), ?, ?, ?)";
        var seqs = new ArrayList<Long>(payloads.size());
        try (var statement = connection.prepareStatement(sql, new String[]{"seq"})) {
            for (var payload : payloads) {
                statement.setShort(1, queueId);
                statement.setInt(2, shard);
                statement.setString(3, ShardOwnedSchema.sequenceName(queueId, shard));
                statement.setBytes(4, payload);
                statement.setInt(5, payloadType);
                statement.setLong(6, fence);
                statement.addBatch();
            }
            statement.executeBatch();
            try (var keys = statement.getGeneratedKeys()) {
                while (keys.next()) {
                    seqs.add(keys.getLong(1));
                }
            }
        }
        // Sequence values are allocated in row order, so sorting re-establishes payload order without
        // depending on the order generated keys come back in.
        Collections.sort(seqs);
        ShardWakeupListener.notifyShard(connection, queueId, "unordered", shard);
        return seqs;
    }

    /**
     * Where a new owner's cursor starts: just below the shard's first row the cursor read can see, or - with none -
     * at the shard sequence's last allocated value.
     * <p>
     * The cursor used to start at 0, so the first read recorded every sequence value below the shard's first
     * remaining row as a hole: every message the shard had ever delivered and deleted, chased for
     * {@code holeExpiry}. A row below the starting point that is not readable yet - delayed, retrying, held by a
     * session, or allocated by a transaction that commits after the takeover - is delivered by the head sweep.
     */
    public long takeoverCursor(Connection connection, int shard) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT coalesce((SELECT min(seq) - 1 FROM " + UNORDERED_TABLE
                        + "                WHERE queue_id = ? AND shard = ? AND visible_at <= now()" + notRowLeasedClause() + "),"
                        + "                (SELECT CASE WHEN is_called THEN last_value ELSE last_value - 1 END FROM "
                        + ShardOwnedSchema.sequenceName(queueId, shard) + "))")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return Math.max(0L, resultSet.getLong(1));
            }
        }
    }

    /**
     * The fast path: a forward range scan on the primary key from the owner's cursor.
     * <p>
     * No lease predicate, no anti-join, no filtering of rows belonging to another consumer — the
     * owner knows what it has read, and nobody else reads this shard. Acked rows are gone, so there
     * are no dead tuples to rescan either.
     */
    public List<Row> readFromCursor(Connection connection, int shard, long cursor, int limit, long ownFence) throws SQLException {
        // Skip what this owner handed to itself. Anything stamped with a DIFFERENT fence belongs to
        // a dead owner and must be read normally, which is what makes the stamp self-expiring.
        var sql = "SELECT seq, payload, payload_type FROM " + UNORDERED_TABLE
                + " WHERE queue_id = ? AND shard = ? AND seq > ? AND visible_at <= now()"
                + " AND (lease IS NULL OR lease <> ?)"
                + notRowLeasedClause()
                + " ORDER BY seq LIMIT " + limit;
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, cursor);
            statement.setLong(4, ownFence);
            return readRows(statement);
        }
    }

    /**
     * What an unordered cursor read found: the rows, and how long until the shard's earliest not-yet-visible row becomes
     * visible.
     *
     * @param rows                   visible rows above the cursor, in {@code seq} order
     * @param millisUntilNextVisible empty when nothing is delayed
     */
    public record CursorRead(List<Row> rows, OptionalLong millisUntilNextVisible) {
    }

    /**
     * {@link #readFromCursor} and {@link #millisUntilNextVisible(Connection, int)} in ONE statement - the unordered form
     * of {@link #readOrderedFromCursorWithNextVisible}. The due time is the owner's only wake-up for a delayed row, and
     * the cursor read alone cannot tell it one exists: it filters on visibility, so a delayed row with no visible row
     * above it - a lone delayed message on a quiet shard - is not returned, books no hole, and was left to the head sweep
     * backed off to {@code maxSweepInterval}. Returning the due time with every read lets the read an enqueue's
     * notification causes learn of it, without a statement of its own.
     * <p>
     * Each half of the {@code UNION ALL} is the statement it replaces and keeps its own plan: the interval half is a
     * min/max probe of {@code (queue_id, shard, visible_at)}, one index descent however many rows are delayed. It comes
     * back as one extra row whose {@code seq} is NULL. The interval is computed by the SERVER, never
     * {@code min(visible_at)} minus the client clock.
     */
    public CursorRead readFromCursorWithNextVisible(Connection connection, int shard, long cursor, int limit, long ownFence) throws SQLException {
        var sql = "(SELECT seq, payload, payload_type, NULL::float8 AS until_ms FROM " + UNORDERED_TABLE
                + "  WHERE queue_id = ? AND shard = ? AND seq > ? AND visible_at <= now()"
                + "  AND (lease IS NULL OR lease <> ?)"
                + notRowLeasedClause()
                + "  ORDER BY seq LIMIT " + limit + ")"
                + " UNION ALL"
                + " (SELECT NULL, NULL, NULL, (EXTRACT(EPOCH FROM (min(visible_at) - now())) * 1000)::float8"
                + "  FROM " + UNORDERED_TABLE + " WHERE queue_id = ? AND shard = ? AND visible_at > now())";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, cursor);
            statement.setLong(4, ownFence);
            statement.setShort(5, queueId);
            statement.setInt(6, shard);
            try (var resultSet = statement.executeQuery()) {
                var rows      = new ArrayList<Row>();
                var untilNext = OptionalLong.empty();
                while (resultSet.next()) {
                    var seq = resultSet.getLong(1);
                    if (resultSet.wasNull()) {
                        var millis = resultSet.getDouble(4);
                        if (!resultSet.wasNull()) {
                            untilNext = OptionalLong.of(Math.max(0L, (long) millis));
                        }
                        continue;
                    }
                    rows.add(new Row(seq, resultSet.getBytes(2), resultSet.getInt(3)));
                }
                return new CursorRead(rows, untilNext);
            }
        }
    }

    /**
     * Milliseconds until the shard's earliest not-yet-visible row becomes deliverable, or empty when
     * there is none.
     * <p>
     * Delayed delivery needs this, and the backstop alone is not good enough for it. A delayed row is
     * invisible to the cursor read, so the reader steps over it and books it as a hole; the hole
     * chase cannot resolve it either, because the chase filters on visibility too. It would therefore
     * be abandoned after {@code holeExpiry} and left to the head sweep — which has backed off to
     * {@code maxSweepInterval} on a quiet shard, so a message asked to wait one second could arrive
     * thirty seconds late. Asking the server when the next row is due lets the owner park exactly
     * that long instead. Index-only against {@code (queue_id, shard, visible_at)}, once per sweep.
     */
    public OptionalLong millisUntilNextVisible(Connection connection, int shard) throws SQLException {
        return millisUntilNextVisible(connection, UNORDERED_TABLE, shard);
    }

    public OptionalLong millisUntilNextVisible(Connection connection, String table, int shard) throws SQLException {
        // The SERVER computes the difference, and what comes back is an interval rather than an
        // instant. Returning min(visible_at) and subtracting the client clock from it would be the
        // obvious shape and would reintroduce exactly the skew this engine avoids everywhere else:
        // a node whose clock runs five seconds behind the database would wait five seconds too long
        // for every delayed message. An interval is clock-free by construction.
        try (var statement = prepareFreshlyPlanned(connection,
                "SELECT EXTRACT(EPOCH FROM (min(visible_at) - now())) * 1000 FROM " + table
                        + " WHERE queue_id = ? AND shard = ? AND visible_at > now()")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return OptionalLong.empty();
                }
                // getDouble + wasNull, not getObject(Double.class): EXTRACT returns numeric, and
                // pgjdbc refuses numeric -> Double through getObject. That threw a PSQLException the
                // pump could not tell from a lost connection.
                var millis = resultSet.getDouble(1);
                return resultSet.wasNull() ? OptionalLong.empty() : OptionalLong.of(Math.max(0L, (long) millis));
            }
        }
    }

    /**
     * Targeted lookup for sequence values the cursor stepped over. Only issued when a hole exists,
     * and never allowed to stall the cursor.
     */
    public List<Row> readSpecific(Connection connection, int shard, Collection<Long> seqs) throws SQLException {
        if (seqs.isEmpty()) {
            return List.of();
        }
        var sql = "SELECT seq, payload, payload_type FROM " + UNORDERED_TABLE
                + " WHERE queue_id = ? AND shard = ? AND seq = ANY(?) AND visible_at <= now()"
                + notRowLeasedClause();
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setArray(3, connection.createArrayOf("bigint", seqs.toArray(Long[]::new)));
            return readRows(statement);
        }
    }

    /**
     * The backstop. Reads from the head of the shard regardless of cursor, so that anything a
     * crashed owner left behind — or a late commit the in-memory hole set has forgotten — is still
     * delivered. Runs rarely; correctness does not depend on the cursor being perfect, only on this
     * existing.
     */
    public List<Row> sweepFromHead(Connection connection, int shard, int limit, long ownFence,
                                   long handoffGraceMillis) throws SQLException {
        // The sweep must still recover a hand-off that was lost — the process died between the commit
        // and the dispatch — which is why it does not simply skip this owner's pre-claims. But a
        // pre-claim that was committed moments ago is far more likely to be in flight than lost, and
        // sweeping it produces a duplicate: the sweep delivers it, acknowledges it and deletes it,
        // and then the hand-off delivers it again with nothing left to deduplicate against. Measured
        // at one in 2 000 messages, and seven in 20 000.
        //
        // So a pre-claim of this owner's own is left alone until it is older than the grace. Older
        // than that and it really is orphaned, and the backstop does its job.
        var sql = "SELECT seq, payload, payload_type FROM " + UNORDERED_TABLE
                + " WHERE queue_id = ? AND shard = ? AND visible_at <= now()"
                + notRowLeasedClause()
                + " AND (lease IS NULL OR lease <> ? OR enqueued_at <= now() - make_interval(secs => ? / 1000.0))"
                + " ORDER BY seq LIMIT " + limit;
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, ownFence);
            statement.setLong(4, handoffGraceMillis);
            return readRows(statement);
        }
    }

    /**
     * Acknowledge a contiguous prefix in one range delete, and any out-of-order remainder in a
     * second statement.
     * <p>
     * A range delete over physically contiguous rows is far cheaper than the same number of
     * scattered single-row deletes — for the delete itself and for the vacuum that follows. Acks in
     * a shard are usually contiguous precisely because the owner reads in sequence order, so the
     * common case is the cheap one.
     */
    public int acknowledge(Connection connection, int shard, long contiguousThrough, Collection<Long> stragglers,
                           String owner, long fence) throws SQLException {
        return acknowledge(connection, shard, 0L, contiguousThrough, stragglers, owner, fence);
    }

    /**
     * {@link #acknowledge(Connection, int, long, Collection, String, long)} with the range delete bounded below:
     * {@code rangeAbove < seq <= contiguousThrough}.
     * <p>
     * A new owner starts its cursor just below the shard's first readable row instead of at 0, and a message whose
     * sequence value was allocated before that point but committed after it is delivered by the head sweep. The
     * range delete must not reach down to it before it is delivered, so the owner bounds the range at that point and
     * acknowledges anything at or below it by exact sequence value. The same holds above that point for a late commit
     * whose hole expired, so {@link ShardOwner} passes the seq just below the first one it acknowledges in the range,
     * never lower: every value in the range is then one it handled.
     */
    public int acknowledge(Connection connection, int shard, long rangeAbove, long contiguousThrough, Collection<Long> stragglers,
                           String owner, long fence) throws SQLException {
        var deleted = 0;
        if (contiguousThrough > rangeAbove) {
            try (var statement = prepareFreshlyPlanned(connection,
                    "DELETE FROM " + UNORDERED_TABLE + " u WHERE u.queue_id = ? AND u.shard = ? AND u.seq <= ? AND u.seq > ?"
                            // A row a session holds is not the owner's to delete. Without this the range
                            // delete would remove it once its hole expired — undelivered, and while a
                            // session was still working on it.
                            + " AND (u.lease_until IS NULL OR u.lease_until <= now())"
                            // Nor is a row that is not visible yet: a delayed message, or one waiting out
                            // a backoff that a previous owner scheduled. Either sits below the cursor as a
                            // hole, and once the hole expired nothing in memory protected it, so the next
                            // contiguous ack deleted it undelivered. Nothing this owner handled can be
                            // invisible — a retried message, whose row is, is acknowledged by exact seq.
                            + " AND u.visible_at <= now()"
                            + stillOwnedClause())) {
                statement.setShort(1, queueId);
                statement.setInt(2, shard);
                statement.setLong(3, contiguousThrough);
                statement.setLong(4, rangeAbove);
                statement.setString(5, owner);
                statement.setLong(6, fence);
                deleted += statement.executeUpdate();
            }
        }
        if (!stragglers.isEmpty()) {
            try (var statement = prepareFreshlyPlanned(connection,
                    "DELETE FROM " + UNORDERED_TABLE + " u WHERE u.queue_id = ? AND u.shard = ? AND u.seq = ANY(?)"
                            + stillOwnedClause())) {
                statement.setShort(1, queueId);
                statement.setInt(2, shard);
                statement.setArray(3, connection.createArrayOf("bigint", stragglers.toArray(Long[]::new)));
                statement.setString(4, owner);
                statement.setLong(5, fence);
                deleted += statement.executeUpdate();
            }
        }
        return deleted;
    }

    /**
     * Does this owner still hold the shard under this fence?
     * <p>
     * Needed because a delete affecting zero rows is ambiguous: it means either "the fence clause
     * rejected me" or "those rows were already gone". Reading the first as the second costs a lease
     * the owner still holds — it stops, the shard is re-acquired, and everything the outgoing owner
     * had in flight is redelivered. Asking is one primary-key lookup, and only on the ambiguous path.
     */
    public boolean stillOwns(String lane, int shard, String owner, long fence) throws SQLException {
        try (var connection = open()) {
            return stillOwns(connection, lane, shard, owner, fence);
        }
    }

    /**
     * {@link #stillOwns(String, int, String, long)}, asked over {@code connection}: for a caller that already holds one, as
     * the charge before a release does ({@link #chargeRowsInHandler}), so the question takes no second pool connection.
     */
    boolean stillOwns(Connection connection, String lane, int shard, String owner, long fence) throws SQLException {
        requireNonNull(connection, "No connection provided");
        try (var statement = connection.prepareStatement(
                     "SELECT 1 FROM " + LEASE_TABLE + " WHERE queue_id = ? AND lane = ? AND shard = ?"
                             + " AND owner = ? AND fence = ?")) {
            statement.setShort(1, queueId);
            statement.setString(2, lane);
            statement.setInt(3, shard);
            statement.setString(4, owner);
            statement.setLong(5, fence);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    /**
     * Allocate a fence for a pull session. Negative, so it can never be mistaken for an owner fence in
     * the shared {@code lease} column.
     */
    public long nextSessionFence() throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement("SELECT nextval('" + ShardOwnedSchema.SESSION_FENCE_SEQUENCE + "')");
             var resultSet = statement.executeQuery()) {
            resultSet.next();
            return -resultSet.getLong(1);
        }
    }

    /**
     * Claim up to {@code limit} unordered rows for a session, stamping each with the session's fence
     * and an expiry.
     * <p>
     * This is a write per claimed message, and that is the point rather than a regression: message and
     * batch scope buy finer granularity by paying for it, which is exactly the trade
     * {@code SessionScope} documents. The push fast path is untouched and still writes nothing.
     * <p>
     * {@code SKIP LOCKED} in the sub-select so two sessions polling the same shard step past each
     * other instead of queueing — the one place in this engine where that construct earns its keep,
     * because here there genuinely are several writers competing for the same rows.
     */
    public List<SessionRow> claimForSession(Connection connection, int shard, int limit,
                                            long sessionFence, long leaseMillis) throws SQLException {
        // The rows to update are selected by primary key - (queue_id, shard) and an array of seq - never by joining
        // the locking subquery back to the table. When the table was analyzed while drained the planner expects no
        // rows, and the join (WHERE (queue_id, shard, seq) IN (...)) became a nested loop over the shard, quadratic in
        // its size: a 32-row claim took 155 s instead of 7.5 ms at 20 000 rows per shard, and 2.8 s instead of 0.9 ms at
        // 2 000. ARRAY(...) is evaluated once, so the locked set is fixed before the UPDATE runs. Guarded by
        // ShardOwnedSessionClaimPlanIT
        try (var statement = connection.prepareStatement(claimForSessionSql())) {
            statement.setLong(1, sessionFence);
            statement.setLong(2, leaseMillis);
            statement.setShort(3, queueId);
            statement.setInt(4, shard);
            statement.setShort(5, queueId);
            statement.setInt(6, shard);
            statement.setInt(7, limit);
            try (var resultSet = statement.executeQuery()) {
                var rows = new ArrayList<SessionRow>();
                while (resultSet.next()) {
                    rows.add(new SessionRow(shard, resultSet.getLong(1), resultSet.getBytes(2),
                                            resultSet.getInt(3), resultSet.getInt(4)));
                }
                return rows;
            }
        }
    }

    /**
     * The statement {@link #claimForSession} runs. Binds, in order: the session fence, the lease in milliseconds,
     * then queue id and shard twice, then the limit
     */
    static String claimForSessionSql() {
        return "UPDATE " + UNORDERED_TABLE + " SET lease = ?, lease_until = now() + make_interval(secs => ? / 1000.0)"
                + " WHERE queue_id = ? AND shard = ? AND seq = ANY(ARRAY("
                + "   SELECT seq FROM " + UNORDERED_TABLE
                + "   WHERE queue_id = ? AND shard = ? AND visible_at <= now()"
                + "     AND (lease_until IS NULL OR lease_until <= now())"
                + "   ORDER BY seq LIMIT ? FOR UPDATE SKIP LOCKED))"
                + " RETURNING seq, payload, payload_type, attempts";
    }

    /**
     * Delete rows this session still holds. The lease is the fence: a session whose lease has lapsed
     * deletes nothing, because by then the rows are visible to the shard's owner again and may already
     * have been redelivered.
     */
    public int acknowledgeSessionRows(Connection connection, int shard, Collection<Long> seqs,
                                      long sessionFence) throws SQLException {
        if (seqs.isEmpty()) {
            return 0;
        }
        try (var statement = connection.prepareStatement(
                "DELETE FROM " + UNORDERED_TABLE + " WHERE queue_id = ? AND shard = ? AND seq = ANY(?)"
                        + " AND lease = ? AND lease_until > now()")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setArray(3, connection.createArrayOf("bigint", seqs.toArray(Long[]::new)));
            statement.setLong(4, sessionFence);
            return statement.executeUpdate();
        }
    }

    /**
     * Push every row this session holds further out. Returns how many were still its to extend.
     */
    public int extendSessionRows(Connection connection, long sessionFence, long leaseMillis) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE " + UNORDERED_TABLE + " SET lease_until = now() + make_interval(secs => ? / 1000.0)"
                        + " WHERE queue_id = ? AND lease = ? AND lease_until > now()")) {
            statement.setLong(1, leaseMillis);
            statement.setShort(2, queueId);
            statement.setLong(3, sessionFence);
            return statement.executeUpdate();
        }
    }

    /**
     * Hand back everything this session still holds, immediately. Closing without this would leave the
     * rows invisible until their leases lapsed, which is a delay nobody asked for when the session
     * shut down cleanly.
     */
    public int releaseSessionRows(Connection connection, long sessionFence) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE " + UNORDERED_TABLE + " SET lease = NULL, lease_until = NULL"
                        + " WHERE queue_id = ? AND lease = ?")) {
            statement.setShort(1, queueId);
            statement.setLong(2, sessionFence);
            return statement.executeUpdate();
        }
    }

    /**
     * Hand one row back, for {@code fail} — the caller has said it is not working on it any more.
     */
    public int releaseSessionRow(Connection connection, int shard, long seq, long sessionFence) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE " + UNORDERED_TABLE + " SET lease = NULL, lease_until = NULL"
                        + " WHERE queue_id = ? AND shard = ? AND seq = ? AND lease = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            statement.setLong(4, sessionFence);
            return statement.executeUpdate();
        }
    }

    /**
     * A row lease session's {@code fail}: count the attempt and hand the row back, visible at once, in one statement
     * guarded by the session's row lease. The count is the stored one plus one - the session pulled it with that
     * count - never a constant, which reset the budget of every message a session failed. A row another session has
     * claimed since this one's lease lapsed is left alone. The row's stored {@code last_error} is left as it is.
     *
     * @return whether the row was still this session's
     */
    public boolean failSessionRow(Connection connection, int shard, long seq, long sessionFence) throws SQLException {
        return failSessionRow(connection, shard, seq, sessionFence, null);
    }

    /**
     * {@link #failSessionRow(Connection, int, long, long)}, also storing the failure as the row's {@code last_error}.
     *
     * @param error the failure as {@link DeliveryErrorText} renders it; null leaves the stored one as it is. Only named in
     *              the statement when given, as in {@code scheduleRetry}, so a caller that stores none does not need the column
     * @return whether the row was still this session's
     */
    public boolean failSessionRow(Connection connection, int shard, long seq, long sessionFence, String error) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE " + UNORDERED_TABLE + " SET attempts = attempts + 1, visible_at = now(), lease = NULL, lease_until = NULL"
                        + (error != null ? ", last_error = ?" : "")
                        + " WHERE queue_id = ? AND shard = ? AND seq = ? AND lease = ?")) {
            var index = 1;
            if (error != null) {
                statement.setString(index++, error);
            }
            statement.setShort(index++, queueId);
            statement.setInt(index++, shard);
            statement.setLong(index++, seq);
            statement.setLong(index, sessionFence);
            return statement.executeUpdate() > 0;
        }
    }

    public record SessionRow(int shard, long seq, byte[] payload, int payloadType, int attempts) {
    }

    /**
     * Hides rows a pull session currently holds from the shard's owner, and reveals them again the
     * moment the session's lease lapses. The expiry is what makes the hand-back automatic: a session
     * whose process died leaves rows that come back on their own.
     */
    private static String notRowLeasedClause() {
        return " AND (lease_until IS NULL OR lease_until <= now())";
    }

    /**
     * The fence check of {@link #stillOwnedClause()} for either lane, against a row aliased {@code alias}.
     * Binds three parameters, in order: the lane, the owner and the fence.
     */
    private static String ownedByClause(String alias) {
        return " AND EXISTS (SELECT 1 FROM " + LEASE_TABLE + " l"
                + " WHERE l.queue_id = " + alias + ".queue_id AND l.lane = ? AND l.shard = " + alias + ".shard"
                + " AND l.owner = ? AND l.fence = ?)";
    }

    private static String laneOf(String table) {
        return ORDERED_TABLE.equals(table) ? "ordered" : "unordered";
    }

    /**
     * Fencing: a write only lands if the writer still holds the lease it was issued under.
     * <p>
     * A lease is a time-based guarantee, and a stop-the-world pause or a clock jump can make an owner
     * believe it still holds a shard that has already moved. Without this clause such an owner would
     * delete messages the new owner is about to deliver — silent loss, at exactly the moment the
     * system is already in trouble. One extra index lookup on the lease table's primary key, per
     * batch rather than per message.
     */
    private static String stillOwnedClause() {
        return " AND EXISTS (SELECT 1 FROM " + LEASE_TABLE + " l"
                + " WHERE l.queue_id = u.queue_id AND l.lane = 'unordered' AND l.shard = u.shard"
                + " AND l.owner = ? AND l.fence = ?)";
    }

    /**
     * Announce that this instance is alive and wants work.
     */
    public void heartbeatInstance(String instanceId) throws SQLException {
        heartbeat(instanceId);
    }

    /**
     * {@link #heartbeatInstance}, reporting whether the membership row was last refreshed by another process.
     * <p>
     * Every process stamps the row with its {@link #PROCESS_INCARNATION}. After this process has refreshed the row
     * once, finding another process's stamp means a second live process heartbeats under the same instance id: the
     * rebalance then counts the two as one instance, and they keep taking the same shards from each other. A process
     * restarted after a crash sees its predecessor's stamp once, on its first heartbeat, which the caller ignores.
     *
     * @return whether the row's previous stamp was another process's
     */
    public boolean heartbeat(String instanceId) throws SQLException {
        // The previous row is read by a CTE in the same statement; without FOR UPDATE it sees the row as it was
        // before the upsert
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "WITH previous AS (SELECT incarnation FROM " + INSTANCE_TABLE + " WHERE queue_id = ? AND instance_id = ?)"
                             + " INSERT INTO " + INSTANCE_TABLE + " (queue_id, instance_id, last_seen, incarnation) VALUES (?, ?, now(), ?)"
                             + " ON CONFLICT (queue_id, instance_id) DO UPDATE SET last_seen = now(), incarnation = EXCLUDED.incarnation"
                             + " RETURNING (SELECT incarnation FROM previous)")) {
            statement.setShort(1, queueId);
            statement.setString(2, instanceId);
            statement.setShort(3, queueId);
            statement.setString(4, instanceId);
            statement.setString(5, PROCESS_INCARNATION);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                var previous = resultSet.getString(1);
                return previous != null && !previous.equals(PROCESS_INCARNATION);
            }
        }
    }

    /**
     * A token per JVM, stamped on this process's membership rows - see {@link #heartbeat}. Per process rather than
     * per queue object: one process's unordered and ordered consumers share an instance id and must not look like two
     */
    static final String PROCESS_INCARNATION = UUID.randomUUID().toString();

    /**
     * Remove this instance from the membership table on the way out.
     * <p>
     * Without it a graceful stop is worse than a crash for the survivors. The departing instance
     * hands its leases back at once, so the shards are free — but its membership row goes on counting
     * as live for the whole staleness window, {@code fairShare} stays
     * {@code ceil(shardCount / liveInstances)} for a cluster that no longer exists, and every survivor
     * is already at that quota. The shards sit unowned and nobody is allowed to take them. That is
     * exactly the shape of an autoscaler scaling in.
     * <p>
     * Unconditional: whether the row may go is the caller's to decide, and only the caller knows. Liveness is this row
     * ({@link #ownerIsGoneClause()}), so once it is gone any instance takes a unit naming the instance at once. The
     * engine deletes it from the stop of a {@code ShardOwnedQueue} that kept no ordered unit - one whose key was still in
     * its handler past {@code shedGrace}, which must stay away from other instances until the instance's liveness lapses,
     * a lease TTL after its last heartbeat - and has not started again by the time the stop's hand-back, which may outlast
     * the stop, gets there. The two lanes of one {@code PostgresqlMessageQueue} subscription share an
     * instance id, and so this row; there a lane's stop leaves it to the other lane while that one is still running, has
     * kept an ordered unit, or is still handing one back, so the lane stopping last deletes it when neither lane's stop kept an ordered unit, and
     * nobody does when either kept one ({@code ShardOwnedQueue}'s {@code shareMembershipWith}). The pair knows that in memory, exactly, where the database does not: a lease row of
     * the other lane naming the instance - what an earlier revision of the engine went by - may be a unit that lane is
     * serving or kept, or one whose release failed, which nobody serves and which only held the other instances at a
     * stale fair share until the row aged out.
     */
    public void deregisterInstance(String instanceId) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "DELETE FROM " + INSTANCE_TABLE + " WHERE queue_id = ? AND instance_id = ?")) {
            statement.setShort(1, queueId);
            statement.setString(2, instanceId);
            statement.executeUpdate();
        }
    }

    /**
     * Drop membership rows far past any liveness window.
     * <p>
     * Rows were only ever upserted, never removed, so an instance id that changes per boot — which is
     * what an autoscaled deployment produces, and what the Spring starter defaults to — left one row
     * per pod that had ever run, forever, on a table every heartbeat of every queue scans.
     * <p>
     * The cutoff is deliberately far beyond {@code leaseTtl}: this is garbage collection, not liveness,
     * and a row young enough to matter to {@code fairShare} must never be removed by it.
     */
    public int pruneDepartedInstances(long staleAfterMillis) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "DELETE FROM " + INSTANCE_TABLE
                             + " WHERE queue_id = ? AND last_seen < now() - make_interval(secs => ? / 1000.0)")) {
            statement.setShort(1, queueId);
            statement.setLong(2, staleAfterMillis);
            return statement.executeUpdate();
        }
    }

    /**
     * Instances heartbeating for this queue, <b>floored at one</b>.
     * <p>
     * The floor is for {@code fairShare}, which divides by this and must not divide by zero. It makes
     * the value wrong for anything that wants to know whether anybody is there at all — zero
     * instances and one instance are indistinguishable — so a health report must use
     * {@link #countInstances} instead. Keeping both is deliberate: collapsing them would either
     * reintroduce a division by zero or make "nobody is consuming this queue" unreportable.
     *
     * @param staleAfterMillis an instance that has not been seen for this long is presumed gone
     */
    public int countLiveInstances(long staleAfterMillis) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM " + INSTANCE_TABLE
                             + " WHERE queue_id = ? AND last_seen > now() - make_interval(secs => ? / 1000.0)")) {
            statement.setShort(1, queueId);
            statement.setLong(2, staleAfterMillis);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return Math.max(1, resultSet.getInt(1));
            }
        }
    }

    /**
     * Instances heartbeating for this queue, unfloored — the truth, including zero.
     *
     * @param staleAfterMillis an instance that has not been seen for this long is presumed gone
     */
    public int countInstances(long staleAfterMillis) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM " + INSTANCE_TABLE
                             + " WHERE queue_id = ? AND last_seen > now() - make_interval(secs => ? / 1000.0)")) {
            statement.setShort(1, queueId);
            statement.setLong(2, staleAfterMillis);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Hand a shard back voluntarily by expiring its lease.
     * <p>
     * The fence is deliberately NOT bumped here — the next acquirer bumps it. Bumping on release
     * would invalidate the releasing owner's own in-flight acknowledgements before it has finished
     * draining them.
     */
    public void releaseLease(String lane, int shard, String owner) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     // owner = NULL, not a back-dated expiry: there is no expiry any more. The
                     // fence is still deliberately NOT bumped — the next acquirer bumps it, because
                     // bumping here would invalidate this owner's own in-flight acknowledgements.
                     "UPDATE " + LEASE_TABLE + " SET owner = NULL"
                             + " WHERE queue_id = ? AND lane = ? AND shard = ? AND owner = ?")) {
            statement.setShort(1, queueId);
            statement.setString(2, lane);
            statement.setInt(3, shard);
            statement.setString(4, owner);
            statement.executeUpdate();
        }
    }

    /**
     * Hand back every shard this owner holds on one lane, over ONE connection.
     * <p>
     * Same statement as {@link #releaseLease(String, int, String)} widened to a set of shards, and
     * the reason it exists is the shutdown path rather than throughput. Releasing one lease per
     * connection meant an instance holding the ordered lane's 64 units acquired 64 connections to
     * perform one logical operation — merely wasteful while the database is there, and the
     * difference between a shutdown and a hang while it is not: every acquisition then waits out the
     * pool's full {@code connectionTimeout} (30s at Hikari's default) before failing, so handing back
     * one lane of one queue took half an hour, and an application with several queues never finished
     * at all. One acquisition discovers an absent database once.
     *
     * <p>
     * <b>Unsafe across a restart with the same instance id</b>, which is why nothing in the engine calls it any more. The
     * release is bounded by the instance id alone, and the id cannot tell two runs of one instance apart: a queue stopped
     * and started again in the same process keeps its id, and {@link #acquireLeaseGrant} hands the new run a row that
     * already names it, under a newer fence. A release made on behalf of the earlier run then frees the row the new run
     * serves under, and another instance can take the unit while the new run is still delivering from it.
     *
     * @param shards the shards to release; releasing is bounded by {@code owner} as well, so a unit
     *               already taken away from this instance is left alone
     * @return how many leases were actually given up
     * @deprecated Use {@link #releaseFencedLeases(String, Map, String)}, which also requires the fence each unit was
     *             taken under, so a row the same instance id has taken again since is left alone.
     */
    @Deprecated(forRemoval = true, since = "0.60.1")
    public int releaseLeases(String lane, Collection<Integer> shards, String owner) throws SQLException {
        if (shards.isEmpty()) {
            return 0;
        }
        var shardArray = shards.stream().map(Integer::shortValue).toArray(Short[]::new);
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "UPDATE " + LEASE_TABLE + " SET owner = NULL"
                             + " WHERE queue_id = ? AND lane = ? AND shard = ANY(?) AND owner = ?")) {
            statement.setShort(1, queueId);
            statement.setString(2, lane);
            statement.setArray(3, connection.createArrayOf("int2", shardArray));
            statement.setString(4, owner);
            return statement.executeUpdate();
        }
    }

    /**
     * Hand back the given units of one lane that {@code owner} still holds under the given fences, in ONE statement over
     * ONE connection.
     * <p>
     * A row is released only while it names {@code owner} AND still carries the fence the unit was taken under. A unit
     * taken away from this instance is left alone, and so is one {@code owner} has taken again since, under a newer fence.
     * The instance id alone cannot tell two runs of one instance apart: a queue stopped and started again in the same
     * process keeps its instance id, and {@link #acquireLeaseGrant} hands it a row that already names it, under a new
     * fence; a release made on behalf of the earlier run would then free the row the new one serves under.
     * <p>
     * One statement for the whole set because the shutdown path calls it: one connection acquisition per unit meant a
     * lane of 64 units waited out the pool's {@code connectionTimeout} 64 times when the database was gone.
     *
     * @param lane         the lane the units belong to
     * @param fenceByShard each unit to release, with the fence its owner holds it under; empty releases nothing
     * @param owner        the instance id the rows must name
     * @return how many leases were actually given up
     */
    public int releaseFencedLeases(String lane, Map<Integer, Long> fenceByShard, String owner) throws SQLException {
        requireNonNull(lane, "No lane provided");
        requireNonNull(fenceByShard, "No fences provided");
        requireNonNull(owner, "No owner provided");
        if (fenceByShard.isEmpty()) {
            return 0;
        }
        try (var connection = open()) {
            return releaseFencedLeases(connection, lane, fenceByShard, owner);
        }
    }

    /**
     * {@link #releaseFencedLeases(String, Map, String)} on a connection the caller holds - one from {@link #connection()},
     * so it is bounded as {@link #open()} says - and leaves open. For a caller that must hold the connection before it
     * decides which units to release: {@code ShardOwnedQueue.releaseLeaseRows} takes it before it claims any owner's
     * release, so a claim is not held across the wait for a pool connection.
     *
     * @param connection   the connection to run the statement on; the caller closes it
     * @param lane         the lane the units belong to
     * @param fenceByShard each unit to release, with the fence its owner holds it under; empty releases nothing
     * @param owner        the instance id the rows must name
     * @return how many leases were actually given up
     */
    int releaseFencedLeases(Connection connection, String lane, Map<Integer, Long> fenceByShard, String owner) throws SQLException {
        requireNonNull(connection, "No connection provided");
        requireNonNull(lane, "No lane provided");
        requireNonNull(fenceByShard, "No fences provided");
        requireNonNull(owner, "No owner provided");
        if (fenceByShard.isEmpty()) {
            return 0;
        }
        var shards = new Integer[fenceByShard.size()];
        var fences = new Long[fenceByShard.size()];
        var index  = 0;
        for (var entry : fenceByShard.entrySet()) {
            shards[index] = entry.getKey();
            fences[index] = entry.getValue();
            index++;
        }
        try (var statement = connection.prepareStatement(
                     "UPDATE " + LEASE_TABLE + " l SET owner = NULL"
                             + " FROM unnest(?::int[], ?::bigint[]) AS released(shard, fence)"
                             + " WHERE l.queue_id = ? AND l.lane = ? AND l.owner = ?"
                             + "   AND l.shard = released.shard AND l.fence = released.fence")) {
            statement.setArray(1, connection.createArrayOf("int", shards));
            statement.setArray(2, connection.createArrayOf("bigint", fences));
            statement.setShort(3, queueId);
            statement.setString(4, lane);
            statement.setString(5, owner);
            return statement.executeUpdate();
        }
    }

    /**
     * Take or renew the shard's lease, bumping the fence on a change of owner.
     *
     * @return the fence held, or empty if another instance holds an unexpired lease
     */
    /**
     * The fences this instance still holds on one lane, in ONE statement — and a READ, not a write.
     * <p>
     * This replaced a per-unit lease renewal, which is the whole point. The heartbeat's job here is
     * to notice that a unit was taken away and stop the owner immediately, rather than let it find
     * out at acknowledgement time when it may already have dispatched work its successor is also
     * dispatching. Noticing is a question, not an assertion of ownership, so it does not need to
     * write anything: liveness now comes from the instance row, and the fence answers "is this still
     * mine".
     * <p>
     * Measured before the change, five idle queues holding 170 units: 17 lease writes a second
     * against 6.8 reads — 71% of an idle engine's cost was renewing rows to say nothing had changed.
     *
     * @return the fence currently recorded for each shard this instance still owns, by shard
     */
    public Map<Integer, Long> heldFences(String lane, int[] shards, String owner) throws SQLException {
        if (shards.length == 0) {
            return Map.of();
        }
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT shard, fence FROM " + LEASE_TABLE
                             + " WHERE queue_id = ? AND lane = ? AND owner = ? AND shard = ANY(?)")) {
            statement.setShort(1, queueId);
            statement.setString(2, lane);
            statement.setString(3, owner);
            statement.setArray(4, connection.createArrayOf("int", boxed(shards)));
            try (var resultSet = statement.executeQuery()) {
                var fences = new HashMap<Integer, Long>();
                while (resultSet.next()) {
                    fences.put(resultSet.getInt(1), resultSet.getLong(2));
                }
                return fences;
            }
        }
    }

    /**
     * Whether a lease row's owner is gone, for the two kinds of owner this table holds.
     * <p>
     * An <b>instance</b> leaves {@code lease_until} NULL and is judged by its row in
     * {@code shard_queue_instance}, which the heartbeat refreshes once per queue. It used to leave an
     * expiry instead, which meant WRITING one row per unit held on every heartbeat: invisible at a
     * handful of shards per lane, and the engine's dominant idle cost at a fixed sixty-four-unit
     * ordered space — measured at 17 lease writes a second against 6.8 reads, across five idle
     * queues. Liveness is a property of the instance, not of each unit it happens to hold.
     * <p>
     * A <b>pull session</b> is not an instance and heartbeats nothing, so it sets a real expiry and
     * renews it. That path is unchanged.
     * <p>
     * Correctness never rested on the expiry either way: it rests on the FENCE. An owner whose unit
     * is taken finds its fence bumped and its writes refused.
     * <p>
     * Binds one {@code ttlMillis} parameter, in statement order.
     */
    private static String ownerIsGoneClause() {
        return " ((l.lease_until IS NOT NULL AND l.lease_until <= now())"
                + "  OR (l.lease_until IS NULL AND NOT EXISTS (SELECT 1 FROM " + INSTANCE_TABLE + " i"
                + "        WHERE i.queue_id = l.queue_id AND i.instance_id = l.owner"
                + "          AND i.last_seen > now() - make_interval(secs => ? / 1000.0))))";
    }

    /**
     * Take or renew a unit for a pull SESSION, which is not an instance and heartbeats nothing, so it
     * carries a real expiry. See {@link #ownerIsGoneClause()}.
     */
    public Optional<Long> acquireSessionLease(String lane, int shard, String sessionId, long ttlMillis)
            throws SQLException {
        var sql = "UPDATE " + LEASE_TABLE + " l"
                + " SET owner = ?, lease_until = now() + make_interval(secs => ? / 1000.0),"
                + "     fence = CASE WHEN l.owner = ? THEN l.fence ELSE l.fence + 1 END"
                + " WHERE l.queue_id = ? AND l.lane = ? AND l.shard = ?"
                + "   AND (l.owner IS NULL OR l.owner = ? OR" + ownerIsGoneClause() + ")"
                + " RETURNING l.fence";
        try (var connection = open();
             var statement = connection.prepareStatement(sql)) {
            statement.setString(1, sessionId);
            statement.setLong(2, ttlMillis);
            statement.setString(3, sessionId);
            statement.setShort(4, queueId);
            statement.setString(5, lane);
            statement.setInt(6, shard);
            statement.setString(7, sessionId);
            statement.setLong(8, ttlMillis);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(resultSet.getLong(1)) : Optional.empty();
            }
        }
    }

    /**
     * Take a unit for an instance. <b>Always bumps the fence</b>, including when the row already names this owner.
     * <p>
     * Keeping the fence for a matching owner is right for a renewal, which is what this statement once also was, and
     * what {@link #acquireSessionLease} still is. For an instance it no longer renews anything - liveness is the
     * instance row - and it is only ever called for a unit this queue instance does not hold in memory. So a row
     * already naming this owner belongs to an earlier incarnation: this queue before a {@code stop()} that kept an
     * ordered unit because a key was still in a handler, or an earlier process that ran under the same instance id.
     * Taking it over under the same fence left that incarnation's writes valid - an in-JVM restart could start a key
     * the old handler was still running, and two processes sharing an id both acknowledged. A new fence refuses them.
     */
    public Optional<Long> acquireLease(String lane, int shard, String owner, long ttlMillis) throws SQLException {
        return acquireLeaseGrant(lane, shard, owner, ttlMillis).map(LeaseGrant::fence);
    }

    /**
     * {@link #acquireLease}, also reporting how the previous owner left the unit.
     * <p>
     * A voluntary release ({@link #releaseLease}) clears the owner after flushing acknowledgements, so a unit taken
     * with no owner was handed over cleanly. Anything else - an expired or taken-over owner, or an earlier
     * incarnation under this owner's own id - may have left a handler mid-delivery, and only that kind of takeover
     * charges the rows the previous owner could have had in flight with an attempt. Charging every takeover made
     * each routine deploy or rebalance cost every queued message an attempt.
     */
    public Optional<LeaseGrant> acquireLeaseGrant(String lane, int shard, String owner, long ttlMillis) throws SQLException {
        // RETURNING only sees the new owner, so the old one is read by a CTE joined into the UPDATE - joined, not
        // referenced from RETURNING: a CTE is evaluated where it is first used, and from RETURNING that is after the
        // UPDATE has changed the row, where it read nothing at all and every takeover looked unclean. A concurrent
        // acquirer blocks on the row lock and re-checks the WHERE against the winner's row, which names a live
        // owner, so it takes nothing
        var sql = "WITH previous AS (SELECT owner FROM " + LEASE_TABLE
                + "   WHERE queue_id = ? AND lane = ? AND shard = ?)"
                + " UPDATE " + LEASE_TABLE + " l"
                + " SET owner = ?, lease_until = NULL, fence = l.fence + 1"
                + " FROM previous p"
                + " WHERE l.queue_id = ? AND l.lane = ? AND l.shard = ?"
                + "   AND (l.owner IS NULL OR l.owner = ? OR" + ownerIsGoneClause() + ")"
                + " RETURNING l.fence, p.owner IS NULL";
        try (var connection = open();
             var statement = connection.prepareStatement(sql)) {
            statement.setShort(1, queueId);
            statement.setString(2, lane);
            statement.setInt(3, shard);
            statement.setString(4, owner);
            statement.setShort(5, queueId);
            statement.setString(6, lane);
            statement.setInt(7, shard);
            statement.setString(8, owner);
            statement.setLong(9, ttlMillis);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next()
                       ? Optional.of(new LeaseGrant(resultSet.getLong(1), resultSet.getBoolean(2)))
                       : Optional.empty();
            }
        }
    }

    /**
     * @param fence                 the fence the unit is now held under
     * @param previousOwnerReleased whether the previous owner released the unit voluntarily, after flushing its
     *                              acknowledgements - so it can have left nothing mid-delivery
     */
    public record LeaseGrant(long fence, boolean previousOwnerReleased) {
    }

    /**
     * The error recorded for a message dead-lettered by {@link #exhaustedAfterTakeover} whose live row stored no error of
     * its own. The owners hand {@code QueueObserver.deadLettered} a cause whose message is the error the dead letter was
     * actually stored with ({@link #moveExhaustedByTakeoversToDeadLetterIfOwned} returns it): this text, or the row's own.
     * <p>
     * It must hold for every row that pass can park, and the pass cannot tell them apart. Usually no failure was ever
     * recorded for the message - its handler never returned, or its owner lost the shard before recording one - but
     * a pull session's failure counts on the same row and does not dead-letter, so some of the attempts may have
     * failed. Since 0.61.1 a live row keeps the error of its latest recorded failure ({@code last_error}), and the pass
     * stores that instead ({@link #moveExhaustedByTakeoversToDeadLetterIfOwned}); this text is stored only for a row
     * that has none - no failure recorded, or recorded by an instance of an older release, which kept no error on a
     * live row. The text used to say that no failure was ever recorded, which was false for such a row.
     */
    public static final String EXHAUSTED_BY_TAKEOVERS = "Reached its attempt limit when the shard was taken over: an earlier "
            + "delivery ended with its process stopping (crashed or killed) or losing the shard, and no error from an "
            + "earlier delivery is stored on its live row";

    /**
     * The error recorded for a message of either lane dead-lettered as its unit was released while the message was still
     * in a handler that had not returned - an ordered unit past {@code stuckHandlerTimeout} or on request, an unordered
     * shard with the message in its handler longer than {@code stuckHandlerTimeout} - when the attempt that release charged
     * brought it to the redelivery limit (see {@link #chargeRowsInHandler}); also the message of the cause the owner hands
     * to {@code QueueObserver.deadLettered} for it. The delivery that brought it here recorded no failure: its handler had
     * not returned. The earlier attempts may have been failures; the error of the latest one is on the live row's
     * {@code last_error} (since 0.61.1) but is not carried into this dead letter, whose text a retried move matches on
     * ({@link #isDeadLetteredWith}).
     */
    public static final String EXHAUSTED_IN_A_RELEASED_HANDLER = "Reached its attempt limit when its shard or ordered unit was "
            + "released while this message was still in a handler that had not returned (past stuckHandlerTimeout, or an ordered "
            + "unit released on request), which counts that delivery as an attempt; any error an earlier delivery recorded is "
            + "not carried into this dead letter";

    /**
     * Bulk attempt increment on takeover.
     * <p>
     * A handler that crashes the JVM never records its attempt, so without this a poison message
     * loops forever. It is the only reason the steady-state path can get away with never writing an
     * attempt count.
     * <p>
     * Only the rows the previous owner can have had in flight are charged, not the whole backlog: charging every
     * row made each takeover cost every queued message an attempt, so a message that sat through a few of them
     * was dead-lettered by its first real failure. The previous owner dispatched in sequence order, held at most
     * {@code inFlightBound} handlers, and had at most {@code ackBatchSize} handled rows not yet deleted, so a row
     * it could have been handling is
     * <ul>
     *     <li>among the lowest {@code inFlightBound + ackBatchSize} visible rows that have never been charged,</li>
     *     <li>a retry that had come due, which it re-dispatches from memory regardless of sequence, or</li>
     *     <li>a row it pre-claimed for local hand-off, stamped with its fence ({@code fence - 1}).</li>
     * </ul>
     * <p>
     * <b>Fenced, like the acknowledgement, retry and dead-letter writes.</b> The charge lands only while
     * {@code owner} still holds the shard's lease under {@code fence}. An owner can reach its takeover after its lease
     * has moved on - taken by another instance, or released by a {@code stop()} that ended it before its pump took it
     * over - and its charge would then fall on rows the successor may be delivering, each reaching its redelivery
     * limit one failure early.
     *
     * @param inFlightBound how many handlers the previous owner could have had running at once
     * @param ackBatchSize  how many handled rows the previous owner could have held before flushing their deletes
     * @param owner         the instance taking the shard over
     * @param fence         the fence it holds the shard under; the previous owner's is the one before it
     * @return how many rows were charged: 0 also when {@code owner} no longer holds the lease under {@code fence} -
     *         {@link #stillOwns(String, int, String, long)} tells that apart from nothing to charge
     */
    public int bumpAttemptsOnTakeover(Connection connection, int shard, int inFlightBound, int ackBatchSize, String owner, long fence)
            throws SQLException {
        requireNonNull(owner, "No owner provided");
        var window = (int) Math.min(Integer.MAX_VALUE, (long) inFlightBound + ackBatchSize);
        try (var statement = connection.prepareStatement(
                "UPDATE " + UNORDERED_TABLE + " u SET attempts = u.attempts + 1"
                        + " WHERE u.queue_id = ? AND u.shard = ? AND u.seq IN ("
                        + "   SELECT seq FROM " + UNORDERED_TABLE
                        + "   WHERE queue_id = ? AND shard = ? AND visible_at <= now()"
                        + "     AND (attempts > 0 OR lease = ?)"
                        // A row a live pull session holds is that session's delivery, not the previous owner's
                        + notRowLeasedClause()
                        + "   UNION"
                        + "   (SELECT seq FROM " + UNORDERED_TABLE
                        + "    WHERE queue_id = ? AND shard = ? AND visible_at <= now() AND attempts = 0"
                        + notRowLeasedClause()
                        + "    ORDER BY seq LIMIT ?))"
                        + ownedByClause("u"))) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setShort(3, queueId);
            statement.setInt(4, shard);
            statement.setLong(5, fence - 1);
            statement.setShort(6, queueId);
            statement.setInt(7, shard);
            statement.setInt(8, window);
            statement.setString(9, "unordered");
            statement.setString(10, owner);
            statement.setLong(11, fence);
            return statement.executeUpdate();
        }
    }

    /**
     * The 0.60.0 form of the unordered lane's takeover charge, kept only so code compiled against that release still
     * links. It refuses every call and writes nothing.
     * <p>
     * It charged an attempt to every row of the shard, unfenced. Without the owner and the fence it cannot tell whether
     * the caller still holds the shard, so an owner whose lease had moved on would charge the rows its successor is
     * delivering; and without the in-flight bound it would charge the whole backlog on every takeover. Neither can be
     * supplied on the caller's behalf, so the call is refused rather than answered with that write.
     *
     * @throws UnsupportedOperationException always
     * @deprecated Use {@link #bumpAttemptsOnTakeover(Connection, int, int, int, String, long)}, which charges only the
     *             rows the previous owner could have had in flight, and only while {@code owner} holds the shard under
     *             {@code fence}.
     */
    @Deprecated(forRemoval = true, since = "0.60.1")
    public int bumpAttemptsOnTakeover(Connection connection, int shard) throws SQLException {
        throw new UnsupportedOperationException("bumpAttemptsOnTakeover(Connection, int) no longer charges anything: unfenced, it charged every row of the shard "
                                                        + "even after the caller's lease had moved on. Use bumpAttemptsOnTakeover(Connection, int, int, int, String, long)");
    }

    /**
     * The visible rows at or past the redelivery policy's limit, read right after a takeover's charge. Not only the
     * rows {@link #bumpAttemptsOnTakeover(Connection, int, int, int, String, long)} charged: any row at the limit that nobody holds, which includes one a pull
     * session failed up to it, since a session's failure counts on the row and never dead-letters. Most are messages
     * whose handler never completed - the delivering process stopped every time - so no failure will ever be
     * recorded for them, and without this they would be redelivered forever. They are parked with
     * {@link #EXHAUSTED_BY_TAKEOVERS}, whose text holds for both kinds.
     * <p>
     * Never a row nobody could have been delivering: one a live pull session holds, or an ordered row whose key is
     * held behind a retry in backoff or a dead letter. Those are not charged either, so one that reads as exhausted
     * here has a count left from before, and is dead-lettered as a failure, or parked behind the dead letter, when
     * its turn comes. A requested redelivery is never counted (see {@link #scheduleRequestedRedeliveryIfOwned}), so
     * a handler asking to wait can never bring a message here.
     *
     * @return the sequence values of the rows to dead-letter
     */
    public List<Long> exhaustedAfterTakeover(Connection connection, String table, int shard, int maxAttempts) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT a.seq FROM " + table + " a WHERE a.queue_id = ? AND a.shard = ? AND a.attempts >= ? AND a.visible_at <= now()"
                        + (ORDERED_TABLE.equals(table) ? orderedKeyNotHeldClause("a") : notRowLeasedClause())
                        + " ORDER BY a.seq")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setInt(3, maxAttempts);
            try (var resultSet = statement.executeQuery()) {
                var seqs = new ArrayList<Long>();
                while (resultSet.next()) {
                    seqs.add(resultSet.getLong(1));
                }
                return seqs;
            }
        }
    }

    /**
     * The attempt count stored on a live row, or 0 when the row is gone.
     * <p>
     * Read on the failure path only, the first time a message fails under an owner: the delivery read leaves the
     * count out on purpose (see {@code MessageHandler}), and an owner that seeded its in-memory count from 1 gave
     * every message a fresh budget on every takeover.
     */
    public int storedAttempts(Connection connection, String table, int shard, long seq) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT attempts FROM " + table + " WHERE queue_id = ? AND shard = ? AND seq = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getInt(1) : 0;
            }
        }
    }

    /**
     * The shard count the registry currently holds for this queue, or empty if it has no registry row
     * — a queue registered by raw id rather than by name has nothing to grow.
     */
    public OptionalInt currentShardCount() throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT shard_count FROM " + REGISTRY_TABLE + " WHERE queue_id = ?")) {
            statement.setShort(1, queueId);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next() ? OptionalInt.of(resultSet.getInt(1)) : OptionalInt.empty();
            }
        }
    }

    /**
     * The ordered routing space THIS QUEUE's data was written under.
     * <p>
     * Read from the registry rather than taken from {@link ShardOwnedSchema#ORDERED_UNITS}, and that
     * distinction is the whole point: the constant is only the default for a queue being created. A
     * key's unit is {@code mix(hash(key)) mod} this number, so a queue that already holds data must
     * keep routing by the number it was created with, whatever the running build would choose today.
     * Otherwise upgrading the default silently re-routes live keys — or, if guarded, refuses to start
     * and needs a human to drain and re-create the queue, which is the manual step this engine is
     * supposed not to have.
     * <p>
     * Falls back to the constant only when the queue is not registered, which is a caller error every
     * other path already reports.
     */
    public int orderedUnits() throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT ordered_units FROM " + REGISTRY_TABLE + " WHERE queue_id = ?")) {
            statement.setShort(1, queueId);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getInt(1) : ShardOwnedSchema.ORDERED_UNITS;
            }
        }
    }

    /**
     * How many shards of each lane have a live owner, in one query against the lease table.
     * <p>
     * The lease table is small — one row per shard per lane — so this is cheap enough to poll, which
     * is the point: it is the only signal that distinguishes "nobody is consuming this queue" from
     * "this queue is busy", and those look identical in depth.
     */
    public int[] ownedShardsPerLane(long ttlMillis) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT l.lane, count(*) FILTER (WHERE l.owner IS NOT NULL AND NOT"
                             + ownerIsGoneClause() + ")"
                             + " FROM " + LEASE_TABLE + " l WHERE l.queue_id = ? GROUP BY l.lane")) {
            statement.setLong(1, ttlMillis);
            statement.setShort(2, queueId);
            var owned = new int[]{0, 0};
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    if ("ordered".equals(resultSet.getString(1))) {
                        owned[1] = resultSet.getInt(2);
                    } else {
                        owned[0] = resultSet.getInt(2);
                    }
                }
            }
            return owned;
        }
    }

    /**
     * How many instances that are no longer live (their membership row is older than {@code ttlMillis}, or gone) still
     * own a unit of this queue, either lane. Such an owner either crashed, or stopped while a handler was still running
     * and kept the unit until that handler returns - the database cannot tell the two apart, so a caller that must know
     * nothing may still be handling a message counts both. {@link #ownedShardsPerLane(long)} leaves them out.
     */
    public int countDepartedOwnersHoldingUnits(long ttlMillis) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(DISTINCT l.owner) FROM " + LEASE_TABLE + " l"
                             + " WHERE l.owner IS NOT NULL AND" + ownerIsGoneClause() + " AND l.queue_id = ?")) {
            statement.setLong(1, ttlMillis);
            statement.setShort(2, queueId);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    public long countRemaining(int shard) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM " + UNORDERED_TABLE + " WHERE queue_id = ? AND shard = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }

    /**
     * How many messages this queue's unordered lane holds, and when the oldest of them that is ready for delivery
     * became ready - in one statement for every shard. A row a live pull session holds is out for delivery, not
     * ready; see {@link dk.trustworks.essentials.components.queue.shardowned.spi.QueueDepth#oldestReadyAt()} for what
     * "ready" cannot exclude.
     * <p>
     * Not one statement per shard. Shards only ever grow, so the
     * queue-wide count is exactly the sum the per-shard loop added up - at one statement per lane instead of one per
     * shard, which for the ordered lane's 64 units was the difference between 3 and 69 statements per depth read.
     */
    public ShardDepth unorderedDepth() throws SQLException {
        return queueDepth("SELECT count(*), min(visible_at) FILTER (WHERE visible_at <= now()" + notRowLeasedClause() + ")"
                                  + " FROM " + UNORDERED_TABLE + " WHERE queue_id = ?");
    }

    /**
     * {@link #unorderedDepth()} for the ordered lane. The ordered lane has no pull sessions, so every visible row
     * counts as ready - including one waiting behind its key's head while the head is being handled.
     */
    public ShardDepth orderedDepth() throws SQLException {
        return queueDepth("SELECT count(*), min(visible_at) FILTER (WHERE visible_at <= now())"
                                  + " FROM " + ORDERED_TABLE + " WHERE queue_id = ?");
    }

    private ShardDepth queueDepth(String sql) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(sql)) {
            statement.setShort(1, queueId);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                var oldestReady = resultSet.getTimestamp(2);
                return new ShardDepth(resultSet.getLong(1), oldestReady != null ? oldestReady.toInstant() : null);
            }
        }
    }

    /**
     * @param count         messages in the lane
     * @param oldestReadyAt when the oldest ready one became ready, or {@code null} when none is ready
     */
    public record ShardDepth(long count, Instant oldestReadyAt) {
    }

    public List<Long> allSeqs(int shard) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT seq FROM " + UNORDERED_TABLE + " WHERE queue_id = ? AND shard = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                var seqs = new ArrayList<Long>();
                while (resultSet.next()) {
                    seqs.add(resultSet.getLong(1));
                }
                return seqs;
            }
        }
    }

    private static List<Row> readRows(PreparedStatement statement) throws SQLException {
        try (var resultSet = statement.executeQuery()) {
            var rows = new ArrayList<Row>();
            while (resultSet.next()) {
                rows.add(new Row(resultSet.getLong(1), resultSet.getBytes(2), resultSet.getInt(3)));
            }
            return rows;
        }
    }


    // ---------------- ordered lane ----------------

    /**
     * Enqueue ordered messages. The caller has already routed each to the shard its key hashes to,
     * so a key's messages can only ever land in one shard — which is what lets the owner enforce
     * order in memory instead of asking the database to find each key's head.
     *
     * @return the allocated sequence values, ascending. An ordered message is addressed by
     * {@code seq} like every other — {@code key_order} is the producer's ordering hint, not
     * an identity, and returning it as one produced ids that no by-id operation could resolve.
     */
    public List<Long> enqueueOrderedBatch(Connection connection, int shard, List<OrderedPayload> messages) throws SQLException {
        return enqueueOrderedBatch(connection, shard, messages, true);
    }

    /**
     * @param notify whether to issue the shard's wake-up notification inside the transaction. {@code false} leaves
     *               waking the owner to the caller, after commit - see {@code PostgresqlMessageQueue#wakeUp}
     */
    public List<Long> enqueueOrderedBatch(Connection connection, int shard, List<OrderedPayload> messages, boolean notify) throws SQLException {
        return inTransaction(connection, () -> enqueueOrderedBatchInternal(connection, shard, messages, notify));
    }

    private List<Long> enqueueOrderedBatchInternal(Connection connection, int shard, List<OrderedPayload> messages, boolean notify) throws SQLException {
        assignTransactionIdBeforeAllocating(connection);
        var sql = "INSERT INTO " + ORDERED_TABLE
                + " (queue_id, shard, msg_key, key_order, seq, payload, payload_type, visible_at)"
                + " VALUES (?, ?, ?, ?, nextval(?::regclass), ?, ?, now() + make_interval(secs => ? / 1000.0))";
        var seqs = new ArrayList<Long>(messages.size());
        try (var statement = connection.prepareStatement(sql, new String[]{"seq"})) {
            for (var message : messages) {
                statement.setShort(1, queueId);
                statement.setInt(2, shard);
                statement.setString(3, message.key());
                statement.setLong(4, message.keyOrder());
                statement.setString(5, ShardOwnedSchema.orderedSequenceName(queueId));
                statement.setBytes(6, message.payload());
                statement.setInt(7, message.payloadType());
                statement.setLong(8, message.delayMillis());
                statement.addBatch();
            }
            statement.executeBatch();
            try (var keys = statement.getGeneratedKeys()) {
                while (keys.next()) {
                    seqs.add(keys.getLong(1));
                }
            }
        }
        Collections.sort(seqs);
        if (notify) {
            ShardWakeupListener.notifyShard(connection, queueId, "ordered", shard);
        }
        return seqs;
    }

    /**
     * {@link #enqueueOrderedBatch(Connection, int, List, boolean)}, but a message whose {@code (msg_key, key_order)} is
     * already queued in the shard is not inserted and not refused: the ordered lane's primary key would otherwise fail the
     * whole batch. For a producer whose key and order identify the message - an event processor's reader re-forwarding the
     * events since its last resume point after an unclean failover - enqueuing it again while it is queued is a no-op.
     * <p>
     * A skipped message still uses up a sequence value ({@code nextval} runs before the conflict is found). The ordered
     * lane's watermark does not care about holes; the unordered lane, whose holes are chased, is never written this way.
     *
     * @return per message, in the order given (not sorted): the sequence value inserted, the sequence value of the row
     * already queued under its key and order, or {@code 0} - which addresses nothing - when that row was delivered and
     * acknowledged between the insert and the lookup
     */
    public List<Long> enqueueOrderedBatchIfAbsent(Connection connection, int shard, List<OrderedPayload> messages, boolean notify) throws SQLException {
        return inTransaction(connection, () -> enqueueOrderedBatchIfAbsentInternal(connection, shard, messages, notify));
    }

    private List<Long> enqueueOrderedBatchIfAbsentInternal(Connection connection, int shard, List<OrderedPayload> messages, boolean notify) throws SQLException {
        assignTransactionIdBeforeAllocating(connection);
        var sql = "INSERT INTO " + ORDERED_TABLE
                + " (queue_id, shard, msg_key, key_order, seq, payload, payload_type, visible_at)"
                + " VALUES (?, ?, ?, ?, nextval(?::regclass), ?, ?, now() + make_interval(secs => ? / 1000.0))"
                + " ON CONFLICT (queue_id, shard, msg_key, key_order) DO NOTHING";
        var inserted = new HashMap<OrderedKey, Long>();
        try (var statement = connection.prepareStatement(sql, new String[]{"seq", "msg_key", "key_order"})) {
            for (var message : messages) {
                statement.setShort(1, queueId);
                statement.setInt(2, shard);
                statement.setString(3, message.key());
                statement.setLong(4, message.keyOrder());
                statement.setString(5, ShardOwnedSchema.orderedSequenceName(queueId));
                statement.setBytes(6, message.payload());
                statement.setInt(7, message.payloadType());
                statement.setLong(8, message.delayMillis());
                statement.addBatch();
            }
            statement.executeBatch();
            try (var keys = statement.getGeneratedKeys()) {
                while (keys.next()) {
                    inserted.put(new OrderedKey(keys.getString(2), keys.getLong(3)), keys.getLong(1));
                }
            }
        }
        var alreadyQueued = inserted.size() == messages.size()
                            ? Map.<OrderedKey, Long>of()
                            : queuedSeqs(connection, shard, messages.stream()
                                                                    .map(message -> new OrderedKey(message.key(), message.keyOrder()))
                                                                    .filter(key -> !inserted.containsKey(key))
                                                                    .toList());
        var seqs = new ArrayList<Long>(messages.size());
        for (var message : messages) {
            var key = new OrderedKey(message.key(), message.keyOrder());
            seqs.add(inserted.getOrDefault(key, alreadyQueued.getOrDefault(key, 0L)));
        }
        if (notify) {
            ShardWakeupListener.notifyShard(connection, queueId, "ordered", shard);
        }
        return seqs;
    }

    private Map<OrderedKey, Long> queuedSeqs(Connection connection, int shard, List<OrderedKey> keys) throws SQLException {
        var sql = "SELECT o.msg_key, o.key_order, o.seq FROM " + ORDERED_TABLE + " o"
                + " JOIN unnest(?::text[], ?::bigint[]) AS k(msg_key, key_order) ON o.msg_key = k.msg_key AND o.key_order = k.key_order"
                + " WHERE o.queue_id = ? AND o.shard = ?";
        var seqs = new HashMap<OrderedKey, Long>();
        try (var statement = connection.prepareStatement(sql)) {
            statement.setArray(1, connection.createArrayOf("text", keys.stream().map(OrderedKey::key).toArray()));
            statement.setArray(2, connection.createArrayOf("bigint", keys.stream().map(OrderedKey::keyOrder).toArray()));
            statement.setShort(3, queueId);
            statement.setInt(4, shard);
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    seqs.put(new OrderedKey(resultSet.getString(1), resultSet.getLong(2)), resultSet.getLong(3));
                }
            }
        }
        return seqs;
    }

    private record OrderedKey(String key, long keyOrder) {
    }

    /**
     * Discovery scan for the ordered lane, on the {@code seq} index.
     * <p>
     * Note what is absent: no correlated subquery asking whether an earlier {@code key_order} exists
     * for the same key, and no exclusion list of keys another thread happens to be working on. Both
     * are unnecessary because one owner sees all of a key's messages and remembers what it has in
     * flight. That query shape is the single most expensive thing a conventional ordered queue does
     * on every poll, and here it does not exist.
     */
    public List<OrderedRow> readOrderedFromCursor(Connection connection, int shard, long cursor, int limit) throws SQLException {
        var sql = "SELECT seq, msg_key, key_order, payload, payload_type FROM " + ORDERED_TABLE
                + " WHERE queue_id = ? AND shard = ? AND seq > ? AND visible_at <= now()"
                + " ORDER BY seq LIMIT " + limit;
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, cursor);
            return readOrderedRows(statement);
        }
    }

    /**
     * What a cursor read found: the rows, and how long until this unit's earliest not-yet-visible row becomes visible.
     *
     * @param rows                   visible rows above the cursor, in {@code seq} order
     * @param millisUntilNextVisible empty when nothing is delayed
     */
    public record OrderedRead(List<OrderedRow> rows, OptionalLong millisUntilNextVisible) {
    }

    /**
     * {@link #readOrderedFromCursor} and {@link #millisUntilNextVisible(Connection, String, int)} in ONE statement, so the
     * owner learns of a delayed row the read stepped over without a statement of its own. That due time is the owner's
     * only wake-up for such a row, and the head sweep that otherwise books it backs off to {@code maxSweepInterval}: a
     * separate lookup after each read that stepped over a value cost a statement (and often a transaction) per pass.
     * <p>
     * Shaped like {@link #sweepOrderedFromHeadWithNextVisible}: each half of the {@code UNION ALL} is the statement it
     * replaces, so each keeps its own plan - the interval half is a min/max index probe of {@code (queue_id, shard,
     * visible_at)}, one descent however many rows are delayed - and the interval comes back as one extra row whose
     * {@code seq} is NULL. The interval is computed by the SERVER, never {@code min(visible_at)} minus the client clock.
     */
    public OrderedRead readOrderedFromCursorWithNextVisible(Connection connection, int shard, long cursor, int limit) throws SQLException {
        var sql = "(SELECT seq, msg_key, key_order, payload, payload_type, NULL::float8 AS until_ms FROM " + ORDERED_TABLE
                + "  WHERE queue_id = ? AND shard = ? AND seq > ? AND visible_at <= now() ORDER BY seq LIMIT " + limit + ")"
                + " UNION ALL"
                + " (SELECT NULL, NULL, NULL, NULL, NULL, (EXTRACT(EPOCH FROM (min(visible_at) - now())) * 1000)::float8"
                + "  FROM " + ORDERED_TABLE + " WHERE queue_id = ? AND shard = ? AND visible_at > now())";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, cursor);
            statement.setShort(4, queueId);
            statement.setInt(5, shard);
            try (var resultSet = statement.executeQuery()) {
                var rows      = new ArrayList<OrderedRow>();
                var untilNext = OptionalLong.empty();
                while (resultSet.next()) {
                    var seq = resultSet.getLong(1);
                    if (resultSet.wasNull()) {
                        var millis = resultSet.getDouble(6);
                        if (!resultSet.wasNull()) {
                            untilNext = OptionalLong.of(Math.max(0L, (long) millis));
                        }
                        continue;
                    }
                    rows.add(new OrderedRow(seq, resultSet.getString(2), resultSet.getLong(3),
                                            resultSet.getBytes(4), resultSet.getInt(5)));
                }
                return new OrderedRead(rows, untilNext);
            }
        }
    }

    /**
     * The identifiers of every write transaction running right now, which is how the ordered lane
     * decides when a sequence value it has stepped over can never arrive.
     * <p>
     * <b>Why identity and not ordering.</b> The obvious formulation is to keep the highest running
     * xid and wait for {@code pg_snapshot_xmin} to pass it, but {@code backend_xid} is a 32-bit
     * {@code xid} that wraps while {@code pg_snapshot_xmin} returns a non-wrapping {@code xid8}, and
     * there is no cast between them — the comparison would be wrong once per wraparound cycle and
     * correct in every test. Comparing sets by equality needs no ordering at all. Two identical xids
     * separated by a full wraparound cannot both appear inside a window measured in milliseconds.
     * <p>
     * <b>Why not the snapshot.</b> A snapshot's {@code xmax} is {@code latestCompletedXid + 1}, so a
     * transaction holding an assigned xid sits at or above it and appears in neither the in-progress
     * list nor below {@code xmax} — a single running writer reads as {@code 55486:55486:}, an
     * apparently empty snapshot. Deciding safety from {@code pg_current_snapshot()} alone therefore
     * steps over live writers. See {@code docs/design/durable-queue-ordered-routing-design.md} §3.
     * <p>
     * Read <em>after</em> the value it protects, never before: a transaction that allocates a
     * sequence value after this returns is not in the set, and must not be treated as retired.
     */
    public Set<Long> runningWriteTransactionIds(Connection connection) throws SQLException {
        // backend_xid is visible to an ordinary role on PostgreSQL 17.5 without pg_read_all_stats,
        // verified against a role holding only table and sequence privileges. If a deployment ever
        // redacts it this returns a SUBSET, which is unsafe rather than merely degraded, so the
        // engine probes for it at start-up rather than trusting it here.
        //
        // The view, not pg_stat_get_activity(NULL) directly: once pgJDBC prepares the statement on the server the
        // planner has already removed the view's joins, so calling the function saves nothing, and measured it cost
        // more per call (docs/design/durable-queue-measurements.md §3.18). The start-up check reads the same view.
        try (var statement = connection.prepareStatement(
                "SELECT backend_xid::text::bigint FROM pg_stat_activity WHERE backend_xid IS NOT NULL");
             var resultSet = statement.executeQuery()) {
            var running = new HashSet<Long>();
            while (resultSet.next()) {
                running.add(resultSet.getLong(1));
            }
            return running;
        }
    }

    // readOrderedSpecific is gone with the hole chase it existed for. The ordered lane no longer
    // queries for a value it stepped over, because it no longer steps over one: the cursor waits and
    // the next ordinary read picks the value up. The unordered lane keeps its equivalent
    // (readSpecific), which is still the chase path there.

    /**
     * The cursor read for MANY shards in one statement.
     * <p>
     * <b>Why {@code LATERAL} and not a join.</b> The obvious shape — a list of per-shard cursors joined
     * to the table — is plan-unstable: the planner merge-joins it, pushes the cursor down to a join
     * filter and scans the whole discovery index (68 ms under backlog, 234 ms on a sparse wake-up,
     * against 0.6 ms for the nested loop it picks in the third case). A per-row {@code LIMIT} inside a
     * {@code LATERAL} cannot be satisfied by a merge join, so the nested loop stops being a preference
     * and becomes the only legal plan.
     *
     * <b>The queue id is a PARAMETER, not this handle's.</b> These three are the only statements
     * issued by a {@link ShardPump} rather than by an owner, and a pump is shared by every queue in
     * the process — {@code ShardRuntime} hands it a storage handle bound to queue id 0 purely to open
     * connections. Binding {@code this.queueId} here therefore queried queue 0 and matched nothing,
     * silently: the cursor read returned no rows and every message arrived via the per-shard head
     * sweep instead, and the batched sweep returned no rows while the owner recorded that it had
     * swept. Group by queue and pass the owner's own id.
     *
     * @param perShardLimit rows per shard. NOT a share of one batch: each shard must be able to return
     *                      as much as it would have on its own, or this returns a different result
     *                      from the per-shard reads it replaces.
     * @return rows by shard; a shard with nothing to return is absent rather than empty
     */
    public Map<Integer, List<OrderedRow>> readOrderedFromCursors(Connection connection,
                                                                 short forQueueId,
                                                                 int[] shards,
                                                                 long[] cursors,
                                                                 int perShardLimit) throws SQLException {
        if (shards.length == 0) {
            return Map.of();
        }
        var sql = "SELECT x.shard, x.seq, x.msg_key, x.key_order, x.payload, x.payload_type"
                + " FROM unnest(?::int[], ?::bigint[]) AS cur(shard, cursor),"
                + " LATERAL (SELECT o.shard, o.seq, o.msg_key, o.key_order, o.payload, o.payload_type"
                + "          FROM " + ORDERED_TABLE + " o"
                + "          WHERE o.queue_id = ? AND o.shard = cur.shard::smallint AND o.seq > cur.cursor"
                + "            AND o.visible_at <= now()"
                + "          ORDER BY o.seq LIMIT " + perShardLimit + ") x";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setArray(1, connection.createArrayOf("int", boxed(shards)));
            statement.setArray(2, connection.createArrayOf("bigint", boxed(cursors)));
            statement.setShort(3, forQueueId);
            return readOrderedRowsByShard(statement);
        }
    }

    /**
     * What a batched cursor read found, by unit.
     *
     * @param rows                   rows by unit; a unit with none is absent
     * @param millisUntilNextVisible by unit; a unit with nothing delayed is absent
     */
    public record BatchedOrderedRead(Map<Integer, List<OrderedRow>> rows, Map<Integer, Long> millisUntilNextVisible) {
        public static final BatchedOrderedRead NONE = new BatchedOrderedRead(Map.of(), Map.of());
    }

    /**
     * {@link #readOrderedFromCursors} with each unit's next due time, in ONE statement - the batched form of
     * {@link #readOrderedFromCursorWithNextVisible}, for the same reason. The interval is one correlated min/max probe
     * per unit ({@code min(visible_at)} under equality on queue and unit, so the planner reads one entry of
     * {@code (queue_id, shard, visible_at)} per unit), NOT {@code shard = ANY(?) ... GROUP BY shard}, which reads every
     * delayed row of every unit - affordable on the sweep's cadence, not on every read. The queue id is a PARAMETER -
     * see {@link #readOrderedFromCursors}.
     */
    public BatchedOrderedRead readOrderedFromCursorsWithNextVisible(Connection connection,
                                                                    short forQueueId,
                                                                    int[] shards,
                                                                    long[] cursors,
                                                                    int perShardLimit) throws SQLException {
        if (shards.length == 0) {
            return BatchedOrderedRead.NONE;
        }
        var sql = "SELECT x.shard, x.seq, x.msg_key, x.key_order, x.payload, x.payload_type, NULL::float8 AS until_ms"
                + " FROM unnest(?::int[], ?::bigint[]) AS cur(shard, cursor),"
                + " LATERAL (SELECT o.shard, o.seq, o.msg_key, o.key_order, o.payload, o.payload_type"
                + "          FROM " + ORDERED_TABLE + " o"
                + "          WHERE o.queue_id = ? AND o.shard = cur.shard::smallint AND o.seq > cur.cursor"
                + "            AND o.visible_at <= now()"
                + "          ORDER BY o.seq LIMIT " + perShardLimit + ") x"
                + " UNION ALL"
                + " SELECT n.shard, NULL, NULL, NULL, NULL, NULL,"
                + "        (SELECT (EXTRACT(EPOCH FROM (min(d.visible_at) - now())) * 1000)::float8 FROM " + ORDERED_TABLE + " d"
                + "          WHERE d.queue_id = ? AND d.shard = n.shard::smallint AND d.visible_at > now())"
                + " FROM unnest(?::int[]) AS n(shard)";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            var shardArray = connection.createArrayOf("int", boxed(shards));
            statement.setArray(1, shardArray);
            statement.setArray(2, connection.createArrayOf("bigint", boxed(cursors)));
            statement.setShort(3, forQueueId);
            statement.setShort(4, forQueueId);
            statement.setArray(5, shardArray);
            try (var resultSet = statement.executeQuery()) {
                var rows      = new HashMap<Integer, List<OrderedRow>>();
                var untilNext = new HashMap<Integer, Long>();
                while (resultSet.next()) {
                    var shard = resultSet.getInt(1);
                    var seq   = resultSet.getLong(2);
                    if (resultSet.wasNull()) {
                        var millis = resultSet.getDouble(7);
                        if (!resultSet.wasNull()) {
                            untilNext.put(shard, Math.max(0L, (long) millis));
                        }
                        continue;
                    }
                    rows.computeIfAbsent(shard, ignored -> new ArrayList<>())
                        .add(new OrderedRow(seq, resultSet.getString(3), resultSet.getLong(4),
                                            resultSet.getBytes(5), resultSet.getInt(6)));
                }
                return new BatchedOrderedRead(rows, untilNext);
            }
        }
    }

    /**
     * The head sweep for MANY shards in one statement. Same shape and reason as {@link #readOrderedFromCursors}.
     */
    public Map<Integer, List<OrderedRow>> sweepOrderedFromHeads(Connection connection, short forQueueId,
                                                                int[] shards,
                                                                int perShardLimit) throws SQLException {
        if (shards.length == 0) {
            return Map.of();
        }
        var sql = "SELECT x.shard, x.seq, x.msg_key, x.key_order, x.payload, x.payload_type"
                + " FROM unnest(?::int[]) AS s(shard),"
                + " LATERAL (SELECT o.shard, o.seq, o.msg_key, o.key_order, o.payload, o.payload_type"
                + "          FROM " + ORDERED_TABLE + " o"
                + "          WHERE o.queue_id = ? AND o.shard = s.shard::smallint AND o.visible_at <= now()"
                + "          ORDER BY o.seq LIMIT " + perShardLimit + ") x";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setArray(1, connection.createArrayOf("int", boxed(shards)));
            statement.setShort(2, forQueueId);
            return readOrderedRowsByShard(statement);
        }
    }

    /**
     * When each shard's earliest delayed row becomes visible, for MANY shards in one statement. The
     * SERVER computes the interval, as the single-shard form does — subtracting a client clock is what
     * makes node skew matter, and this engine does not have that bug anywhere else.
     *
     * @return milliseconds until the next visible row, by shard; a shard with nothing delayed is absent
     */
    public Map<Integer, Long> millisUntilNextVisibleByShard(Connection connection, short forQueueId,
                                                            String table, int[] shards) throws SQLException {
        if (shards.length == 0) {
            return Map.of();
        }
        try (var statement = prepareFreshlyPlanned(connection,
                "SELECT shard, EXTRACT(EPOCH FROM (min(visible_at) - now())) * 1000 FROM " + table
                        + " WHERE queue_id = ? AND shard = ANY(?) AND visible_at > now() GROUP BY shard")) {
            statement.setShort(1, forQueueId);
            statement.setArray(2, connection.createArrayOf("int", boxed(shards)));
            try (var resultSet = statement.executeQuery()) {
                var byShard = new HashMap<Integer, Long>();
                while (resultSet.next()) {
                    var millis = resultSet.getDouble(2);
                    if (!resultSet.wasNull()) {
                        byShard.put(resultSet.getInt(1), Math.max(0L, (long) millis));
                    }
                }
                return byShard;
            }
        }
    }

    private Map<Integer, List<OrderedRow>> readOrderedRowsByShard(PreparedStatement statement) throws SQLException {
        try (var resultSet = statement.executeQuery()) {
            var byShard = new HashMap<Integer, List<OrderedRow>>();
            while (resultSet.next()) {
                byShard.computeIfAbsent(resultSet.getInt(1), ignored -> new ArrayList<>())
                       .add(new OrderedRow(resultSet.getLong(2), resultSet.getString(3), resultSet.getLong(4),
                                           resultSet.getBytes(5), resultSet.getInt(6)));
            }
            return byShard;
        }
    }

    private static Integer[] boxed(int[] values) {
        var boxed = new Integer[values.length];
        for (var index = 0; index < values.length; index++) {
            boxed[index] = values[index];
        }
        return boxed;
    }

    private static Long[] boxed(long[] values) {
        var boxed = new Long[values.length];
        for (var index = 0; index < values.length; index++) {
            boxed[index] = values[index];
        }
        return boxed;
    }

    /**
     * What a head sweep found: the rows, and how long until this unit's next delayed row becomes visible.
     *
     * @param rows                   visible rows from the head, in {@code seq} order
     * @param millisUntilNextVisible empty when nothing is delayed
     */
    public record OrderedSweep(List<OrderedRow> rows, OptionalLong millisUntilNextVisible) {
    }

    /**
     * {@link #sweepOrderedFromHead} and {@link #millisUntilNextVisible(Connection, String, int)} in ONE statement: every
     * sweep asked both, as two round trips. Each half of the {@code UNION ALL} is exactly the statement it replaces, so
     * each keeps its own plan; the interval comes back as one extra row whose {@code seq} is NULL (the aggregate always
     * returns a row, its value NULL when nothing is delayed). Still computed by the SERVER - see
     * {@link #millisUntilNextVisible(Connection, String, int)}.
     */
    public OrderedSweep sweepOrderedFromHeadWithNextVisible(Connection connection, int shard, int limit) throws SQLException {
        var sql = "(SELECT seq, msg_key, key_order, payload, payload_type, NULL::float8 AS until_ms FROM " + ORDERED_TABLE
                + "  WHERE queue_id = ? AND shard = ? AND visible_at <= now() ORDER BY seq LIMIT " + limit + ")"
                + " UNION ALL"
                + " (SELECT NULL, NULL, NULL, NULL, NULL, (EXTRACT(EPOCH FROM (min(visible_at) - now())) * 1000)::float8"
                + "  FROM " + ORDERED_TABLE + " WHERE queue_id = ? AND shard = ? AND visible_at > now())";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setShort(3, queueId);
            statement.setInt(4, shard);
            try (var resultSet = statement.executeQuery()) {
                var rows      = new ArrayList<OrderedRow>();
                var untilNext = OptionalLong.empty();
                while (resultSet.next()) {
                    var seq = resultSet.getLong(1);
                    if (resultSet.wasNull()) {
                        var millis = resultSet.getDouble(6);
                        if (!resultSet.wasNull()) {
                            untilNext = OptionalLong.of(Math.max(0L, (long) millis));
                        }
                        continue;
                    }
                    rows.add(new OrderedRow(seq, resultSet.getString(2), resultSet.getLong(3),
                                            resultSet.getBytes(4), resultSet.getInt(5)));
                }
                return new OrderedSweep(rows, untilNext);
            }
        }
    }

    /**
     * What a batched head sweep found, by unit.
     *
     * @param rows                   rows by unit; a unit with none is absent
     * @param millisUntilNextVisible by unit; a unit with nothing delayed is absent
     */
    public record BatchedOrderedSweep(Map<Integer, List<OrderedRow>> rows, Map<Integer, Long> millisUntilNextVisible) {
        public static final BatchedOrderedSweep NONE = new BatchedOrderedSweep(Map.of(), Map.of());
    }

    /**
     * {@link #sweepOrderedFromHeads} and {@link #millisUntilNextVisibleByShard} in ONE statement, for the same reason and
     * in the same way as {@link #sweepOrderedFromHeadWithNextVisible}: each half of the {@code UNION ALL} is the
     * statement it replaces (the {@code LATERAL} half keeps its structural nested loop), and an interval row is told
     * apart by its NULL {@code seq}. The queue id is a PARAMETER - see {@link #readOrderedFromCursors}.
     */
    public BatchedOrderedSweep sweepOrderedFromHeadsWithNextVisible(Connection connection, short forQueueId,
                                                                    int[] shards, int perShardLimit) throws SQLException {
        if (shards.length == 0) {
            return BatchedOrderedSweep.NONE;
        }
        var sql = "SELECT x.shard, x.seq, x.msg_key, x.key_order, x.payload, x.payload_type, NULL::float8 AS until_ms"
                + " FROM unnest(?::int[]) AS s(shard),"
                + " LATERAL (SELECT o.shard, o.seq, o.msg_key, o.key_order, o.payload, o.payload_type"
                + "          FROM " + ORDERED_TABLE + " o"
                + "          WHERE o.queue_id = ? AND o.shard = s.shard::smallint AND o.visible_at <= now()"
                + "          ORDER BY o.seq LIMIT " + perShardLimit + ") x"
                + " UNION ALL"
                + " SELECT shard, NULL, NULL, NULL, NULL, NULL, (EXTRACT(EPOCH FROM (min(visible_at) - now())) * 1000)::float8"
                + " FROM " + ORDERED_TABLE
                + " WHERE queue_id = ? AND shard = ANY(?) AND visible_at > now() GROUP BY shard";
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            var shardArray = connection.createArrayOf("int", boxed(shards));
            statement.setArray(1, shardArray);
            statement.setShort(2, forQueueId);
            statement.setShort(3, forQueueId);
            statement.setArray(4, shardArray);
            try (var resultSet = statement.executeQuery()) {
                var rows      = new HashMap<Integer, List<OrderedRow>>();
                var untilNext = new HashMap<Integer, Long>();
                while (resultSet.next()) {
                    var shard = resultSet.getInt(1);
                    var seq   = resultSet.getLong(2);
                    if (resultSet.wasNull()) {
                        var millis = resultSet.getDouble(7);
                        if (!resultSet.wasNull()) {
                            untilNext.put(shard, Math.max(0L, (long) millis));
                        }
                        continue;
                    }
                    rows.computeIfAbsent(shard, ignored -> new ArrayList<>())
                        .add(new OrderedRow(seq, resultSet.getString(3), resultSet.getLong(4),
                                            resultSet.getBytes(5), resultSet.getInt(6)));
                }
                return new BatchedOrderedSweep(rows, untilNext);
            }
        }
    }

    public List<OrderedRow> sweepOrderedFromHead(Connection connection, int shard, int limit) throws SQLException {
        var sql = "SELECT seq, msg_key, key_order, payload, payload_type FROM " + ORDERED_TABLE
                + " WHERE queue_id = ? AND shard = ? AND visible_at <= now() ORDER BY seq LIMIT " + limit;
        try (var statement = prepareFreshlyPlanned(connection, sql)) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            return readOrderedRows(statement);
        }
    }

    /**
     * Acknowledge by sequence value rather than as a contiguous range.
     * <p>
     * A deliberate deviation from §4.3, which specifies a range delete. The ordered lane's
     * acknowledgements are inherently scattered — keys progress independently, so what has been
     * handled is not a contiguous run of {@code seq} — and inventing a second range-delete floor here
     * would repeat the message-loss bug §4.3 now warns about for a lane where the range would rarely
     * be contiguous anyway. Batched by {@code ANY}, so it is still one round trip.
     */
    public int acknowledgeOrdered(Connection connection, int shard, Collection<Long> seqs,
                                  String owner, long fence) throws SQLException {
        if (seqs.isEmpty()) {
            return 0;
        }
        // Fenced, exactly as the unordered lane is. Its absence here was the gap: the lane whose
        // purpose is ordering was the one lane a superseded owner could still delete from.
        try (var statement = prepareFreshlyPlanned(connection,
                "DELETE FROM " + ORDERED_TABLE + " o WHERE o.queue_id = ? AND o.shard = ? AND o.seq = ANY(?)"
                        + " AND EXISTS (SELECT 1 FROM " + LEASE_TABLE + " l"
                        + " WHERE l.queue_id = o.queue_id AND l.lane = 'ordered' AND l.shard = o.shard"
                        + " AND l.owner = ? AND l.fence = ?)")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setArray(3, connection.createArrayOf("bigint", seqs.toArray(Long[]::new)));
            statement.setString(4, owner);
            statement.setLong(5, fence);
            return statement.executeUpdate();
        }
    }

    /**
     * {@link #bumpAttemptsOnTakeover(Connection, int, int, int, String, long)} for the ordered lane. A key has at most one message in a handler, behind at
     * most {@code ackBatchSize} handled rows of the same key whose deletes had not been flushed, so a row the previous
     * owner could have been handling is among the first {@code ackBatchSize + 1} rows of its key, or a retry that
     * had come due.
     * <p>
     * <b>Only visible rows.</b> A row whose {@code visible_at} is still in the future was not being
     * delivered by anybody — it is either delayed or waiting out a retry backoff — so there is no
     * unrecorded attempt to account for. Leaving it alone is also what keeps {@code attempts > 0} on a
     * not-yet-visible row meaning "a retry pushed this out" (see {@link #orderedRetriesInBackoff}):
     * bumping a delayed row here would make it look like a retry to the next takeover, and block its key.
     * The position is counted among the visible rows only: a delayed row ahead of the one in a handler used to
     * take a place in the window and could push that one out of it, so a message that took the process down
     * every time was never charged.
     * <p>
     * <b>Not a held key.</b> A key whose earlier message is waiting out a retry backoff, or is dead-lettered, was
     * not being delivered at all - the previous owner held it, and the successor holds it too (see
     * {@link #orderedRetriesInBackoff}, {@link #orderedDeadLetterBlocks}). Charging the visible rows queued behind
     * it cost each of them an attempt per takeover, and enough takeovers dead-lettered them, never delivered.
     * <p>
     * <b>Fenced</b>, for the reason {@link #bumpAttemptsOnTakeover(Connection, int, int, int, String, long)} is: the charge lands only while {@code owner} still
     * holds the unit's lease under {@code fence}.
     *
     * @param owner the instance taking the unit over
     * @param fence the fence it holds the unit under
     * @return how many rows were charged: 0 also when {@code owner} no longer holds the lease under {@code fence} -
     *         {@link #stillOwns(String, int, String, long)} tells that apart from nothing to charge
     */
    public int bumpOrderedAttemptsOnTakeover(Connection connection, int shard, int ackBatchSize, String owner, long fence) throws SQLException {
        requireNonNull(owner, "No owner provided");
        var window = (int) Math.min(Integer.MAX_VALUE, (long) ackBatchSize + 1);
        try (var statement = connection.prepareStatement(
                "UPDATE " + ORDERED_TABLE + " o SET attempts = o.attempts + 1"
                        + " WHERE o.queue_id = ? AND o.shard = ? AND o.seq IN ("
                        + "   SELECT seq FROM ("
                        + "     SELECT v.seq, v.attempts,"
                        + "            row_number() OVER (PARTITION BY v.msg_key ORDER BY v.key_order) AS position_in_key"
                        + "     FROM " + ORDERED_TABLE + " v WHERE v.queue_id = ? AND v.shard = ? AND v.visible_at <= now()"
                        + orderedKeyNotHeldClause("v") + ") r"
                        + "   WHERE r.position_in_key <= ? OR r.attempts > 0)"
                        + ownedByClause("o"))) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setShort(3, queueId);
            statement.setInt(4, shard);
            statement.setInt(5, window);
            statement.setString(6, "ordered");
            statement.setString(7, owner);
            statement.setLong(8, fence);
            return statement.executeUpdate();
        }
    }

    /**
     * Charge one attempt to each of the rows {@code seqs} of {@code table}, either lane's: the messages still in a handler
     * of an owner that is about to release its unit without waiting for those handlers - on the ordered lane every key in a
     * handler of a unit released past {@code stuckHandlerTimeout} or on request, on the unordered lane each message in a
     * handler longer than {@code stuckHandlerTimeout}. The next owner finds the unit released and charges nothing, and a
     * handler that never returns records no attempt, so this is what lets a message whose handler hangs on every delivery
     * reach the redelivery limit. Unlike the takeover charges ({@link #bumpAttemptsOnTakeover(Connection, int, int, int, String, long)},
     * {@link #bumpOrderedAttemptsOnTakeover(Connection, int, int, String, long)}) it charges exactly the rows named: the
     * releasing owner knows which messages are in its handlers.
     * <p>
     * <b>Fenced</b>, as every owner write is: the charge lands only while {@code owner} still holds the unit's lease under
     * {@code fence}, which a release does not bump.
     *
     * @param table {@link ShardOwnedSchema#ORDERED_TABLE} or {@link ShardOwnedSchema#UNORDERED_TABLE}
     * @param seqs  the sequence values of the messages in a handler
     * @param owner the instance releasing the unit
     * @param fence the fence it holds the unit under
     * @return each charged row's sequence value with its attempt count after the charge, in sequence order; empty when
     *         {@code owner} no longer holds the lease under {@code fence}, or none of the rows is left -
     *         {@link #stillOwns(Connection, String, int, String, long)} tells the two apart
     */
    Map<Long, Integer> chargeRowsInHandler(Connection connection, String table, int shard, Collection<Long> seqs, String owner, long fence)
            throws SQLException {
        requireNonNull(seqs, "No seqs provided");
        requireNonNull(owner, "No owner provided");
        if (!ORDERED_TABLE.equals(table) && !UNORDERED_TABLE.equals(table)) {
            throw new IllegalArgumentException("Not a live lane's table: " + table);
        }
        if (seqs.isEmpty()) {
            return Map.of();
        }
        try (var statement = connection.prepareStatement(
                "UPDATE " + table + " o SET attempts = o.attempts + 1"
                        + " WHERE o.queue_id = ? AND o.shard = ? AND o.seq = ANY(?)"
                        + ownedByClause("o")
                        + " RETURNING o.seq, o.attempts")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setArray(3, connection.createArrayOf("bigint", seqs.toArray(Long[]::new)));
            statement.setString(4, laneOf(table));
            statement.setString(5, owner);
            statement.setLong(6, fence);
            var charged = new TreeMap<Long, Integer>();
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    charged.put(resultSet.getLong(1), resultSet.getInt(2));
                }
            }
            return charged;
        }
    }

    /**
     * The 0.60.0 form of the ordered lane's takeover charge, kept only so code compiled against that release still
     * links. It refuses every call and writes nothing, for the reasons {@link #bumpAttemptsOnTakeover(Connection, int)}
     * does: it charged every row of the unit, unfenced, and the owner, fence and window it would need cannot be supplied
     * on the caller's behalf.
     *
     * @throws UnsupportedOperationException always
     * @deprecated Use {@link #bumpOrderedAttemptsOnTakeover(Connection, int, int, String, long)}, which charges only the
     *             rows the previous owner could have had in flight, and only while {@code owner} holds the unit under
     *             {@code fence}.
     */
    @Deprecated(forRemoval = true, since = "0.60.1")
    public int bumpOrderedAttemptsOnTakeover(Connection connection, int shard) throws SQLException {
        throw new UnsupportedOperationException("bumpOrderedAttemptsOnTakeover(Connection, int) no longer charges anything: unfenced, it charged every row of the "
                                                        + "unit even after the caller's lease had moved on. Use bumpOrderedAttemptsOnTakeover(Connection, int, int, String, long)");
    }

    /**
     * What a requested redelivery leaves in an ordered row's {@code lease} column, which the ordered lane does not
     * otherwise use. A requested redelivery is not an attempt, so it leaves {@code attempts} alone - and with it the
     * only thing that told a row waiting out a retry from a delayed message. This tells it instead, so a successor
     * holds the key until the redelivery is due (see {@link #orderedRetriesInBackoff}). Only read together with
     * {@code visible_at > now()}; every write that pushes an ordered row's visibility out sets or clears it.
     */
    static final long REDELIVERY_REQUESTED = -1L;

    /**
     * Whether an ordered row that is not yet visible is waiting out a retry or a requested redelivery - rather than
     * delayed by its producer - which holds its key. {@code alias} is the row's table alias, or empty.
     */
    private static String orderedRetryPending(String alias) {
        var prefix = alias.isEmpty() ? "" : alias + ".";
        return "(" + prefix + "attempts > 0 OR " + prefix + "lease = " + REDELIVERY_REQUESTED + ")";
    }

    /**
     * Excludes an ordered row aliased {@code alias} whose key is held at an earlier {@code key_order}: by a row
     * waiting out a retry or a requested redelivery, or by a dead letter. Nobody delivers such a row, so a
     * takeover must neither charge it nor dead-letter it as exhausted.
     */
    private static String orderedKeyNotHeldClause(String alias) {
        return " AND NOT EXISTS (SELECT 1 FROM " + ORDERED_TABLE + " b"
                + "  WHERE b.queue_id = " + alias + ".queue_id AND b.shard = " + alias + ".shard"
                + "    AND b.msg_key = " + alias + ".msg_key AND b.key_order < " + alias + ".key_order"
                + "    AND b.visible_at > now() AND " + orderedRetryPending("b") + ")"
                + " AND NOT EXISTS (SELECT 1 FROM " + DLQ_TABLE + " d"
                + "  WHERE d.queue_id = " + alias + ".queue_id AND d.shard = " + alias + ".shard"
                + "    AND d.source_lane = 'ordered' AND d.msg_key = " + alias + ".msg_key"
                + "    AND d.key_order < " + alias + ".key_order)";
    }

    /**
     * An ordered row a retry has pushed into the future, and how long until it is visible again.
     *
     * @param row          the message, with its payload, ready to be re-dispatched when due
     * @param delayMillis  the remaining backoff, measured by the server as an interval
     */
    public record OrderedRetryInBackoff(OrderedRow row, long delayMillis) {
    }

    /**
     * The ordered rows of this shard that are waiting out a retry backoff, read by a new owner on
     * takeover (N-16).
     * <p>
     * The owner that scheduled a retry keeps the message's key blocked in memory until the retry is
     * due, so a later {@code key_order} cannot overtake the one that failed. A successor has none of
     * that memory, and every other read it makes filters on {@code visible_at <= now()} — so without
     * this it delivered the key's next message while the failed one was still in its backoff, after
     * any rebalance, graceful stop or crash.
     * <p>
     * A retry is told apart from a delayed message by {@code attempts > 0}: {@link #scheduleRetry}
     * always writes a positive count, an enqueue writes 0, and {@link #bumpOrderedAttemptsOnTakeover(Connection, int, int, String, long)}
     * no longer touches a row that is not yet visible. A requested redelivery, which is not counted, is
     * told apart by {@link #REDELIVERY_REQUESTED} in the row's otherwise unused {@code lease} column. A delayed ordered message therefore still does
     * not block its key, exactly as before. A row an older version bumped while it was delayed reads
     * as a retry and holds its key until it is visible — the conservative direction.
     * <p>
     * The remaining backoff is the server's interval, never {@code visible_at} compared with a client
     * clock. On the {@code *_visible} index; paid once per takeover.
     */
    public List<OrderedRetryInBackoff> orderedRetriesInBackoff(Connection connection, int shard) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT seq, msg_key, key_order, payload, payload_type,"
                        + " CEIL(EXTRACT(EPOCH FROM (visible_at - now())) * 1000)::bigint"
                        + " FROM " + ORDERED_TABLE
                        + " WHERE queue_id = ? AND shard = ? AND visible_at > now() AND " + orderedRetryPending("")
                        + " ORDER BY msg_key, key_order")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                var retries = new ArrayList<OrderedRetryInBackoff>();
                while (resultSet.next()) {
                    retries.add(new OrderedRetryInBackoff(new OrderedRow(resultSet.getLong(1),
                                                                         resultSet.getString(2),
                                                                         resultSet.getLong(3),
                                                                         resultSet.getBytes(4),
                                                                         resultSet.getInt(5)),
                                                          Math.max(0L, resultSet.getLong(6))));
                }
                return retries;
            }
        }
    }

    /**
     * Whether this key already has anything waiting on the ordered lane.
     * <p>
     * A prefix seek on the ordered table's primary key {@code (queue_id, shard, msg_key, key_order)},
     * so it costs an index lookup rather than a scan. Not on the delivery path: the caller is a
     * producer deciding whether it may handle an event inline or must queue it behind what is already
     * there, which happens once per event on the producing thread.
     */
    public boolean hasOrderedMessagesForKey(int shard, String key) throws SQLException {
        try (var connection = open()) {
            return hasOrderedMessagesForKey(connection, shard, key);
        }
    }

    /**
     * As {@link #hasOrderedMessagesForKey(int, String)}, on the caller's connection - the one its transaction holds, so
     * asking from inside that transaction does not take a second connection from the pool while the first sits idle.
     */
    public boolean hasOrderedMessagesForKey(Connection connection, int shard, String key) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT 1 FROM " + ORDERED_TABLE
                        + " WHERE queue_id = ? AND shard = ? AND msg_key = ? LIMIT 1")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setString(3, key);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    /**
     * Which of the keys already have anything waiting on the ordered lane, in one statement on the caller's connection:
     * the prefix seek of {@link #hasOrderedMessagesForKey(Connection, int, String)}, once per {@code (shard, key)} pair,
     * under {@code EXISTS}.
     *
     * @param shards the ordered unit of each key, index for index
     * @param keys   the keys
     */
    public Set<String> keysWithOrderedMessages(Connection connection, int[] shards, String[] keys) throws SQLException {
        requireTrue(shards.length == keys.length, "shards and keys must pair up");
        var queued = new HashSet<String>();
        if (keys.length == 0) {
            return queued;
        }
        try (var statement = connection.prepareStatement(
                "SELECT k.msg_key FROM unnest(?::int[], ?::text[]) AS k(shard, msg_key)"
                        + " WHERE EXISTS (SELECT 1 FROM " + ORDERED_TABLE + " o"
                        + "               WHERE o.queue_id = ? AND o.shard = k.shard AND o.msg_key = k.msg_key)")) {
            statement.setArray(1, connection.createArrayOf("int4", Arrays.stream(shards).boxed().toArray()));
            statement.setArray(2, connection.createArrayOf("text", keys));
            statement.setShort(3, queueId);
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    queued.add(resultSet.getString(1));
                }
            }
        }
        return queued;
    }

    public long countOrderedRemaining(int shard) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM " + ORDERED_TABLE + " WHERE queue_id = ? AND shard = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }

    private static List<OrderedRow> readOrderedRows(PreparedStatement statement) throws SQLException {
        try (var resultSet = statement.executeQuery()) {
            var rows = new ArrayList<OrderedRow>();
            while (resultSet.next()) {
                rows.add(new OrderedRow(resultSet.getLong(1),
                                        resultSet.getString(2),
                                        resultSet.getLong(3),
                                        resultSet.getBytes(4),
                                        resultSet.getInt(5)));
            }
            return rows;
        }
    }


    // ---------------- failure path (§4.6) ----------------

    /**
     * Record a retry: bump the attempt count and push the message's visibility out by the backoff.
     * <p>
     * Not a HOT update, though it was once described as one: {@code visible_at} is indexed (the {@code _visible}
     * index the head sweep and delayed messages need), and PostgreSQL only updates a row in place when no indexed
     * column changes. So a retry also writes an index entry. That is acceptable on a path that only failures take.
     * <p>
     * This write is durability backup, not the retry mechanism. The owner keeps the message in an
     * in-memory timer wheel and re-dispatches from there without reading it back; the row exists so
     * that a crash does not lose the backoff.
     * <p>
     * The row's {@code last_error} is left as it is; the owners' and the pull sessions' retries go through the
     * overloads that take the error and store it.
     */
    public void scheduleRetry(Connection connection, String table, int shard, long seq, int attempts, long delayMillis) throws SQLException {
        scheduleRetry(connection, table, shard, seq, attempts, delayMillis, null, null, 0L, null);
    }

    /**
     * {@link #scheduleRetry(Connection, String, int, long, int, long)}, fenced the way acknowledgements are: the
     * row is only touched while {@code owner} still holds the shard's lease under {@code fence}. An owner that
     * has lost its lease must not push out the visibility of, or overwrite the attempt count on, a row its
     * successor may be delivering.
     *
     * @return false, with nothing changed, when the owner no longer holds the lease or the row is gone -
     *         {@link #stillOwns(String, int, String, long)} tells the two apart
     */
    public boolean scheduleRetryIfOwned(Connection connection, String table, int shard, long seq, int attempts, long delayMillis,
                                        String owner, long fence) throws SQLException {
        requireNonNull(owner, "No owner provided");
        return scheduleRetry(connection, table, shard, seq, attempts, delayMillis, laneOf(table), owner, fence, null);
    }

    /**
     * {@link #scheduleRetryIfOwned(Connection, String, int, long, int, long, String, long)}, also storing the failure as
     * the row's {@code last_error}, so an operator reading a message that keeps failing sees why before it is
     * dead-lettered, and a takeover that later dead-letters it keeps that error (see {@link #EXHAUSTED_BY_TAKEOVERS}).
     *
     * @param error the failure as {@link DeliveryErrorText} renders it
     */
    public boolean scheduleRetryIfOwned(Connection connection, String table, int shard, long seq, int attempts, long delayMillis,
                                        String owner, long fence, String error) throws SQLException {
        requireNonNull(owner, "No owner provided");
        requireNonNull(error, "No error provided");
        return scheduleRetry(connection, table, shard, seq, attempts, delayMillis, laneOf(table), owner, fence, error);
    }

    /**
     * {@link #scheduleRetryIfOwned}, counting the attempt on the stored count ({@code attempts + 1}) rather than
     * writing one the caller tracked. For a pull session, which keeps no count in memory - it may be gone before
     * the retry is due - so the row is the only count there is.
     */
    public boolean countAndScheduleRetryIfOwned(Connection connection, String table, int shard, long seq, long delayMillis,
                                                String owner, long fence) throws SQLException {
        requireNonNull(owner, "No owner provided");
        return scheduleRetry(connection, table, shard, seq, null, delayMillis, laneOf(table), owner, fence, null);
    }

    /**
     * {@link #countAndScheduleRetryIfOwned(Connection, String, int, long, long, String, long)}, also storing the failure as
     * the row's {@code last_error}.
     *
     * @param error the failure as {@link DeliveryErrorText} renders it; null leaves the stored one as it is
     */
    public boolean countAndScheduleRetryIfOwned(Connection connection, String table, int shard, long seq, long delayMillis,
                                                String owner, long fence, String error) throws SQLException {
        requireNonNull(owner, "No owner provided");
        return scheduleRetry(connection, table, shard, seq, null, delayMillis, laneOf(table), owner, fence, error);
    }

    /**
     * Schedule a redelivery the handler asked for ({@code RedeliveryRequested}), fenced as
     * {@link #scheduleRetryIfOwned}. Only the visibility moves: a requested redelivery is not an attempt, so the
     * count is left as it is. The redelivery policy's budget is for failures, and a takeover's charge (see
     * {@link #exhaustedAfterTakeover}) is for deliveries that never finished - a handler that asked to wait did
     * finish. An ordered row is marked with {@link #REDELIVERY_REQUESTED}, so a successor still holds its key.
     *
     * @return false, with nothing changed, when the owner no longer holds the lease or the row is gone
     */
    public boolean scheduleRequestedRedeliveryIfOwned(Connection connection, String table, int shard, long seq, long delayMillis,
                                                      String owner, long fence) throws SQLException {
        requireNonNull(owner, "No owner provided");
        try (var statement = connection.prepareStatement(
                "UPDATE " + table + " u SET visible_at = now() + make_interval(secs => ? / 1000.0)"
                        + (ORDERED_TABLE.equals(table) ? ", lease = " + REDELIVERY_REQUESTED : "")
                        + " WHERE u.queue_id = ? AND u.shard = ? AND u.seq = ?"
                        + ownedByClause("u"))) {
            statement.setLong(1, delayMillis);
            statement.setShort(2, queueId);
            statement.setInt(3, shard);
            statement.setLong(4, seq);
            statement.setString(5, laneOf(table));
            statement.setString(6, owner);
            statement.setLong(7, fence);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * @param attempts the count to write, or null to count this attempt on the stored one
     * @param error    the failure to store as {@code last_error}, or null to leave the stored one as it is. Only named in
     *                 the statement when given, so a caller that stores none does not need the column
     */
    private boolean scheduleRetry(Connection connection, String table, int shard, long seq, Integer attempts, long delayMillis,
                                  String lane, String owner, long fence, String error) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE " + table + " u SET attempts = " + (attempts != null ? "?" : "u.attempts + 1")
                        + ", visible_at = now() + make_interval(secs => ? / 1000.0)"
                        + (error != null ? ", last_error = ?" : "")
                        // A failure, not a requested redelivery: clear the mark (see REDELIVERY_REQUESTED)
                        + (ORDERED_TABLE.equals(table) ? ", lease = NULL" : "")
                        + " WHERE u.queue_id = ? AND u.shard = ? AND u.seq = ?"
                        + (owner != null ? ownedByClause("u") : ""))) {
            var index = 1;
            if (attempts != null) {
                statement.setInt(index++, attempts);
            }
            statement.setLong(index++, delayMillis);
            if (error != null) {
                statement.setString(index++, error);
            }
            statement.setShort(index++, queueId);
            statement.setInt(index++, shard);
            statement.setLong(index++, seq);
            if (owner != null) {
                statement.setString(index++, lane);
                statement.setString(index++, owner);
                statement.setLong(index, fence);
            }
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * Move a message to the dead letter lane and remove it from the live one, atomically.
     * <p>
     * Both statements share a transaction because the alternative failure modes are both bad: a
     * message in neither lane is lost, and a message in both is delivered again after being parked.
     *
     * @return false, with nothing changed, when the message was no longer in its lane. The move used to
     *         succeed silently in that case, which let a caller report a dead letter that did not exist
     */
    public boolean moveToDeadLetter(Connection connection, String table, String lane, int shard, long seq, String error) throws SQLException {
        return moveToDeadLetter(connection, table, lane, shard, seq, error, null, 0L, false).moved();
    }

    /**
     * {@link #moveToDeadLetter(Connection, String, String, int, long, String)}, fenced the way acknowledgements
     * are: nothing moves unless {@code owner} still holds the shard's lease under {@code fence}, so an owner that
     * has lost its lease cannot park a message its successor may be delivering.
     *
     * @return false, with nothing changed, when the owner no longer holds the lease or the row is gone -
     *         {@link #stillOwns(String, int, String, long)} tells the two apart
     */
    public boolean moveToDeadLetterIfOwned(Connection connection, String table, String lane, int shard, long seq, String error,
                                           String owner, long fence) throws SQLException {
        requireNonNull(owner, "No owner provided");
        return moveToDeadLetter(connection, table, lane, shard, seq, error, owner, fence, false).moved();
    }

    /**
     * The takeover exhaustion pass's {@link #moveToDeadLetterIfOwned}: the dead letter's {@code last_error} is the error
     * the row stored at its latest recorded failure - an owner's retry or a pull session's {@code fail} - and
     * {@link #EXHAUSTED_BY_TAKEOVERS} only when the row stored none (no failure recorded, or recorded by a release
     * before 0.61.1, which kept no error on a live row).
     *
     * @return the {@code last_error} the dead letter was stored with - what the owners hand to
     *         {@code QueueObserver.deadLettered} as the cause's message, so the observer is told what the dead-letter
     *         table holds - or null, with nothing changed, when the owner no longer holds the lease or the row is gone
     */
    public String moveExhaustedByTakeoversToDeadLetterIfOwned(Connection connection, String table, String lane, int shard, long seq,
                                                              String owner, long fence) throws SQLException {
        requireNonNull(owner, "No owner provided");
        var move = moveToDeadLetter(connection, table, lane, shard, seq, EXHAUSTED_BY_TAKEOVERS, owner, fence, true);
        return move.moved() ? move.storedError() : null;
    }

    /**
     * @param moved       whether the row was moved
     * @param storedError the {@code last_error} the dead letter was stored with; meaningless when nothing was moved
     */
    private record DeadLetterMoveResult(boolean moved, String storedError) {
        private static final DeadLetterMoveResult NOT_MOVED = new DeadLetterMoveResult(false, null);
    }

    /**
     * @param keepStoredError true: the row's own {@code last_error} wins, {@code error} is the fallback when it has none
     */
    private DeadLetterMoveResult moveToDeadLetter(Connection connection, String table, String lane, int shard, long seq, String error,
                                     String owner, long fence, boolean keepStoredError) throws SQLException {
        var autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            String storedError;
            var keyColumns = ORDERED_TABLE.equals(table) ? "msg_key, key_order" : "NULL, NULL";
            try (var insert = connection.prepareStatement(
                    "INSERT INTO " + DLQ_TABLE + " (queue_id, shard, source_lane, msg_key, key_order, seq,"
                            + " payload, payload_type, attempts, last_error)"
                            + " SELECT queue_id, shard, ?, " + keyColumns + ", seq, payload, payload_type, attempts, "
                            + (keepStoredError ? "COALESCE(m.last_error, ?)" : "?")
                            + " FROM " + table + " m WHERE m.queue_id = ? AND m.shard = ? AND m.seq = ?"
                            + (owner != null ? ownedByClause("m") : "")
                            // Only the takeover pass needs to read back what was stored (the row's own error may win);
                            // every other move stores exactly the error it was given
                            + (keepStoredError ? " RETURNING last_error" : ""))) {
                insert.setString(1, lane);
                insert.setString(2, error);
                insert.setShort(3, queueId);
                insert.setInt(4, shard);
                insert.setLong(5, seq);
                if (owner != null) {
                    insert.setString(6, lane);
                    insert.setString(7, owner);
                    insert.setLong(8, fence);
                }
                if (keepStoredError) {
                    try (var inserted = insert.executeQuery()) {
                        if (!inserted.next()) {
                            connection.rollback();
                            return DeadLetterMoveResult.NOT_MOVED;
                        }
                        storedError = inserted.getString(1);
                    }
                } else {
                    if (insert.executeUpdate() == 0) {
                        connection.rollback();
                        return DeadLetterMoveResult.NOT_MOVED;
                    }
                    storedError = error;
                }
            }
            try (var delete = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE queue_id = ? AND shard = ? AND seq = ?")) {
                delete.setShort(1, queueId);
                delete.setInt(2, shard);
                delete.setLong(3, seq);
                delete.executeUpdate();
            }
            connection.commit();
            return new DeadLetterMoveResult(true, storedError);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    /**
     * Whether the dead-letter table holds the message of {@code seq} from {@code lane} on {@code shard} with
     * {@code attempts} as its attempt count and {@code error} as its last error - a dead letter is addressed by
     * {@code (shard, seq, source_lane)}, never {@code (shard, seq)} alone. Asked when a dead-letter move that threw is made
     * again and moves nothing: the {@code COMMIT} of the attempt that threw may have gone through on the server after the
     * driver stopped waiting for its reply, in which case the row is in this table, not gone. Unfenced: it writes nothing,
     * and the dead-letter table records no owner or fence, so the attempt count - copied unchanged by
     * {@link #moveToDeadLetter} - is what tells the asking owner's move, made at the count its charge committed, from a
     * dead letter a later owner made of the same message with the same error after charging it again - unless an
     * operator's {@link #retryMessage}, which resets the attempt count to 0, ran on the message in between. Then this can
     * match a later owner's dead letter, or miss the asking owner's own.
     */
    boolean isDeadLetteredWith(Connection connection, String lane, int shard, long seq, int attempts, String error) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT 1 FROM " + DLQ_TABLE + " WHERE queue_id = ? AND shard = ? AND seq = ? AND source_lane = ? AND attempts = ? AND last_error = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            statement.setString(4, lane);
            statement.setInt(5, attempts);
            statement.setString(6, error);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    /**
     * The ordered keys this shard has a dead letter for, and the lowest {@code key_order} it was
     * recorded at.
     * <p>
     * This is where "a key never advances past a dead letter" is <em>derived</em> from, rather than
     * remembered. An owner that kept the block only in memory would lose it on every rebalance and
     * every restart, and the key would silently resume delivering past the message nobody handled —
     * the failure this rule exists to prevent, reintroduced by the mechanism meant to enforce it.
     * <p>
     * The dead-letter row already carries what is needed: {@link #moveToDeadLetter} copies
     * {@code msg_key} and {@code key_order} for anything coming from the ordered lane. So the state is
     * one grouped read on the {@code (queue_id, shard)} index, paid at takeover and then only while a
     * block actually exists.
     */
    public Map<String, Long> orderedDeadLetterBlocks(Connection connection, int shard) throws SQLException {
        var blocks = new HashMap<String, Long>();
        try (var statement = connection.prepareStatement(
                "SELECT msg_key, min(key_order) FROM " + DLQ_TABLE
                        + " WHERE queue_id = ? AND shard = ? AND source_lane = 'ordered' AND msg_key IS NOT NULL"
                        + " GROUP BY msg_key")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    blocks.put(resultSet.getString(1), resultSet.getLong(2));
                }
            }
        }
        return blocks;
    }

    /**
     * Move messages that are behind a dead letter on their key into the dead-letter table, unhandled.
     * <p>
     * One statement for the batch, and the reason it is a batch at all is that this runs on a
     * degraded key: while the block stands, everything that arrives for that key comes through here.
     * Doing it per row would be a transaction per message on a path that only ever sees a backlog.
     * <p>
     * The rows land with {@code blocked_by_key_order} set to the {@code key_order} of the dead letter
     * holding their key — a real column, because it is the discriminator between the two kinds of row
     * this table now holds, and an operator who cannot tell a message that failed from one that never
     * ran cannot tell a broken handler from a broken key. The error text says the same thing in
     * words, for whoever is reading the table rather than the record.
     * <p>
     * The blocking order is looked up per row inside the insert rather than passed in, so the value on
     * the row is the table's own answer at the moment of the write. It is the lowest {@code key_order}
     * for that key that is dead-lettered <em>and not itself blocked</em> — the message that actually
     * has to be dealt with, not the one immediately in front — or, once an operator has deleted that
     * one, the lowest dead letter left for the key.
     * <p>
     * Not fenced, unlike the other writes an owner makes on its lanes. What it moves is decided by the
     * table, not by the caller's view of it: the {@code EXISTS} takes a row only while a dead letter sits
     * below it on the same key, and {@code blocked_by_key_order} is read in the same statement, so any
     * owner of the shard — this one or a successor — would move the same rows the same way, and a fence
     * would decide only which of them writes. It does not rest on the row being idle: an owner re-reads
     * its dead-letter blocks only while it holds one or is asked to, so after an operator dead-letters an
     * ordered row by hand, an owner holding no block can be delivering a row behind it until it learns of
     * the block. A new owner write whose effect depends on the caller's own state rather than on the
     * table's is fenced like {@link #moveToDeadLetterIfOwned}.
     *
     * @return the sequence values actually moved; a row whose key no longer has a dead letter below it
     *         stays in its lane and is left out
     */
    public Set<Long> poisonOrderedBehindDeadLetter(Connection connection, int shard, Collection<Long> seqs,
                                                   String error) throws SQLException {
        if (seqs.isEmpty()) {
            return Set.of();
        }
        // One statement, and only rows the TABLE says are blocked. The owner decides which rows to move
        // from its in-memory blocks, which it re-reads only on the sweep cadence; a dead letter an
        // operator deleted in the meantime still looks like a block there. Moving on that stale answer
        // dead-lettered the key's next message with no dead letter left to block it - so it became the
        // new block, and deleting a dead letter put the key straight back behind another one. The
        // EXISTS asks the table instead, and the caller hands back whatever was not moved.
        try (var statement = connection.prepareStatement(
                "WITH moved AS ("
                        + " DELETE FROM " + ORDERED_TABLE + " o"
                        + "  WHERE o.queue_id = ? AND o.shard = ? AND o.seq = ANY(?)"
                        // ANY dead letter below it, the same rule the owner blocks by
                        // (orderedDeadLetterBlocks). Counting only one that had itself failed disagreed
                        // with the owner once that one was deleted and rows parked behind it remained:
                        // the owner kept handing the row over and this kept refusing it, every pass.
                        + "    AND EXISTS (SELECT 1 FROM " + DLQ_TABLE + " d"
                        + "                 WHERE d.queue_id = o.queue_id AND d.shard = o.shard"
                        + "                   AND d.source_lane = 'ordered' AND d.msg_key = o.msg_key"
                        + "                   AND d.key_order < o.key_order)"
                        + "  RETURNING o.queue_id, o.shard, o.msg_key, o.key_order, o.seq, o.payload, o.payload_type, o.attempts)"
                        + " INSERT INTO " + DLQ_TABLE + " (queue_id, shard, source_lane, msg_key, key_order, seq,"
                        + " payload, payload_type, attempts, last_error, blocked_by_key_order)"
                        + " SELECT m.queue_id, m.shard, 'ordered', m.msg_key, m.key_order, m.seq, m.payload, m.payload_type,"
                        + "        m.attempts, ?,"
                        // The message that has to be dealt with: the lowest one that failed, or, once
                        // that has been deleted, the lowest dead letter still holding the key.
                        + "        COALESCE((SELECT min(d.key_order) FROM " + DLQ_TABLE + " d"
                        + "                   WHERE d.queue_id = m.queue_id AND d.shard = m.shard"
                        + "                     AND d.source_lane = 'ordered' AND d.msg_key = m.msg_key"
                        + "                     AND d.blocked_by_key_order IS NULL),"
                        + "                 (SELECT min(d.key_order) FROM " + DLQ_TABLE + " d"
                        + "                   WHERE d.queue_id = m.queue_id AND d.shard = m.shard"
                        + "                     AND d.source_lane = 'ordered' AND d.msg_key = m.msg_key))"
                        + "   FROM moved m"
                        + " RETURNING seq")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setArray(3, connection.createArrayOf("bigint", seqs.toArray(Long[]::new)));
            statement.setString(4, error);
            var moved = new HashSet<Long>();
            try (var resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    moved.add(resultSet.getLong(1));
                }
            }
            return moved;
        }
    }


    /**
     * What the dead-letter table holds for this queue right now, in one read.
     *
     * @param total       every dead letter
     * @param parked      of those, the ones parked unhandled behind another dead letter on their key
     * @param blockedKeys ordered keys with at least one dead letter, which is what stops a key
     */
    public record DeadLetterSummary(long total, long parked, long blockedKeys) {
    }

    public DeadLetterSummary deadLetterSummary() throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(*),"
                             + "       count(*) FILTER (WHERE blocked_by_key_order IS NOT NULL),"
                             + "       count(DISTINCT msg_key) FILTER (WHERE source_lane = 'ordered')"
                             + "  FROM " + DLQ_TABLE + " WHERE queue_id = ?")) {
            statement.setShort(1, queueId);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return new DeadLetterSummary(resultSet.getLong(1), resultSet.getLong(2), resultSet.getLong(3));
            }
        }
    }

    public long countDeadLetters() throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT count(*) FROM " + DLQ_TABLE + " WHERE queue_id = ?")) {
            statement.setShort(1, queueId);
            try (var resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }

    public List<DeadLetter> deadLetters() throws SQLException {
        return deadLetters(0, Integer.MAX_VALUE);
    }

    /**
     * @param blockedByKeyOrder the {@code key_order} of the dead letter that stopped this message's
     *                          key, or null when this message was itself tried and failed. It is the
     *                          discriminator between the two kinds of row — {@code attempts} is not,
     *                          since a takeover bumps it on rows that were never delivered.
     */
    public record DeadLetter(String lane, String key, int shard, long seq, byte[] payload, int attempts, String error,
                             int payloadType, Long blockedByKeyOrder, long keyOrder) {
    }

    public List<DeadLetter> deadLetters(int offset, int limit) throws SQLException {
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT source_lane, msg_key, seq, payload, attempts, last_error, shard, payload_type,"
                             + " blocked_by_key_order, COALESCE(key_order, 0) FROM " + DLQ_TABLE
                             + " WHERE queue_id = ? ORDER BY id OFFSET ? LIMIT ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, offset);
            statement.setInt(3, limit);
            try (var resultSet = statement.executeQuery()) {
                var rows = new ArrayList<DeadLetter>();
                while (resultSet.next()) {
                    // Read AND tested before anything else touches the result set: wasNull() reports
                    // on the most recent get, so asking it inside the constructor call would answer
                    // for payload_type — which is never null, so every row would come back as
                    // blocked and every dead letter would claim it had never been delivered.
                    var blockedBy         = resultSet.getLong(9);
                    var blockedByKeyOrder = resultSet.wasNull() ? null : blockedBy;
                    rows.add(new DeadLetter(resultSet.getString(1), resultSet.getString(2), resultSet.getInt(7),
                                            resultSet.getLong(3), resultSet.getBytes(4), resultSet.getInt(5),
                                            resultSet.getString(6), resultSet.getInt(8),
                                            blockedByKeyOrder, resultSet.getLong(10)));
                }
                return rows;
            }
        }
    }

    /**
     * Read one message by its id.
     * <p>
     * A primary-key point lookup: {@code MessageId} is {@code (lane, shard, seq)} and the primary key
     * is {@code (queue_id, shard, seq)}. It needs no claim flag, touches no index the fast path uses,
     * and costs delivery nothing — the SPI's own justification for omitting by-id operations
     * conflated addressing a row with knowing whether someone is working on it.
     */
    public Optional<StoredMessage> findMessage(int shard, long seq, boolean ordered) throws SQLException {
        var table = ordered ? ORDERED_TABLE : UNORDERED_TABLE;
        var key      = ordered ? "msg_key" : "NULL::text";
        var keyOrder = ordered ? "key_order" : "0::bigint";
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT " + key + ", payload, payload_type, attempts, enqueued_at, visible_at, " + keyOrder
                             + " FROM " + table + " WHERE queue_id = ? AND shard = ? AND seq = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            try (var resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                return Optional.of(new StoredMessage(resultSet.getString(1),
                                                     resultSet.getBytes(2),
                                                     resultSet.getInt(3),
                                                     resultSet.getInt(4),
                                                     resultSet.getTimestamp(5).toInstant(),
                                                     resultSet.getTimestamp(6).toInstant(),
                                                     resultSet.getLong(7)));
            }
        }
    }

    /**
     * A page of the live messages in this queue, across <b>both</b> lanes, for an operator browsing
     * it. Not a delivery path — delivery reads per shard from a cursor and never sorts.
     * <p>
     * <b>Ordered by {@code (lane, shard, seq)} — which is the message id — ascending or descending.</b>
     * That is not arrival order and does not claim to be.
     * There is no global arrival order to report: each shard has its own sequence, messages commit
     * independently, and the engine's whole design is that no reader needs a total order. What this
     * ordering is instead is <em>stable</em>, which is the property paging actually requires — the
     * same row is never returned on two pages and never skipped between them. Sorting by
     * {@code enqueued_at} would read as arrival order while being neither stable nor true, since the
     * timestamp is the server's at insert and two rows can share it.
     * <p>
     * <b>Cost is an operator's, not a message's.</b> A deep offset sorts both lane tables for this
     * queue. That is the same trade the by-id operations make and the reason they were allowed: this
     * is paid once per administrator looking at a page, not once per delivered message.
     */
    public List<ListedMessage> listMessages(int offset, int limit, boolean ascending) throws SQLException {
        var sql = "SELECT lane, shard, seq, msg_key, payload, payload_type, attempts, enqueued_at, visible_at, key_order FROM ("
                + "   SELECT 'unordered' AS lane, shard, seq, NULL::text AS msg_key, payload, payload_type,"
                + "          attempts, enqueued_at, visible_at, 0::bigint AS key_order"
                + "     FROM " + UNORDERED_TABLE + " WHERE queue_id = ?"
                + "   UNION ALL"
                + "   SELECT 'ordered', shard, seq, msg_key, payload, payload_type,"
                + "          attempts, enqueued_at, visible_at, key_order"
                + "     FROM " + ORDERED_TABLE + " WHERE queue_id = ?"
                + " ) lanes ORDER BY lane " + (ascending ? "ASC" : "DESC")
                + ", shard " + (ascending ? "ASC" : "DESC")
                + ", seq " + (ascending ? "ASC" : "DESC")
                + " LIMIT ? OFFSET ?";
        try (var connection = open();
             var statement = connection.prepareStatement(sql)) {
            statement.setShort(1, queueId);
            statement.setShort(2, queueId);
            statement.setInt(3, limit);
            statement.setInt(4, offset);
            try (var resultSet = statement.executeQuery()) {
                var messages = new ArrayList<ListedMessage>();
                while (resultSet.next()) {
                    messages.add(new ListedMessage(resultSet.getString(1),
                                                   resultSet.getInt(2),
                                                   resultSet.getLong(3),
                                                   new StoredMessage(resultSet.getString(4),
                                                                     resultSet.getBytes(5),
                                                                     resultSet.getInt(6),
                                                                     resultSet.getInt(7),
                                                                     resultSet.getTimestamp(8).toInstant(),
                                                                     resultSet.getTimestamp(9).toInstant(),
                                                                     resultSet.getLong(10))));
                }
                return messages;
            }
        }
    }

    /**
     * A row from {@link #listMessages(int, int, boolean)} — its identity, and the message itself.
     */
    public record ListedMessage(String lane, int shard, long seq, StoredMessage message) {
    }

    public record StoredMessage(String key, byte[] payload, int payloadType, int attempts,
                                java.time.Instant enqueuedAt, java.time.Instant visibleAt, long keyOrder) {
    }

    /**
     * The error of one live message's latest recorded failure - its {@code last_error}, written by the owners' retry and
     * a pull session's {@code fail}, rendered by {@link DeliveryErrorText}. A primary-key point lookup like
     * {@link #findMessage}, for a by-id admin read; never on the delivery path.
     *
     * @return the stored error, or empty when the message is not in its lane or has no recorded failure
     */
    public Optional<String> findLastError(int shard, long seq, boolean ordered) throws SQLException {
        var table = ordered ? ORDERED_TABLE : UNORDERED_TABLE;
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "SELECT last_error FROM " + table + " WHERE queue_id = ? AND shard = ? AND seq = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            try (var resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.ofNullable(resultSet.getString(1)) : Optional.empty();
            }
        }
    }

    /**
     * Remove one message by id. Returns false if it was already gone.
     */
    public boolean deleteMessage(int shard, long seq, boolean ordered) throws SQLException {
        try (var connection = open()) {
            return deleteMessage(connection, shard, seq, ordered);
        }
    }

    /**
     * As {@link #deleteMessage(int, long, boolean)}, on the caller's connection and transaction, which is neither committed
     * nor rolled back here.
     */
    public boolean deleteMessage(Connection connection, int shard, long seq, boolean ordered) throws SQLException {
        var table = ordered ? ORDERED_TABLE : UNORDERED_TABLE;
        try (var statement = connection.prepareStatement(
                "DELETE FROM " + table + " WHERE queue_id = ? AND shard = ? AND seq = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * Remove one dead letter without delivering it.
     * <p>
     * Addressed by lane as well as {@code (shard, seq)}, for the reason {@link #resurrect} is. Removing
     * the dead letter that holds an ordered key releases the key: the owner derives its blocks from
     * this table, and re-reads them on its sweep cadence.
     *
     * @return false if there was no such dead letter
     */
    public boolean deleteDeadLetter(int shard, long seq, boolean ordered) throws SQLException {
        try (var connection = open()) {
            return deleteDeadLetter(connection, shard, seq, ordered);
        }
    }

    /**
     * As {@link #deleteDeadLetter(int, long, boolean)}, on the caller's connection and transaction, which is neither
     * committed nor rolled back here.
     */
    public boolean deleteDeadLetter(Connection connection, int shard, long seq, boolean ordered) throws SQLException {
        try (var statement = connection.prepareStatement(
                "DELETE FROM " + DLQ_TABLE + " WHERE queue_id = ? AND shard = ? AND seq = ? AND source_lane = ?")) {
            statement.setShort(1, queueId);
            statement.setInt(2, shard);
            statement.setLong(3, seq);
            statement.setString(4, ordered ? "ordered" : "unordered");
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * Put every dead letter of one ordered key back, in one transaction.
     * <p>
     * A key that stops behind a dead letter accumulates them: the message that failed, and then every
     * message that arrived for the key afterwards. Recovering that one row at a time works — the block
     * simply lifts to the next parked value and the key stalls again — but it is O(N) and has to be
     * walked in ascending {@code key_order}, because putting a higher one back first parks it straight
     * away again. This does the whole key at once, which is what an operator actually means.
     * <p>
     * <b>One transaction is what makes the order come out right.</b> The rows become visible together,
     * so the owner's next read holds all of them before it dispatches anything, and its per-key
     * {@code TreeMap} hands them over in {@code key_order} regardless of the sequence values they were
     * given. The insert is ordered by {@code key_order} anyway, so the fresh sequence values ascend
     * with it and a batch larger than {@code readBatchSize} still arrives lowest-first.
     * <p>
     * Attempts are reset, as for a single resurrect: this is a human deciding the messages deserve a
     * fresh policy. If the handler is still broken, the first one fails its way back to the
     * dead-letter table and the block re-forms behind it.
     *
     * @return how many messages were put back
     */
    public int resurrectKey(int shard, String key) throws SQLException {
        requireNonNull(key, "No key provided");
        var sequence = ShardOwnedSchema.orderedSequenceName(queueId);
        try (var connection = open()) {
            var autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                assignTransactionIdBeforeAllocating(connection);
                int restored;
                try (var insert = connection.prepareStatement(
                        "INSERT INTO " + ORDERED_TABLE
                                + " (queue_id, shard, msg_key, key_order, seq, payload, payload_type, attempts)"
                                + " SELECT queue_id, shard, msg_key, key_order, nextval('" + sequence + "'),"
                                + "        payload, payload_type, 0"
                                + "   FROM " + DLQ_TABLE
                                + "  WHERE queue_id = ? AND shard = ? AND source_lane = 'ordered' AND msg_key = ?"
                                + "  ORDER BY key_order")) {
                    insert.setShort(1, queueId);
                    insert.setInt(2, shard);
                    insert.setString(3, key);
                    restored = insert.executeUpdate();
                }
                if (restored == 0) {
                    connection.rollback();
                    return 0;
                }
                try (var delete = connection.prepareStatement(
                        "DELETE FROM " + DLQ_TABLE
                                + " WHERE queue_id = ? AND shard = ? AND source_lane = 'ordered' AND msg_key = ?")) {
                    delete.setShort(1, queueId);
                    delete.setInt(2, shard);
                    delete.setString(3, key);
                    delete.executeUpdate();
                }
                // Inside the transaction, so the owner is only woken for something it can actually
                // see. The rows arrive above its cursor, since every one took a fresh sequence value.
                ShardWakeupListener.notifyShard(connection, queueId, "ordered", shard);
                connection.commit();
                return restored;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        }
    }

    /**
     * Make one message deliverable again after {@code delayMillis}, resetting its attempt count.
     * Server-side {@code now()}, like every other durable moment here.
     */
    public boolean retryMessage(int shard, long seq, boolean ordered, long delayMillis) throws SQLException {
        var table = ordered ? ORDERED_TABLE : UNORDERED_TABLE;
        try (var connection = open();
             var statement = connection.prepareStatement(
                     "UPDATE " + table + " SET attempts = 0, visible_at = now() + make_interval(secs => ? / 1000.0)"
                             + (ordered ? ", lease = NULL" : "")
                             + " WHERE queue_id = ? AND shard = ? AND seq = ?")) {
            statement.setLong(1, delayMillis);
            statement.setShort(2, queueId);
            statement.setInt(3, shard);
            statement.setLong(4, seq);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * Park one message in the dead letter lane by id, whatever its attempt count.
     */
    public boolean deadLetterMessage(int shard, long seq, boolean ordered, String reason) throws SQLException {
        var table = ordered ? ORDERED_TABLE : UNORDERED_TABLE;
        try (var connection = open()) {
            if (findMessage(shard, seq, ordered).isEmpty()) {
                return false;
            }
            return moveToDeadLetter(connection, table, ordered ? "ordered" : "unordered", shard, seq, reason);
        }
    }

    /**
     * Put a dead letter back in its lane and remove it from the parking table, atomically.
     * <p>
     * The attempt count is reset, because resurrection is a human deciding the message deserves a
     * fresh policy — carrying the old count forward would send it straight back to the dead letter
     * lane on its first failure, which is not what anybody means by "try this again".
     */
    public boolean resurrect(int shard, long seq, String lane) throws SQLException {
        var ordered = "ordered".equals(lane);
        var table   = ordered ? ORDERED_TABLE : UNORDERED_TABLE;
        var columns = ordered
                      ? "queue_id, shard, msg_key, key_order, seq, payload, payload_type, attempts"
                      : "queue_id, shard, seq, payload, payload_type, attempts";
        // A FRESH sequence value, not the one the message died under.
        //
        // The owner's cursor only ever moves forward, so re-inserting below it makes the row
        // invisible to the fast path: nothing but the head sweep would ever find it, which at the
        // backed-off interval is up to maxSweepInterval — thirty seconds of a resurrected message
        // sitting there for no reason. Taking a new value puts it ahead of the cursor, where the
        // notification issued below actually means something.
        var sequence = ordered ? ShardOwnedSchema.orderedSequenceName(queueId)
                               : ShardOwnedSchema.sequenceName(queueId, shard);
        var selected = ordered
                       ? "queue_id, shard, msg_key, key_order, nextval('" + sequence + "'), payload, payload_type, 0"
                       : "queue_id, shard, nextval('" + sequence + "'), payload, payload_type, 0";
        try (var connection = open()) {
            connection.setAutoCommit(false);
            try {
                if (ordered) {
                    assignTransactionIdBeforeAllocating(connection);
                }
                int restored;
                try (var insert = connection.prepareStatement(
                        "INSERT INTO " + table + " (" + columns + ") SELECT " + selected
                                + " FROM " + DLQ_TABLE
                                // source_lane is part of the address, not a filter of convenience: the
                                // unordered lane numbers seq per shard and the ordered lane per queue, so
                                // one (shard, seq) can be a dead letter in both. Matching without it
                                // copied the other lane's row into this lane's table.
                                + " WHERE queue_id = ? AND shard = ? AND seq = ? AND source_lane = ?")) {
                    insert.setShort(1, queueId);
                    insert.setInt(2, shard);
                    insert.setLong(3, seq);
                    insert.setString(4, lane);
                    restored = insert.executeUpdate();
                }
                if (restored == 0) {
                    connection.rollback();
                    return false;
                }
                try (var delete = connection.prepareStatement(
                        "DELETE FROM " + DLQ_TABLE + " WHERE queue_id = ? AND shard = ? AND seq = ? AND source_lane = ?")) {
                    delete.setShort(1, queueId);
                    delete.setInt(2, shard);
                    delete.setLong(3, seq);
                    delete.setString(4, lane);
                    delete.executeUpdate();
                }
                ShardWakeupListener.notifyShard(connection, queueId, lane, shard);
                connection.commit();
                return true;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    /**
     * Remove everything for this queue, across both lanes and the dead letter table.
     */
    public long purge() throws SQLException {
        try (var connection = open()) {
            return purge(connection);
        }
    }

    /**
     * As {@link #purge()}, on the caller's connection and transaction, which is neither committed nor rolled back here.
     */
    public long purge(Connection connection) throws SQLException {
        var removed = 0L;
        for (var table : List.of(UNORDERED_TABLE, ORDERED_TABLE, DLQ_TABLE)) {
            try (var statement = connection.prepareStatement("DELETE FROM " + table + " WHERE queue_id = ?")) {
                statement.setShort(1, queueId);
                removed += statement.executeUpdate();
            }
        }
        return removed;
    }

    /**
     * One row of an unordered enqueue.
     * <p>
     * Carries its own {@code payloadType} because a batch may legitimately mix types — the caller
     * decides what a batch is, and nothing about the storage requires them to be uniform. The
     * convenience overloads that take one type for a whole list expand into these.
     */
    public record PayloadRow(byte[] payload, int payloadType, Duration delay) {

        public PayloadRow(byte[] payload, int payloadType) {
            this(payload, payloadType, Duration.ZERO);
        }

        /**
         * Server-side, so a delay never depends on the enqueueing node's clock.
         */
        long delayMillis() {
            return delay == null ? 0L : Math.max(0L, delay.toMillis());
        }
    }

    /**
     * One row of an ordered enqueue. Carries its own {@code payloadType} for the same reason
     * {@link PayloadRow} does — deliberately with no defaulting overload, because a silently wrong
     * payload type is exactly the defect this shape exists to prevent.
     */
    public record OrderedPayload(String key, long keyOrder, byte[] payload, int payloadType, Duration delay) {

        public OrderedPayload(String key, long keyOrder, byte[] payload, int payloadType) {
            this(key, keyOrder, payload, payloadType, Duration.ZERO);
        }

        long delayMillis() {
            return delay == null ? 0L : Math.max(0L, delay.toMillis());
        }
    }

    public record OrderedRow(long seq, String key, long keyOrder, byte[] payload, int payloadType) {
    }

    public record Row(long seq, byte[] payload, int payloadType) {
    }
}
