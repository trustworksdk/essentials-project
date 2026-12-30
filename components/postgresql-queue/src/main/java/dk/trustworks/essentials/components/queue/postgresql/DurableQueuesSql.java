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
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;

import java.util.*;

import static dk.trustworks.essentials.shared.MessageFormatter.NamedArgumentBinding.arg;
import static dk.trustworks.essentials.shared.MessageFormatter.bind;

/**
 * Helper class for SQL statements used by PostgresqlDurableQueues.
 * This class contains methods for building SQL statements for various queue operations.
 */
public class DurableQueuesSql {
    private final String sharedQueueTableName;

    /**
     * Creates a new DurableQueuesSql instance.
     *
     * @param sharedQueueTableName the name of the table that will contain all messages
     */
    public DurableQueuesSql(String sharedQueueTableName) {
        PostgresqlUtil.checkIsValidTableOrColumnName(sharedQueueTableName);
        this.sharedQueueTableName = sharedQueueTableName;
    }

    /**
     * Builds an SQL statement for unordered message retrieval.
     *
     * @return A string representing the SQL statement to process queue messages
     * in an unordered manner based on the specified conditions.
     */
    public String buildUnorderedSqlStatement() {
        // The UPDATE selects its rows by primary-key array, never by joining the CTE. When the table was analyzed
        // while drained (reltuples = 0, relpages > 0) the planner expects no rows and joins with a nested loop over
        // the whole queue, so a claim cost time proportional to the backlog (185 ms vs 4 ms for 20 000 queued
        // messages and a limit of 128). ARRAY(...) is evaluated once, so the locked id set is fixed before the
        // UPDATE runs. Guarded by PostgresqlDurableQueuesClaimPlanIT.
        return bind("""
                      WITH cte_unordered AS (
                        SELECT id
                        FROM {:tableName} q
                        WHERE
                             queue_name = :queueName
                          AND is_dead_letter_message = FALSE
                          AND is_being_delivered     = FALSE
                          AND next_delivery_ts <= :now
                          AND key IS NULL
                        ORDER BY next_delivery_ts
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED
                      )
                      UPDATE {:tableName} q
                      SET
                        total_attempts       = q.total_attempts + 1,
                        next_delivery_ts     = NULL,
                        is_being_delivered   = TRUE,
                        delivery_ts          = :now
                      WHERE q.id = ANY(ARRAY(SELECT id FROM cte_unordered))
                      RETURNING q.*;
                    """, arg("tableName", sharedQueueTableName));
    }

    /**
     * Constructs an SQL statement for ordering and updating a message queue.
     * The statement uses common table expressions (CTE) to first select eligible
     * messages based on specific conditions, and then updates and returns those messages.
     *
     * @param hasExclusiveKeys a boolean flag indicating whether exclusive keys
     *                         should be excluded from the query. If true, the SQL
     *                         will include an additional condition to exclude keys
     *                         from the provided exclusion list.
     * @return the constructed SQL statement as a String. The statement includes
     * logic for selecting, ordering, and updating messages in a queue table.
     */
    public String buildOrderedSqlStatement(boolean hasExclusiveKeys) {
        // UPDATE by primary-key array, not by joining the CTE - see buildUnorderedSqlStatement()
        return bind("""
                    WITH cte_ordered AS (
                               SELECT id
                               FROM {:tableName} q
                               WHERE
                                    queue_name             = :queueName
                                AND is_dead_letter_message = FALSE
                                AND is_being_delivered     = FALSE
                                AND next_delivery_ts      <= :now
                    
                                AND key IS NOT NULL
                    
                                -- full per-key barrier:
                                AND NOT EXISTS (
                                  SELECT 1
                                  FROM {:tableName} q2
                                  WHERE q2.key        = q.key
                                    AND q2.queue_name = q.queue_name
                                    AND q2.key_order  < q.key_order
                                )
                                {:excludeKeys} 
                     ORDER BY key_order, next_delivery_ts
                                        LIMIT :limit
                                        FOR UPDATE SKIP LOCKED
                                      )
                                      UPDATE {:tableName} q
                                      SET
                                        total_attempts       = q.total_attempts + 1,
                                        next_delivery_ts     = NULL,
                                        is_being_delivered   = TRUE,
                                        delivery_ts          = :now
                                      WHERE q.id = ANY(ARRAY(SELECT id FROM cte_ordered))
                                      RETURNING q.*;
                    """,
                    arg("tableName", sharedQueueTableName),
                    arg("excludeKeys", hasExclusiveKeys ? "AND key NOT IN (<excludeKeys>)" : ""));
    }

