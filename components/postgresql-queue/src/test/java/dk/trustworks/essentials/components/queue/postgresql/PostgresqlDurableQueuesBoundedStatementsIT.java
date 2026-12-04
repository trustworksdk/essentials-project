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

import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import org.awaitility.Awaitility;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The stuck-message reset and {@code purgeQueue} run in bounded chunks against a real PostgreSQL: the chunk SQL is
 * valid, a reset takes back at most one chunk per run, skips a row another transaction holds instead of waiting for
 * it, and a purge outside a unit of work deletes everything across several chunks.
 */
@Testcontainers
class PostgresqlDurableQueuesBoundedStatementsIT {
    private static final String    QUEUE_TABLE = "bounded_statements_queue";
    private static final QueueName QUEUE       = QueueName.of("BoundedQueue");
    private static final QueueName OTHER_QUEUE = QueueName.of("OtherBoundedQueue");
    private static final int       CHUNK_SIZE  = 10;
    private static final int       MESSAGES    = 25;

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = EssentialsTestContainers.postgres("bounded-statements-db");

    private Jdbi                    jdbi;
    private JdbiUnitOfWorkFactory   unitOfWorkFactory;
    private PostgresqlDurableQueues durableQueues;

    @BeforeEach
    void setUp() {
        jdbi = Jdbi.create(postgreSQLContainer.getJdbcUrl(), postgreSQLContainer.getUsername(), postgreSQLContainer.getPassword());
        unitOfWorkFactory = new JdbiUnitOfWorkFactory(jdbi);
        durableQueues = PostgresqlDurableQueues.builder()
                                               .setUnitOfWorkFactory(unitOfWorkFactory)
                                               .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                               .setSharedQueueTableName(QUEUE_TABLE)
                                               .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                               .build();
        durableQueues.start();
        durableQueues.purgeQueue(QUEUE);
        durableQueues.purgeQueue(OTHER_QUEUE);
        durableQueues.setStuckMessageResetChunkSize(CHUNK_SIZE);
        durableQueues.setPurgeQueueChunkSize(CHUNK_SIZE);
    }

    @AfterEach
    void tearDown() {
        durableQueues.stop();
    }

    @Test
    void purge_outside_a_unit_of_work_deletes_every_message_across_chunks() {
        queueMessages(QUEUE, MESSAGES);
        queueMessages(OTHER_QUEUE, 3);

        assertThat(durableQueues.purgeQueue(QUEUE)).isEqualTo(MESSAGES);

        assertThat(durableQueues.getTotalMessagesQueuedFor(QUEUE)).isZero();
        assertThat(durableQueues.getTotalMessagesQueuedFor(OTHER_QUEUE)).isEqualTo(3);
    }

    /**
     * The chunks only delete messages added no later than the purge's start: messages queued while it runs are kept,
     * and the purge ends however fast producers keep queueing
     */
    @Test
    void purge_keeps_messages_queued_while_it_runs_and_ends() throws Exception {
        var existing = 500;
        queueMessages(QUEUE, existing);

        var purge = CompletableFuture.supplyAsync(() -> durableQueues.purgeQueue(QUEUE));
        // Wait for the first chunk to commit: the purge's start instant is taken before it
        Awaitility.waitAtMost(Duration.ofSeconds(10)).until(() -> purge.isDone() || durableQueues.getTotalMessagesQueuedFor(QUEUE) < existing);
        var queuedDuringPurge = 0;
        while (!purge.isDone() || queuedDuringPurge < 20) {
            queueMessages(QUEUE, 1);
            queuedDuringPurge++;
        }

        assertThat(purge.get(10, TimeUnit.SECONDS)).isEqualTo(existing);
        assertThat(durableQueues.getTotalMessagesQueuedFor(QUEUE)).isEqualTo(queuedDuringPurge);
    }

    @Test
    void purge_inside_a_unit_of_work_rolls_back_with_it() {
        queueMessages(QUEUE, MESSAGES);

        var uow = unitOfWorkFactory.getOrCreateNewUnitOfWork();
        int purged;
        try {
            purged = durableQueues.purgeQueue(QUEUE);
        } finally {
            // Never left bound to the test thread, whatever purgeQueue did
            uow.rollback();
        }
        assertThat(purged).isEqualTo(MESSAGES);

        assertThat(durableQueues.getTotalMessagesQueuedFor(QUEUE)).isEqualTo(MESSAGES);
    }

