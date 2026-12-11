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
package dk.trustworks.essentials.components.eventlog;

import org.junit.jupiter.api.Test;

import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * {@link EventLog#lockStreamHeads(Connection, String, Collection)}: "check for drift, then apply" without leaving
 * {@code global_order} holes.
 */
class EventLogLockStreamHeadsIT extends AbstractEventLogIT {

    @Test
    void returns_each_streams_last_event_order_and_no_stream_for_a_missing_one() throws Exception {
        var eventLog = startedEventLog("Orders");
        appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", "o1", AppendRequest.NEW_STREAM, events("E", 3)));
        appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", "o2", AppendRequest.NEW_STREAM, events("E", 1)));

        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            var heads = eventLog.lockStreamHeads(connection, "Orders", List.of("o2", "missing", "o1", "o2"));
            assertThat(heads).containsExactly(Map.entry("o1", 2L), Map.entry("o2", 0L), Map.entry("missing", AppendRequest.NEW_STREAM));
            assertThat(eventLog.lockStreamHeads(connection, "Orders", List.of())).isEmpty();
            connection.rollback();
        }
    }

    @Test
    void an_append_after_the_lock_in_the_same_transaction_succeeds_for_existing_and_missing_streams() throws Exception {
        var eventLog = startedEventLog("Orders");
        var tables   = AggregateTypeTables.of("Orders");
        appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", "o1", AppendRequest.NEW_STREAM, events("E", 2)));
        var before = sequenceLastValue(tables);

        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            var heads = eventLog.lockStreamHeads(connection, "Orders", List.of("o1", "new"));
            var results = eventLog.append(connection, List.of(AppendRequest.afterEventOrder("Orders", "o1", heads.get("o1"), events("E", 1)),
                                                              AppendRequest.afterEventOrder("Orders", "new", heads.get("new"), events("E", 2))));
            connection.commit();
            assertThat(results.get(0).events()).extracting(AppendedEvent::eventOrder).containsExactly(2L);
            assertThat(results.get(1).events()).extracting(AppendedEvent::eventOrder).containsExactly(0L, 1L);
        }
        assertThat(sequenceLastValue(tables)).isEqualTo(before + 3);
        assertHeadsConsistent(tables);
    }

    @Test
    void a_concurrent_appender_waits_for_the_lock_and_then_loses_its_check_without_drawing_a_global_order() throws Exception {
        var eventLog = startedEventLog("Orders");
        var tables   = AggregateTypeTables.of("Orders");
        appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", "o1", AppendRequest.NEW_STREAM, events("E", 2)));

        try (var locker = dataSource.getConnection(); var appender = dataSource.getConnection()) {
            locker.setAutoCommit(false);
            appender.setAutoCommit(false);
            var heads = eventLog.lockStreamHeads(locker, "Orders", List.of("o1"));
            assertThat(heads).containsExactly(Map.entry("o1", 1L));

            var appenderPid = queryLong(appender, "SELECT pg_backend_pid()");
            var loser = CompletableFuture.supplyAsync(() -> {
                try {
                    return eventLog.append(appender, AppendRequest.afterEventOrder("Orders", "o1", 1L, events("E", 1)));
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            await().atMost(Duration.ofSeconds(10))
                   .until(() -> queryLong("SELECT count(*) FROM pg_stat_activity WHERE pid = " + appenderPid + " AND wait_event_type = 'Lock'") == 1);
            assertThat(loser).isNotDone();

            eventLog.append(locker, AppendRequest.afterEventOrder("Orders", "o1", heads.get("o1"), events("E", 2)));
            var afterLocker = sequenceLastValue(tables);
            locker.commit();

            assertThatThrownBy(() -> loser.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(StreamAppendConflictException.class);
            appender.rollback();
            assertThat(sequenceLastValue(tables)).as("the loser drew no global_order").isEqualTo(afterLocker);
        }
        var next = appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", "o1", 3L, events("E", 1))).getFirst();
        assertThat(next.events().getFirst().globalOrder()).as("no hole").isEqualTo(5L);
        assertHeadsConsistent(tables);
    }

    @Test
    void the_heads_are_locked_in_aggregate_id_order_whatever_order_they_are_given_in() throws Exception {
        var eventLog = startedEventLog("Orders");
        for (var id : List.of("a", "b")) {
            appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", id, AppendRequest.NEW_STREAM, events("E", 1)));
        }
        try (var holder = dataSource.getConnection(); var locker = dataSource.getConnection(); var probe = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            locker.setAutoCommit(false);
            probe.setAutoCommit(false);
            // The holder takes b; the locker, given [b, a], must take a first and then wait on b
            eventLog.lockStreamHeads(holder, "Orders", List.of("b"));
            var lockerPid = queryLong(locker, "SELECT pg_backend_pid()");
            var locked = CompletableFuture.supplyAsync(() -> {
                try {
                    return eventLog.lockStreamHeads(locker, "Orders", List.of("b", "a"));
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            });
            await().atMost(Duration.ofSeconds(10))
                   .until(() -> queryLong("SELECT count(*) FROM pg_stat_activity WHERE pid = " + lockerPid + " AND wait_event_type = 'Lock'") == 1);
            assertThatThrownBy(() -> queryLong(probe, "SELECT version FROM " + AggregateTypeTables.of("Orders").headTable() + " WHERE aggregate_id = 'a' FOR UPDATE NOWAIT"))
                    .as("a is locked before b")
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("55P03"));
            probe.rollback();
            holder.commit();
            assertThat(locked.get(10, TimeUnit.SECONDS)).containsOnlyKeys("a", "b");
            locker.rollback();
        }
    }

    @Test
    void lockers_with_overlapping_sets_in_opposite_orders_never_deadlock() throws Exception {
        var eventLog = startedEventLog("Orders");
        var tables   = AggregateTypeTables.of("Orders");
        var ids      = List.of("a", "b", "c", "d", "e", "f");
        for (var id : ids) {
            appendCommitted(eventLog, AppendRequest.afterEventOrder("Orders", id, AppendRequest.NEW_STREAM, events("E", 1)));
        }
        var workers   = 6;
        var deadline  = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        var appended  = new AtomicLong();
        var executor  = Executors.newFixedThreadPool(workers);
        try {
            var futures = new ArrayList<Future<?>>();
            for (var w = 0; w < workers; w++) {
                // Each worker takes four overlapping ids, half of the workers in reverse order
                var set = new ArrayList<>(ids.subList(w % 3, w % 3 + 4));
                if (w % 2 == 1) {
                    Collections.reverse(set);
                }
                futures.add(executor.submit(() -> {
                    try (var connection = dataSource.getConnection()) {
                        connection.setAutoCommit(false);
                        while (System.nanoTime() < deadline) {
                            var heads    = eventLog.lockStreamHeads(connection, "Orders", set);
                            var requests = new ArrayList<AppendRequest>();
                            for (var id : set) {
                                requests.add(AppendRequest.afterEventOrder("Orders", id, heads.get(id), events("E", 1)));
                            }
                            eventLog.append(connection, requests);
                            connection.commit();
                            appended.addAndGet(set.size());
                        }
                    }
                    return null;
                }));
            }
            for (var future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(appended.get()).isPositive();
        assertThat(sequenceLastValue(tables)).as("every append won: no conflict, no deadlock, no hole").isEqualTo(ids.size() + appended.get());
        assertHeadsConsistent(tables);
    }
}