    /**
     * The ordered claim for a queue whose backlog sits on few keys: claims the same messages as
     * {@link #buildOrderedSqlStatement(boolean)}, found a different way.
     * <p>
     * That statement walks the eligible candidates in {@code key_order} and probes each for an earlier message of its
     * key, stopping once it has {@code limit} heads. When the queue has fewer heads than the limit - a few keys with
     * many messages each, the typical event-processor shape - it never stops early and probes every candidate on
     * every poll: 180 ms at 20 keys x 1 000 messages. This statement first finds each key's head with one index
     * probe per key (a recursive "loose index scan" over {@code idx_<table>_ordered_msg}), so its cost follows the
     * number of keys instead: 0.4 ms for the same backlog, but 114 ms at 20 000 keys of one message each, where the
     * other statement takes 1.6 ms. {@code PostgresqlDurableQueues} picks between the two per queue.
     * <p>
     * A key's head is its lowest {@code key_order} across every message of the key, dead letters and messages being
     * delivered included - the same full per-key barrier as the {@code NOT EXISTS} in the other statement.
     *
     * @param hasExclusiveKeys whether to exclude the keys bound as {@code excludeKeys}
     * @return the SQL statement
     */
    public String buildOrderedHeadScanSqlStatement(boolean hasExclusiveKeys) {
        return bind("""
                    WITH RECURSIVE heads AS (
                        (SELECT key, key_order
                         FROM {:tableName}
                         WHERE queue_name = :queueName AND key IS NOT NULL
                         ORDER BY key, key_order
                         LIMIT 1)
                        UNION ALL
                        SELECT next_head.key, next_head.key_order
                        FROM heads h
                        CROSS JOIN LATERAL (SELECT key, key_order
                                            FROM {:tableName}
                                            WHERE queue_name = :queueName AND key > h.key
                                            ORDER BY key, key_order
                                            LIMIT 1) next_head
                    ),
                    cte_ordered AS (
                        SELECT q.id
                        FROM heads h
                        JOIN {:tableName} q ON q.queue_name = :queueName AND q.key = h.key AND q.key_order = h.key_order
                        WHERE q.is_dead_letter_message = FALSE
                          AND q.is_being_delivered     = FALSE
                          AND q.next_delivery_ts      <= :now
                          {:excludeKeys}
                        ORDER BY q.key_order, q.next_delivery_ts
                        LIMIT :limit
                        FOR UPDATE OF q SKIP LOCKED
                    )
                    UPDATE {:tableName} q
                    SET
                      total_attempts       = q.total_attempts + 1,
                      next_delivery_ts     = NULL,
                      is_being_delivered   = TRUE,
                      delivery_ts          = :now
                    WHERE q.id = ANY(ARRAY(SELECT id FROM cte_ordered))
                    RETURNING q.*;
                    """,
                    arg("tableName", sharedQueueTableName),
                    arg("excludeKeys", hasExclusiveKeys ? "AND q.key NOT IN (<excludeKeys>)" : ""));
    }

    /**
     * Result class for batched SQL statement containing both the SQL and parameter bindings
     */
    public static class BatchedSqlResult {
        private final String                          sql;
        private final Map<String, String>             singleValueBindings;
        private final Map<String, Collection<String>> listBindings;

        public BatchedSqlResult(String sql, Map<String, String> singleValueBindings, Map<String, Collection<String>> listBindings) {
            this.sql = sql;
            this.singleValueBindings = singleValueBindings;
            this.listBindings = listBindings;
        }

        public String getSql() {
            return sql;
        }

        public Map<String, String> getSingleValueBindings() {
            return singleValueBindings;
        }

        public Map<String, Collection<String>> getListBindings() {
            return listBindings;
        }
    }

