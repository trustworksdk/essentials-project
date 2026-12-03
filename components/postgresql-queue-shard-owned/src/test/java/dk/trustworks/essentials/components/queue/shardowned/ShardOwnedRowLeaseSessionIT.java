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

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.queue.shardowned.spi.*;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Pull sessions at message and batch granularity — the scopes that take individual rows rather than
 * whole shards, and so leave the rest of the shard to everybody else.
 * <p>
 * The row lease has to do three things, and each is asserted here rather than argued: hide a claimed
 * row from the shard's owner, hand it back on its own when the session stops renewing, and refuse an
 * acknowledgement from a session whose lease has lapsed.
 */
@Testcontainers(disabledWithoutDocker = true)
class ShardOwnedRowLeaseSessionIT {

    private static final short QUEUE_ID    = 1;
    private static final int   SHARD_COUNT = 4;

    @Container
    static PostgreSQLContainer postgres = LabPostgres.create();

    private HikariDataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(40);
        dataSource = new HikariDataSource(config);
        ShardOwnedSchema.recreate(dataSource);
        ShardOwnedSchema.registerQueue(dataSource, QUEUE_ID, SHARD_COUNT);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    private MessageQueue queue(String instanceId) {
        return new PostgresqlMessageQueue(dataSource, QUEUE_ID, SHARD_COUNT, instanceId);
    }

    private String lastErrorOf(MessageId id) throws Exception {
        return SingleRowQueries.queryForString(dataSource, "Reading the stored last error of " + id,
                                               "SELECT last_error FROM " + ShardOwnedSchema.UNORDERED_TABLE + " WHERE queue_id = ? AND shard = ? AND seq = ?",
                                               QUEUE_ID, id.shard(), id.sequence());
    }

    private List<Message> messages(int count, String prefix) {
        var messages = new ArrayList<Message>();
        for (var index = 0; index < count; index++) {
            messages.add(Message.of((prefix + index).getBytes(StandardCharsets.UTF_8), 1));
        }
        return messages;
    }

    @Test
    void message_scope_hands_out_one_message_at_a_time_and_batch_scope_hands_out_many() throws Exception {
        try (var queue = queue("row-1")) {
            queue.enqueue(messages(12, "m-"));

            try (var single = queue.openSession(SessionScope.MESSAGE, Duration.ofSeconds(30))) {
                assertThat(single.poll(10))
                        .as("MESSAGE scope must never hand out more than the one message being worked on")
                        .hasSize(1);
            }
            try (var batch = queue.openSession(SessionScope.BATCH, Duration.ofSeconds(30))) {
                var pulled = new ArrayList<QueueSession.PulledMessage>();
                for (var attempt = 0; attempt < 20 && pulled.size() < 12; attempt++) {
                    pulled.addAll(batch.poll(12 - pulled.size()));
                }
                assertThat(pulled).hasSize(12);
                assertThat(batch.acknowledge(pulled.stream().map(QueueSession.PulledMessage::id).toList())).isTrue();
            }
            assertThat(queue.depth().total()).isZero();
        }
    }