    @Test
    void a_stuck_message_reset_takes_back_one_chunk_per_run_until_a_partial_chunk() {
        queueMessages(QUEUE, MESSAGES);
        markAllAsStuck(QUEUE);

        assertThat(resetOnce()).isEqualTo(CHUNK_SIZE);
        assertThat(resetOnce()).isEqualTo(CHUNK_SIZE);
        assertThat(resetOnce()).isEqualTo(MESSAGES - 2 * CHUNK_SIZE);
        assertThat(stuckCount(QUEUE)).isZero();

        // The partial chunk advanced the throttle: newly stuck messages wait for the next timeout
        markAllAsStuck(QUEUE);
        assertThat(resetOnce()).isZero();
        assertThat(stuckCount(QUEUE)).isEqualTo(MESSAGES);
    }

    @Test
    void a_multi_queue_stuck_message_reset_takes_back_one_chunk_per_run() {
        queueMessages(QUEUE, MESSAGES);
        queueMessages(OTHER_QUEUE, MESSAGES);
        markAllAsStuck(QUEUE);
        markAllAsStuck(OTHER_QUEUE);

        var queues = List.of(QUEUE, OTHER_QUEUE);
        for (int run = 0; run < 2 * MESSAGES / CHUNK_SIZE; run++) {
            unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.resetMessagesStuckBeingDeliveredAcrossMultipleQueues(queues));
            assertThat(stuckCount(QUEUE) + stuckCount(OTHER_QUEUE)).isEqualTo(2 * MESSAGES - (run + 1) * CHUNK_SIZE);
        }
        unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.resetMessagesStuckBeingDeliveredAcrossMultipleQueues(queues));
        assertThat(stuckCount(QUEUE) + stuckCount(OTHER_QUEUE)).isZero();
    }

    /**
     * A row locked by another transaction - an acknowledgement, or the claim heartbeat refreshing {@code delivery_ts} -
     * is skipped, not waited for
     */
    @Test
    // A reset that waited for the lock would wait forever: the lock is held by this very thread. Fail instead of hanging
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void a_stuck_message_reset_skips_a_row_another_transaction_holds() {
        queueMessages(QUEUE, 3);
        markAllAsStuck(QUEUE);
        var lockedId = jdbi.withHandle(h -> h.createQuery("SELECT id FROM " + QUEUE_TABLE + " WHERE queue_name = :q LIMIT 1")
                                             .bind("q", QUEUE.toString()).mapTo(String.class).one());

        try (var locker = jdbi.open()) {
            locker.begin();
            locker.createQuery("SELECT id FROM " + QUEUE_TABLE + " WHERE id = :id FOR UPDATE").bind("id", lockedId).mapTo(String.class).one();

            assertThat(resetOnce()).isEqualTo(2);

            locker.rollback();
        }
        assertThat(stuckCount(QUEUE)).isEqualTo(1);
    }

    private int resetOnce() {
        var before = stuckCount(QUEUE);
        unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.resetMessagesStuckBeingDelivered(QUEUE));
        return before - stuckCount(QUEUE);
    }

    private void queueMessages(QueueName queueName, int count) {
        unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.queueMessages(queueName,
                                                                            IntStream.range(0, count).mapToObj(i -> Message.of("payload-" + i)).toList()));
    }

    private void markAllAsStuck(QueueName queueName) {
        jdbi.useHandle(h -> h.createUpdate("UPDATE " + QUEUE_TABLE + " SET is_being_delivered = TRUE, next_delivery_ts = NULL, delivery_ts = :old WHERE queue_name = :q")
                             .bind("old", OffsetDateTime.now().minusHours(1))
                             .bind("q", queueName.toString())
                             .execute());
    }

    private int stuckCount(QueueName queueName) {
        return jdbi.withHandle(h -> h.createQuery("SELECT count(*) FROM " + QUEUE_TABLE + " WHERE queue_name = :q AND is_being_delivered")
                                     .bind("q", queueName.toString()).mapTo(Integer.class).one());
    }
}