    /**
     * Builds the batched SQL statement that claims messages from several queues in one round trip. Safe with competing
     * consumers: the candidate rows are locked with {@code FOR UPDATE SKIP LOCKED} and updated by primary-key array, so two
     * instances (or threads) running it at the same time never claim the same message - pinned by
     * {@code BatchedFetchStrategyIT.concurrent_batched_fetches_from_two_instances_never_claim_the_same_message_twice}.
     * <p>
     * Each queue is handed at most its available worker slots: its oldest eligible messages by
     * {@code (next_delivery_ts, id)}, unordered messages and the heads of its ordered keys alike, leaving out the heads
     * of excluded keys. A poll reads at most that many unordered messages per queue, plus one pass over the queue's
     * ordered messages to find each key's head - the per-queue ordered claims order heads by {@code key_order}, which an
     * index serves, whereas no index orders them by {@code next_delivery_ts}.
     * <p>
     * This method now uses parameterized queries to avoid SQL injection vulnerabilities
     * that could arise from string concatenation of user-provided keys.
     *
     * @param excludeKeysPerQueue          Map of queue names to sets of keys to exclude
     * @param availableWorkerSlotsPerQueue Map of queue names to available worker slots
     * @param activeQueues                 List of active queue names
     * @return BatchedSqlResult containing SQL statement and parameter bindings for retrieving messages from multiple queues
     */
    public BatchedSqlResult buildBatchedSqlStatement(Map<QueueName, Set<String>> excludeKeysPerQueue,
                                                     Map<QueueName, Integer> availableWorkerSlotsPerQueue,
                                                     List<QueueName> activeQueues) {
        var values              = new StringBuilder();
        var singleValueBindings = new HashMap<String, String>();
        var listBindings        = new HashMap<String, Collection<String>>();

        for (int i = 0; i < activeQueues.size(); i++) {
            var queueName                        = activeQueues.get(i);
            // LIMIT NULL means no limit, so a queue without a slot count gets no messages rather than every eligible one
            var availableWorkerSlots             = availableWorkerSlotsPerQueue.get(queueName);
            var availableWorkerSlotsForThisQueue = availableWorkerSlots == null ? 0 : Math.max(0, availableWorkerSlots);
            var excludedKeysForThisQueue         = excludeKeysPerQueue.getOrDefault(queueName, Collections.emptySet());

            // Add queue name parameter binding as single value
            singleValueBindings.put("queueName" + i, queueName.toString());

            // Only add parameter binding if there are keys to exclude
            // For empty collections, we'll use a different SQL approach
            if (!excludedKeysForThisQueue.isEmpty()) {
                listBindings.put("excludeKeys" + i, excludedKeysForThisQueue);
            }

            if (i > 0) values.append(",\n    ");
            values.append("(:queueName").append(i).append(", ")
                  .append(availableWorkerSlotsForThisQueue).append(", ")
                  .append(excludedKeysForThisQueue.isEmpty() ? "ARRAY[]::text[]" : "ARRAY[<excludeKeys" + i + ">]::text[]")
                  .append(")");
        }

        var sql = bind("""
                       WITH queue_config(queue_name, slots, exclude_keys) AS (
                           VALUES {:values}
                       ),
                       -- 2) Per queue, take its cfg.slots oldest eligible messages *without locking*, ordered and
                       --    unordered alike, ordered by (next_delivery_ts, id).
                       --
                       --    Ordered and unordered candidates share one LIMIT so that the slot limit caps the TOTAL
                       --    number of messages handed to a queue; limiting them separately would allow a queue to be
                       --    handed up to 2x its available worker slots. Each part is limited on its own first, which
                       --    changes nothing - the cfg.slots oldest of the union are among the cfg.slots oldest of each
                       --    part - but lets the unordered part stop after cfg.slots rows of its index.
                       --
                       --    The statement used to number every eligible message of every queue in one ROW_NUMBER()
                       --    window and keep the first cfg.slots of each, so a poll sorted the whole backlog and probed
                       --    the per-key barrier for every eligible ordered message: 90 to 110 ms per poll at two queues
                       --    of 20 000 messages, 26 to 39 ms now (BatchedClaimCostBenchmarkIT).
                           candidates AS (
                             SELECT c.id
                             FROM queue_config cfg
                             CROSS JOIN LATERAL (
                               SELECT u.id
                               FROM (
                                 -- Unordered candidates. Note there is deliberately no exclude_keys predicate here:
                                 -- the key is NULL, so it can never match an excluded key, and
                                 -- "NOT (q.key = ANY(cfg.exclude_keys))" would evaluate to NULL rather than TRUE for
                                 -- every row whenever exclude_keys is non-empty, silently starving all unordered
                                 -- messages on that queue.
                                 (SELECT q.id, q.next_delivery_ts
                                  FROM {:tableName} q
                                  WHERE q.queue_name             = cfg.queue_name
                                    AND q.key IS NULL
                                    AND q.is_dead_letter_message = FALSE
                                    AND q.is_being_delivered     = FALSE
                                    AND q.next_delivery_ts      <= :now
                                  ORDER BY q.next_delivery_ts, q.id
                                  LIMIT cfg.slots)
                                 UNION ALL
                                 -- Ordered candidates: the head of each key that is not currently in process. A
                                 -- key's head is its lowest key_order over every message of the key, dead letters
                                 -- and messages being delivered included - the same full per-key barrier as the
                                 -- per-queue claims - and is only a candidate when it is itself eligible.
                                 --
                                 -- The heads are found in one pass over the queue's ordered messages, rather than by
                                 -- walking the eligible messages oldest first and probing each for an earlier message
                                 -- of its key: no index orders ordered messages by next_delivery_ts, so that walk
                                 -- cannot stop early and probes every eligible message. The recursive per-key head scan
                                 -- of buildOrderedHeadScanSqlStatement would be cheaper for a few long keys, but its
                                 -- plan depends on the table statistics: analyzed while drained, it reads the whole
                                 -- queue once per key.
                                 --
                                 -- The pass has no join on purpose. Finding each key's lowest key_order first and
                                 -- joining the heads back to the table on (queue_name, key, key_order) is cheaper with
                                 -- fresh statistics, but a table analyzed while drained had that join planned as a
                                 -- nested loop comparing every head with every message of the queue: 5 to 15 s per poll
                                 -- at 2 000 keys x 10 messages, also with the eligibility checks fenced off the join.
                                 (SELECT o.id, o.next_delivery_ts
                                  FROM (SELECT q.id, q.next_delivery_ts, q.key_order, q.is_dead_letter_message, q.is_being_delivered,
                                               min(q.key_order) OVER (PARTITION BY q.key) AS head_key_order
                                        FROM {:tableName} q
                                        WHERE q.queue_name = cfg.queue_name
                                          AND q.key IS NOT NULL
                                          AND NOT (q.key = ANY(cfg.exclude_keys))) o
                                  WHERE o.key_order              = o.head_key_order
                                    AND o.is_dead_letter_message = FALSE
                                    AND o.is_being_delivered     = FALSE
                                    AND o.next_delivery_ts      <= :now
                                  ORDER BY o.next_delivery_ts, o.id
                                  LIMIT cfg.slots)
                               ) u
                               ORDER BY u.next_delivery_ts, u.id
                               LIMIT cfg.slots
                             ) c
                           ),

                           -- 3) Now lock exactly those durable_queues rows
                           --
                           --    The rows are selected by primary-key array, never by joining the candidates - see
                           --    buildUnorderedSqlStatement(). Joined, a table analyzed while drained is planned as a
                           --    nested loop comparing every candidate with every row of the queue. ARRAY(...) is
                           --    evaluated once, so the candidate set is fixed before any row is locked.
                           --
                           --    The eligibility predicates are re-checked here on purpose. Under READ COMMITTED the
                           --    candidate CTE above runs against the statement snapshot, so a competing consumer
                           --    may have claimed a row in between - and may even have released it again as a retry
                           --    or a dead letter. Repeating the predicates on the locking scan makes Postgres
                           --    re-evaluate them against the freshly locked row version and drop rows that are no
                           --    longer eligible.
                           locked AS (
                             SELECT q.id
                             FROM {:tableName} q
                             WHERE q.id = ANY(ARRAY(SELECT id FROM candidates))
                               AND q.is_dead_letter_message = FALSE
                               AND q.is_being_delivered     = FALSE
                               AND q.next_delivery_ts      <= :now
                             FOR UPDATE SKIP LOCKED
                           )

                         -- 4) Finally, update & return the locked rows, again by primary-key array
                         UPDATE {:tableName} dq
                         SET
                           total_attempts     = dq.total_attempts + 1,
                           next_delivery_ts   = NULL,
                           is_being_delivered = TRUE,
                           delivery_ts        = :now
                         WHERE dq.id = ANY(ARRAY(SELECT id FROM locked))
                         RETURNING dq.*;
                       """,
                       arg("tableName", sharedQueueTableName),
                       arg("values", values.toString()));

        return new BatchedSqlResult(sql, singleValueBindings, listBindings);
    }