    /**
     * Two sessions on the same shards must not both be handed the same row. This is the property that
     * makes several pullers possible at all, and it is the one {@code SKIP LOCKED} in the claim is
     * there for.
     */
    @Test
    void two_sessions_pulling_at_once_never_receive_the_same_message() throws Exception {
        var total = 400;
        try (var queue = queue("row-2")) {
            queue.enqueue(messages(total, "p-"));

            // Keyed by the whole MessageId. Sequences are per (queue, shard), so seq 1 exists in
            // every shard and deduping on the sequence alone counts distinct messages as
            // duplicates the moment an enqueue spreads across more than one shard.
            var seen  = ConcurrentHashMap.<MessageId>newKeySet();
            var dupes = new java.util.concurrent.atomic.AtomicInteger();
            var pool  = Executors.newFixedThreadPool(4);
            var done  = new CountDownLatch(4);
            for (var worker = 0; worker < 4; worker++) {
                pool.submit(() -> {
                    try (var session = queue.openSession(SessionScope.BATCH, Duration.ofSeconds(60))) {
                        for (var attempt = 0; attempt < 200 && seen.size() < total; attempt++) {
                            var pulled = session.poll(7);
                            for (var message : pulled) {
                                if (!seen.add(message.id())) {
                                    dupes.incrementAndGet();
                                }
                            }
                            session.acknowledge(pulled.stream().map(QueueSession.PulledMessage::id).toList());
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertThat(done.await(90, TimeUnit.SECONDS)).isTrue();
            pool.shutdownNow();

            assertThat(dupes.get()).as("two sessions must never be handed the same row").isZero();
            assertThat(seen).hasSize(total);
            assertThat(queue.depth().total()).isZero();
        }
    }

    /**
     * The crash case, which is what the expiry exists for. A session that stops renewing must not
     * strand the messages it was holding — and must not be able to acknowledge them afterwards, since
     * by then they belong to whoever picked them up.
     */
    @Test
    void a_lapsed_session_hands_its_messages_back_and_can_no_longer_acknowledge_them() throws Exception {
        try (var queue = queue("row-3")) {
            queue.enqueue(messages(5, "lapse-"));

            // The lease has to outlast everything up to the "consumer sees nothing" assertion below: the
            // polls, the consumer acquiring its shards and the 500 ms settle. 700 ms did not on a loaded
            // build (parallel reactor) - the lease lapsed first and the consumer was handed every row.
            var session = queue.openSession(SessionScope.BATCH, Duration.ofSeconds(5));
            var pulled = new ArrayList<QueueSession.PulledMessage>();
            for (var attempt = 0; attempt < 20 && pulled.size() < 5; attempt++) {
                pulled.addAll(session.poll(5 - pulled.size()));
            }
            assertThat(pulled).hasSize(5);

            // While the lease is live the rows are the session's, so a consumer sees nothing.
            var delivered = ConcurrentHashMap.<String>newKeySet();
            try (var consumer = queue("row-3-consumer")) {
                var subscription = consumer.consume(
                        (messageId, key, payload, payloadType) -> delivered.add(new String(payload, StandardCharsets.UTF_8)),
                        ConsumerOptions.defaults());
                // Wait for the consumer to actually be owning shards before concluding it saw
                // nothing — otherwise this asserts that a consumer which had not started yet
                // delivered nothing, which is true of any code at all.
                Awaitility.await().atMost(Duration.ofSeconds(20))
                          .until(() -> subscription.shardsHeld() > 0);
                Thread.sleep(500L);
                assertThat(delivered).as("a consumer must not see rows a live session holds").isEmpty();

                // Stop renewing. The lease lapses on its own and the rows come back — no coordination,
                // no clean-up, nothing the dead session had to do on its way out.
                Awaitility.await().atMost(Duration.ofSeconds(30))
                          .untilAsserted(() -> assertThat(delivered).hasSize(5));
                subscription.close();
            }

            assertThat(session.acknowledge(pulled.stream().map(QueueSession.PulledMessage::id).toList()))
                    .as("a lapsed session must not delete work that has since been redelivered")
                    .isFalse();
            session.close();
        }
    }

    @Test
    void a_live_session_can_extend_and_fail_hands_a_message_straight_back() throws Exception {
        try (var queue = queue("row-4")) {
            queue.enqueue(messages(3, "x-"));

            try (var session = queue.openSession(SessionScope.BATCH, Duration.ofSeconds(2))) {
                var pulled = new ArrayList<QueueSession.PulledMessage>();
                for (var attempt = 0; attempt < 20 && pulled.size() < 3; attempt++) {
                    pulled.addAll(session.poll(3 - pulled.size()));
                }
                assertThat(pulled).hasSize(3);
                assertThat(session.extendLease()).isTrue();

                session.fail(pulled.getFirst().id(), new IllegalStateException("nope"));
                // Handed back rather than held hidden until the lease lapses: another session sees it
                // immediately.
                try (var other = queue.openSession(SessionScope.BATCH, Duration.ofSeconds(10))) {
                    var again = new ArrayList<QueueSession.PulledMessage>();
                    for (var attempt = 0; attempt < 20 && again.isEmpty(); attempt++) {
                        again.addAll(other.poll(5));
                    }
                    assertThat(again).as("a failed message must be available again at once").hasSize(1);
                    assertThat(again.getFirst().id().sequence()).isEqualTo(pulled.getFirst().id().sequence());
                    assertThat(again.getFirst().attempts()).isEqualTo(1);

                    // A second failure counts on the stored count. It used to write 1, so a message failed
                    // through sessions never used up its budget
                    other.fail(again.getFirst().id(), new IllegalStateException("nope again"));
                    var third = new ArrayList<QueueSession.PulledMessage>();
                    for (var attempt = 0; attempt < 20 && third.isEmpty(); attempt++) {
                        third.addAll(other.poll(5));
                    }
                    assertThat(third).hasSize(1);
                    assertThat(third.getFirst().attempts()).isEqualTo(2);
                }

                assertThat(lastErrorOf(pulled.getFirst().id()))
                        .as("the error of the latest failure is kept on the live row")
                        .isEqualTo("java.lang.IllegalStateException: nope again");
                assertThat(queue.lastError(pulled.getFirst().id()))
                        .as("the by-id lookup reads the stored error")
                        .contains("java.lang.IllegalStateException: nope again");
                assertThat(queue.lastError(pulled.get(1).id()))
                        .as("a message that has not failed has no error")
                        .isEmpty();
                var unknown = pulled.get(1).id();
                assertThat(queue.lastError(new MessageId(unknown.lane(), unknown.shard(), unknown.sequence() + 1_000_000)))
                        .as("an unknown id has no error")
                        .isEmpty();

                assertThat(session.acknowledge(pulled.subList(1, 3).stream()
                                                     .map(QueueSession.PulledMessage::id).toList())).isTrue();
            }
        }
    }

    /**
     * A failure without a cause leaves the stored {@code last_error} alone, so - like {@code scheduleRetry} - the statement
     * must not name the column at all: a table without it (a schema managed outside the harness, or validate mode before
     * the column was added) must still count and hand back the message
     */
    @Test
    void fail_without_a_cause_does_not_need_the_last_error_column() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + ShardOwnedSchema.UNORDERED_TABLE + " DROP COLUMN last_error");
        }
        try (var queue = queue("row-5")) {
            queue.enqueue(messages(1, "y-"));

            try (var session = queue.openSession(SessionScope.MESSAGE, Duration.ofSeconds(10))) {
                var pulled = new ArrayList<QueueSession.PulledMessage>();
                for (var attempt = 0; attempt < 20 && pulled.isEmpty(); attempt++) {
                    pulled.addAll(session.poll(1));
                }
                assertThat(pulled).hasSize(1);

                assertThatNoException().isThrownBy(() -> session.fail(pulled.getFirst().id(), null));

                try (var other = queue.openSession(SessionScope.MESSAGE, Duration.ofSeconds(10))) {
                    var again = new ArrayList<QueueSession.PulledMessage>();
                    for (var attempt = 0; attempt < 20 && again.isEmpty(); attempt++) {
                        again.addAll(other.poll(1));
                    }
                    assertThat(again).as("the failure was counted and the message handed back").hasSize(1);
                    assertThat(again.getFirst().attempts()).isEqualTo(1);
                }
            }
        }
    }

}