    /**
     * SQL statement for resetting messages that are stuck being delivered - every one in one statement, unbounded.
     *
     * @return SQL statement for resetting stuck messages
     * @deprecated {@link PostgresqlDurableQueues} no longer uses it: it takes stuck messages back in bounded chunks with
     * {@link #getResetMessagesStuckBeingDeliveredChunkSql()}
     */
    @Deprecated(since = "0.62.0")
    public String getResetMessagesStuckBeingDeliveredSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    is_being_delivered = FALSE,
                    delivery_ts = NULL,
                    redelivery_attempts = redelivery_attempts + 1,
                    next_delivery_ts = :now,
                    last_delivery_error = :error
                    WHERE is_being_delivered = TRUE
                    AND delivery_ts <= :threshold
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for resetting messages that are stuck being delivered: one bounded chunk of at most {@code :limit}
     * rows per execution.
     * <p>
     * The rows are picked and locked with {@code FOR UPDATE SKIP LOCKED}, so the reset never waits for a row another
     * transaction holds - an acknowledgement, a retry, or the claim heartbeat ({@code ClaimHeartbeat}) refreshing
     * {@code delivery_ts} - and a huge backlog never becomes one long statement holding thousands of row locks.
     * The rows are then updated by primary-key array, like the claim statements, and the stuck predicate is repeated on
     * the update: under READ COMMITTED a row changed and committed after the statement snapshot (a heartbeat refresh
     * that committed between snapshot and lock) is re-evaluated against its newest version and dropped when it is no
     * longer stuck. A row whose heartbeat refresh is still uncommitted is skipped; a refresh that comes after the reset
     * locked the row waits, then finds {@code is_being_delivered = FALSE} and refreshes nothing.
     * <p>
     * Parameters: {@code :now}, {@code :error}, {@code :threshold}, {@code :limit}.
     *
     * @return SQL statement for resetting one chunk of stuck messages
     */
    public String getResetMessagesStuckBeingDeliveredChunkSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    is_being_delivered = FALSE,
                    delivery_ts = NULL,
                    redelivery_attempts = redelivery_attempts + 1,
                    next_delivery_ts = :now,
                    last_delivery_error = :error
                    WHERE id = ANY(ARRAY(
                        SELECT id FROM {:tableName}
                        WHERE is_being_delivered = TRUE
                        AND delivery_ts <= :threshold
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED))
                    AND is_being_delivered = TRUE
                    AND delivery_ts <= :threshold
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for the claim heartbeat ({@code ClaimHeartbeat}): sets {@code delivery_ts} to {@code :now} for each
     * {@code (id, delivery_ts)} pair in {@code :ids} / {@code :deliveryTimestamps} whose row is still being delivered
     * with exactly that {@code delivery_ts} - the value the refreshing instance last wrote - so a claim taken back, and
     * possibly claimed by another instance since, is never extended. {@code :deliveryTimestamps} holds ISO-8601
     * instants as text, which PostgreSQL parses exactly to its microsecond precision.
     *
     * @return SQL statement returning the ids of the refreshed rows
     */
    public String getRefreshClaimsSql() {
        return bind("""
                    UPDATE {:tableName} AS q SET
                    delivery_ts = :now
                    FROM unnest(CAST(:ids AS text[]), CAST(:deliveryTimestamps AS text[])) AS c(id, delivery_ts)
                    WHERE q.id = c.id
                    AND q.is_being_delivered = TRUE
                    AND q.delivery_ts = CAST(c.delivery_ts AS timestamptz)
                    RETURNING q.id
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for has ordered message queued for key.
     *
     * @return SQL statement for has ordered message queued for key
     */
    public String getHasOrderedMessageQueuedForKeySql() {
        return bind("""
                    SELECT count(*) FROM {:tableName}
                    WHERE
                    queue_name = :queueName AND
                    key = :key AND
                    delivery_mode = 'IN_ORDER'
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for which of the keys in {@code :keys} have an ordered message queued. One index probe per key that
     * stops at the key's first row, so a key with many messages queued costs no more than one with a single message.
     *
     * @return SQL statement returning the keys that have an ordered message queued
     */
    public String getKeysWithOrderedMessagesQueuedSql() {
        return bind("""
                    SELECT k.key FROM unnest(:keys) AS k(key)
                    WHERE EXISTS (SELECT 1 FROM {:tableName} q
                                  WHERE q.queue_name = :queueName AND
                                        q.key = k.key AND
                                        q.delivery_mode = 'IN_ORDER')
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement that tells whether a queue holds an ordered (keyed) message outside the dead letter queue - queued,
     * waiting for a retry or being delivered. See {@link OrderedClaimSkip}.
     * <p>
     * Cost: it uses {@code idx_<table>_ordered_msg}, which covers {@code (queue_name, key, key_order)} but not
     * {@code is_dead_letter_message}, so that flag is filtered on the table rows the index points to. On a queue that
     * holds many keyed dead letters and no live keyed message, the statement therefore reads every one of those
     * dead-letter rows before it returns false. It runs at most once per re-check interval per polled queue, and it
     * replaces the ordered claim that previously ran on every poll of such a queue and filtered the same rows the same
     * way.
     *
     * @return SQL statement returning one boolean
     */
    public String getHasKeyedMessageOutsideDeadLetterQueueSql() {
        return bind("""
                    SELECT EXISTS (
                      SELECT 1 FROM {:tableName}
                      WHERE queue_name = :queueName
                        AND key IS NOT NULL
                        AND is_dead_letter_message = FALSE
                    )
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for get total messages queued.
     *
     * @return SQL statement for get total messages queued
     */
    public String getGetTotalMessagesQueuedForSql() {
        return bind("""
                    SELECT count(*) FROM {:tableName}
                    WHERE
                    queue_name = :queueName AND
                    is_dead_letter_message = FALSE
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for get queued messages count.
     *
     * @return SQL statement for get queued messages count
     */
    public String getQueuedMessageCountsForSql() {
        return bind("""
                    SELECT
                    COUNT(*) FILTER (WHERE is_dead_letter_message = FALSE) AS regular_count,
                    COUNT(*) FILTER (WHERE is_dead_letter_message = TRUE) AS dead_letter_count,
                    COUNT(*) FILTER (WHERE is_dead_letter_message = FALSE AND is_being_delivered = TRUE) AS being_delivered_count,
                    MIN(next_delivery_ts) FILTER (WHERE is_dead_letter_message = FALSE
                                                    AND is_being_delivered = FALSE
                                                    AND next_delivery_ts <= :now) AS oldest_ready_ts
                    FROM {:tableName}
                    WHERE
                    queue_name = :queueName
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for get total dead letter messages queued for
     *
     * @return SQL statement get total dead letter messages queued for
     */
    public String getGetTotalDeadLetterMessagesQueuedForSql() {
        return bind("""
                    SELECT count(*) FROM {:tableName}
                    WHERE
                    queue_name = :queueName AND
                    is_dead_letter_message = TRUE
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for purge queued messages: deletes every message (queued or dead letter) of {@code :queueName} in
     * one statement. Used when {@code purgeQueue} joins a caller's unit of work, so the purge stays atomic with it -
     * otherwise {@link #getPurgeQueueChunkSql()} is used.
     *
     * @return SQL statement purge queued messages
     */
    public String getPurgeQueueSql() {
        return bind("DELETE FROM {:tableName} WHERE queue_name = :queueName",
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement deleting one bounded chunk of at most {@code :limit} messages (queued or dead letter) of
     * {@code :queueName} that were added no later than {@code :purgeStartedAt}, so messages queued after the purge
     * began are kept and the purge ends even while producers keep queueing. {@code purgeQueue} runs it in its own short
     * transaction per chunk until a chunk deletes nothing. Like the single-statement purge it waits for a row another transaction holds (a message being claimed,
     * acknowledged or retried) rather than skipping it; it just holds at most {@code :limit} row locks at a time.
     *
     * @return SQL statement deleting one chunk of a queue's messages
     */
    public String getPurgeQueueChunkSql() {
        return bind("""
                    DELETE FROM {:tableName}
                    WHERE id = ANY(ARRAY(
                        SELECT id FROM {:tableName}
                        WHERE queue_name = :queueName
                        AND added_ts <= :purgeStartedAt
                        LIMIT :limit))
                    AND queue_name = :queueName
                    AND added_ts <= :purgeStartedAt
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for query for messages soon ready for delivery
     *
     * @return SQL statement query for messages soon ready for delivery
     */
    public String getQueryForMessagesSoonReadyForDeliverySql() {
        return bind("""
                    SELECT id, added_ts, next_delivery_ts FROM {:tableName}
                    WHERE queue_name = :queueName
                    AND is_dead_letter_message = FALSE
                    AND is_being_delivered = FALSE
                    AND next_delivery_ts > :now
                    ORDER BY next_delivery_ts ASC
                    LIMIT :pageSize
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for resetting messages that are stuck being delivered across multiple queues - every one in one
     * statement, unbounded.
     *
     * @return SQL statement for resetting stuck messages across multiple queues
     * @deprecated {@link PostgresqlDurableQueues} no longer uses it: it takes stuck messages back in bounded chunks with
     * {@link #getResetMessagesStuckBeingDeliveredAcrossMultipleQueuesChunkSql()}
     */
    @Deprecated(since = "0.62.0")
    public String getResetMessagesStuckBeingDeliveredAcrossMultipleQueuesSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    is_being_delivered = FALSE,
                    delivery_ts = NULL,
                    redelivery_attempts = redelivery_attempts + 1,
                    next_delivery_ts = :now,
                    last_delivery_error = :error
                    WHERE is_being_delivered = TRUE
                    AND delivery_ts <= :threshold
                    AND queue_name IN (<queueNames>)
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for resetting messages that are stuck being delivered across multiple queues: one bounded chunk of
     * at most {@code :limit} rows per execution, picked with {@code FOR UPDATE SKIP LOCKED} - see
     * {@link #getResetMessagesStuckBeingDeliveredChunkSql()} for how it interacts with acknowledgements and the claim
     * heartbeat.
     * <p>
     * Parameters: {@code :now}, {@code :error}, {@code :threshold}, {@code :limit}, list {@code <queueNames>}.
     *
     * @return SQL statement for resetting one chunk of stuck messages across multiple queues
     */
    public String getResetMessagesStuckBeingDeliveredAcrossMultipleQueuesChunkSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    is_being_delivered = FALSE,
                    delivery_ts = NULL,
                    redelivery_attempts = redelivery_attempts + 1,
                    next_delivery_ts = :now,
                    last_delivery_error = :error
                    WHERE id = ANY(ARRAY(
                        SELECT id FROM {:tableName}
                        WHERE is_being_delivered = TRUE
                        AND delivery_ts <= :threshold
                        AND queue_name IN (<queueNames>)
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED))
                    AND is_being_delivered = TRUE
                    AND delivery_ts <= :threshold
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for initializing queue tables.
     *
     * @return SQL statement for creating the queue table
     */
    public String getCreateQueueTableSql() {
        return bind("""
                    CREATE TABLE IF NOT EXISTS {:tableName} (
                    id                     TEXT PRIMARY KEY,
                    queue_name             TEXT NOT NULL,
                    message_payload        JSONB NOT NULL,
                    message_payload_type   TEXT NOT NULL,
                    added_ts               TIMESTAMPTZ NOT NULL,
                    next_delivery_ts       TIMESTAMPTZ,
                    delivery_ts            TIMESTAMPTZ DEFAULT NULL,
                    total_attempts         INTEGER DEFAULT 0,
                    redelivery_attempts    INTEGER DEFAULT 0,
                    last_delivery_error    TEXT DEFAULT NULL,
                    is_being_delivered     BOOLEAN DEFAULT FALSE,
                    is_dead_letter_message BOOLEAN NOT NULL DEFAULT FALSE,
                    meta_data              JSONB DEFAULT NULL,
                    delivery_mode          TEXT NOT NULL,
                    key                    TEXT DEFAULT NULL,
                    key_order              BIGINT DEFAULT -1
                    )
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for creating the queue name, key and key order index.
     *
     * @return SQL statement for creating the queue name, key and key order index.
     */
    public String getCreateOrderedMessageIndexSql() {
        return bind("CREATE INDEX IF NOT EXISTS idx_{:tableName}_ordered_msg ON {:tableName} (queue_name, key, key_order)",
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for creating the queue name, next delivery timestamp, where key is null and is dead letter message and is being delivered is false index.
     *
     * @return SQL statement for creating the queue name, next delivery timestamp, where key is null and is dead letter message and is being delivered is false index.
     */
    public String getCreateUnorderedMessageReadyIndexSql() {
        return bind("""
                    CREATE INDEX IF NOT EXISTS idx_{:tableName}_unordered_ready
                      ON {:tableName} (queue_name, next_delivery_ts)
                      INCLUDE (id)
                      WHERE key IS NULL
                        AND NOT is_dead_letter_message
                        AND NOT is_being_delivered
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for creating the queue name, key order and next delivery timestamp, where key is not null and is dead letter message and is being delivered is false index.
     *
     * @return SQL statement for creating the queue name, key order and next delivery timestamp, where key is not null and is dead letter message and is being delivered is false index.
     */
    public String getCreateOrderedMessageHeadIndexSql() {
        return bind("""
                    CREATE INDEX IF NOT EXISTS idx_{:tableName}_ordered_head
                      ON {:tableName} (queue_name, key_order, next_delivery_ts)
                      INCLUDE (id)
                      WHERE key IS NOT NULL
                        AND is_dead_letter_message = FALSE
                        AND is_being_delivered     = FALSE;
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting unique queue names.
     *
     * @return SQL statement for getting unique queue names
     */
    public String getQueueNamesSql() {
        return bind("SELECT distinct queue_name FROM {:tableName}",
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting queue message sql.
     *
     * @return SQL statement for getting queue message sql
     */
    public String getQueueMessageSql() {
        return bind("""
                    INSERT INTO {:tableName} (
                    id,
                    queue_name,
                    message_payload,
                    message_payload_type,
                    added_ts,
                    next_delivery_ts,
                    last_delivery_error,
                    is_dead_letter_message,
                    meta_data,
                    delivery_mode,
                    key,
                    key_order
                    ) VALUES (
                    :id,
                    :queueName,
                    :message_payload::jsonb,
                    :message_payload_type,
                    :addedTimestamp,
                    :nextDeliveryTimestamp,
                    :lastDeliveryError,
                    :isDeadLetterMessage,
                    :metaData::jsonb,
                    :deliveryMode,
                    :key,
                    :order
                    )
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting queue message sql. If another message related to the same key and a lower order is already marked as a dead letter message,
     * in which case this message can be queued directly as a dead letter message.
     *
     * @return SQL statement for getting queue message sql
     */
    public String getQueueMessageSqlOptimized() {
        return bind("""
                      INSERT INTO {:tableName} (
                        id, queue_name, message_payload, message_payload_type,
                        added_ts, next_delivery_ts, last_delivery_error,
                        is_dead_letter_message, is_being_delivered,
                        meta_data, delivery_mode, key, key_order
                      )
                      SELECT
                        :id,
                        :queueName,
                        :message_payload::jsonb,
                        :message_payload_type,
                        :addedTimestamp,
                        :nextDeliveryTimestamp,
                        :lastDeliveryError,
                        -- inline dead-letter-barrier check:
                        CASE
                          WHEN :key IS NOT NULL
                            AND EXISTS (
                              SELECT 1
                              FROM {:tableName} dq
                              WHERE dq.queue_name             = :queueName
                                AND dq.key                    = :key
                                AND dq.key_order     < :order
                                AND dq.is_dead_letter_message = TRUE
                            )
                          THEN TRUE
                          ELSE :isDeadLetterMessage
                        END,
                        FALSE,
                        :metaData::jsonb,
                        :deliveryMode,
                        :key,
                        :order
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting the retry message sql.
     *
     * @return SQL statement for getting the retry message sql
     */
    public String getRetryMessageSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    next_delivery_ts = :nextDeliveryTimestamp,
                    last_delivery_error = :lastDeliveryError,
                    redelivery_attempts = redelivery_attempts + 1,
                    is_being_delivered = FALSE,
                    delivery_ts = NULL
                    WHERE id = :id
                    RETURNING *
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for releasing a message that is being delivered but never reached a message handler.
     * Unlike {@link #getRetryMessageSql()} it leaves {@code redelivery_attempts} and {@code last_delivery_error} untouched.
     *
     * @return SQL statement for releasing an undelivered message
     */
    public String getReleaseUndeliveredMessageSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    next_delivery_ts = :nextDeliveryTimestamp,
                    is_being_delivered = FALSE,
                    delivery_ts = NULL
                    WHERE id = :id AND is_being_delivered
                    RETURNING *
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting the mark as dead letter message sql.
     *
     * @return SQL statement for getting the mark as dead letter message sql
     */
    public String getMarkAsDeadLetterMessageSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    next_delivery_ts = NULL,
                    last_delivery_error = :lastDeliveryError,
                    is_dead_letter_message = TRUE,
                    is_being_delivered = FALSE,
                    delivery_ts = NULL
                    WHERE id = :id AND is_dead_letter_message = FALSE
                    RETURNING *
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for marking a message as dead letter without returning the row.
     * This is used when the message has a deserialization error - returning the row
     * would cause the mapper to try deserializing again, which would fail.
     *
     * @return SQL statement for direct dead letter marking without returning the row
     */
    public String getMarkAsDeadLetterMessageDirectSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    next_delivery_ts = NULL,
                    last_delivery_error = :lastDeliveryError,
                    is_dead_letter_message = TRUE,
                    is_being_delivered = FALSE,
                    delivery_ts = NULL
                    WHERE id = :id AND is_dead_letter_message = FALSE
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting the resurrect as dead letter message sql.
     *
     * @return SQL statement for getting the resurrect as dead letter message sql
     */
    public String getResurrectDeadLetterMessageSql() {
        return bind("""
                    UPDATE {:tableName} SET
                    next_delivery_ts = :nextDeliveryTimestamp,
                    is_dead_letter_message = FALSE
                    WHERE id = :id AND
                    is_dead_letter_message = TRUE
                    RETURNING *
                    """,
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting the acknowledge message as handled sql.
     *
     * @return SQL statement for getting the acknowledge message as handled sql
     */
    public String getAcknowledgeMessageAsHandledSql() {
        return bind("DELETE FROM {:tableName} WHERE id = :id AND is_dead_letter_message = FALSE",
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting the delete message sql.
     *
     * @return SQL statement for getting the delete message sql
     */
    public String getDeleteMessageSql() {
        return bind("DELETE FROM {:tableName} WHERE id = :id",
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting the queue name for a queue entry ID.
     *
     * @return SQL statement for getting the queue name
     */
    public String getQueueNameForQueueEntryIdSql() {
        return bind("SELECT queue_name FROM {:tableName} WHERE id = :queueEntryId",
                    arg("tableName", sharedQueueTableName));
    }

    /**
     * SQL statement for getting a queued message by ID.
     *
     * @return SQL statement for getting a queued message
     */
    public String getQueuedMessageByIdSql() {
        return bind("""
                    SELECT * FROM {:tableName} WHERE
                    id = :id AND
                    is_dead_letter_message = :isDeadLetterMessage
                    """,
                    arg("tableName", sharedQueueTableName));
    }
}
