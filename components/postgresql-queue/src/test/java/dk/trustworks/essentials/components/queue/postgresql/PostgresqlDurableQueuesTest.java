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

import dk.trustworks.essentials.components.foundation.json.JSONSerializer;
import dk.trustworks.essentials.components.foundation.lifecycle.ShutdownContext;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.postgresql.*;
import dk.trustworks.essentials.components.foundation.schema.SchemaOwnership;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.*;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;

import java.sql.*;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostgresqlDurableQueuesTest {

    @Test
    void initializeWithDefaultTableName() {
        var durableQueues = PostgresqlDurableQueues.builder()
                                           .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                           .setJsonSerializer(mock(JSONSerializer.class))
                                           .setSharedQueueTableName(PostgresqlDurableQueues.DEFAULT_DURABLE_QUEUES_TABLE_NAME)
                                           .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                           .build();
        assertThat(durableQueues.getSharedQueueTableName()).isEqualTo(PostgresqlDurableQueues.DEFAULT_DURABLE_QUEUES_TABLE_NAME);
    }

    @Test
    void the_consumer_stop_timeout_defaults_to_ten_seconds_and_never_exceeds_what_is_left_of_a_shutdown() {
        var durableQueues = PostgresqlDurableQueues.builder()
                                                   .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                                   .setJsonSerializer(mock(JSONSerializer.class))
                                                   .build();
        assertThat(durableQueues.consumerStopTimeout()).isEqualTo(DurableQueues.DEFAULT_CONSUMER_STOP_TIMEOUT).isEqualTo(Duration.ofSeconds(10));

        durableQueues.setConsumerStopTimeout(Duration.ofSeconds(20));
        assertThat(durableQueues.consumerStopTimeout()).isEqualTo(Duration.ofSeconds(20));

        durableQueues.shutdownStarting(ShutdownContext.startingNow(Duration.ofSeconds(5)));
        assertThat(durableQueues.consumerStopTimeout()).isLessThanOrEqualTo(Duration.ofSeconds(5)).isGreaterThan(Duration.ofSeconds(4));

        durableQueues.shutdownStarting(ShutdownContext.startingNow(Duration.ZERO));
        assertThat(durableQueues.consumerStopTimeout()).as("a used-up shutdown budget interrupts at once").isZero();
    }

    @Test
    void initializeWithOverriddenTableName() {
        var overriddenTableName = "overridden_table_name";
        var durableQueues = PostgresqlDurableQueues.builder()
                                           .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                           .setJsonSerializer(mock(JSONSerializer.class))
                                           .setSharedQueueTableName(overriddenTableName)
                                           .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                           .build();
        assertThat(durableQueues.getSharedQueueTableName()).isEqualTo(overriddenTableName);
    }

    /**
     * The stuck-message reset takes back claims at least one timeout old and runs at most once per timeout, so a claim
     * made just after a reset is taken back by the one after the next: up to two timeouts unserved. A handler may
     * still be overrun after one timeout - unless the opt-in claim heartbeat is enabled on its instance
     * ({@code setMaxClaimRefreshDuration(d)}): then its claim is refreshed for up to {@code d}, and only then may it be
     * overrun. The heartbeat is off by default.
     */
    @Test
    void a_dead_consumers_message_stays_unserved_for_up_to_two_message_handling_timeouts() {
        try (var durableQueues = PostgresqlDurableQueues.builder()
                                                        .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                                        .setJsonSerializer(mock(JSONSerializer.class))
                                                        .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                                        .build()) {
            assertThat(durableQueues.maxUnservedAfterInstanceLoss()).contains(Duration.ofSeconds(60));
            // The claim heartbeat is opt-in: off by default, so the plain timeout
            assertThat(durableQueues.claimHeartbeat().isEnabled()).isFalse();
            assertThat(durableQueues.messageHandlingTimeout()).contains(Duration.ofSeconds(30));
        }
    }

    @Test
    void the_claim_heartbeat_runs_every_third_of_the_timeout_and_its_maximum_is_configurable() {
        try (var durableQueues = PostgresqlDurableQueues.builder()
                                                        .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                                        .setJsonSerializer(mock(JSONSerializer.class))
                                                        .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                                        .setMaxClaimRefreshDuration(Duration.ofSeconds(90))
                                                        .build()) {
            assertThat(durableQueues.claimHeartbeat().interval()).isEqualTo(Duration.ofSeconds(10));
            assertThat(durableQueues.claimHeartbeat().maxRefreshDuration()).isEqualTo(Duration.ofSeconds(90));
            assertThat(durableQueues.messageHandlingTimeout()).contains(Duration.ofSeconds(90));
        }
        try (var durableQueues = PostgresqlDurableQueues.builder()
                                                        .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                                        .setJsonSerializer(mock(JSONSerializer.class))
                                                        .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                                        .setMaxClaimRefreshDuration(Duration.ZERO)
                                                        .build()) {
            assertThat(durableQueues.claimHeartbeat().isEnabled()).isFalse();
            assertThat(durableQueues.messageHandlingTimeout()).contains(Duration.ofSeconds(30));
        }
    }

    @Test
    void initializeWithInvalidOverriddenTableName() {
        assertThatThrownBy(() ->
                                   PostgresqlDurableQueues.builder()
                                           .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                           .setJsonSerializer(mock(JSONSerializer.class))
                                           .setSharedQueueTableName("where")
                                           .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                           .build())
                .isInstanceOf(InvalidTableOrColumnNameException.class);

        assertThatThrownBy(() ->
                                   PostgresqlDurableQueues.builder()
                                           .setUnitOfWorkFactory(mock(HandleAwareUnitOfWorkFactory.class))
                                           .setJsonSerializer(mock(JSONSerializer.class))
                                           .setSharedQueueTableName("OR 1=1")
                                           .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                           .build())
                .isInstanceOf(InvalidTableOrColumnNameException.class);
    }

    // ---- Bounded stuck-message reset and purge (plan step 4) ----
    // Real Jdbi and JdbiUnitOfWorkFactory on a mocked JDBC connection: no database, but the production statements,
    // bindings and transactions run as they do against PostgreSQL

    private static final QueueName QUEUE = QueueName.of("BoundedQueue");

    private final Connection        connection = mock(Connection.class);
    private final PreparedStatement statement  = mock(PreparedStatement.class);
    private final List<String>      statements = new ArrayList<>();
    private JdbiUnitOfWorkFactory   unitOfWorkFactory;

    private PostgresqlDurableQueues durableQueuesOnMockedConnection(Integer... updateCounts) throws SQLException {
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            statements.add(invocation.getArgument(0));
            return statement;
        });
        when(connection.prepareStatement(anyString(), anyInt(), anyInt())).thenAnswer(invocation -> {
            statements.add(invocation.getArgument(0));
            return statement;
        });
        when(statement.execute()).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(updateCounts[0], Arrays.copyOfRange(updateCounts, 1, updateCounts.length));
        unitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(() -> connection));
        var durableQueues = PostgresqlDurableQueues.builder()
                                                   .setUnitOfWorkFactory(unitOfWorkFactory)
                                                   .setJsonSerializer(mock(JSONSerializer.class))
                                                   .setMessageHandlingTimeout(Duration.ofSeconds(30))
                                                   .setSchemaOwnership(SchemaOwnership.HARNESS)
                                                   .build();
        clearInvocations(connection); // count only the transactions the test itself causes
        return durableQueues;
    }

    private long statementsMatching(String sql) {
        return statements.stream().filter(executed -> executed.replaceAll("\\s+", " ").contains(sql.replaceAll("\\s+", " ").replaceAll(":\\w+", "?").trim())).count();
    }

    @Test
    void a_stuck_message_reset_that_takes_back_a_full_chunk_runs_again_on_the_next_poll() throws SQLException {
        var durableQueues = durableQueuesOnMockedConnection(2, 2, 1);
        durableQueues.setStuckMessageResetChunkSize(2);

        for (int poll = 0; poll < 5; poll++) { // full, full, partial (done until the next timeout), throttled, throttled
            unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.resetMessagesStuckBeingDelivered(QUEUE));
        }

        assertThat(statements).hasSize(3);
        assertThat(statementsMatching(durableQueues.getDurableQueuesSql().getResetMessagesStuckBeingDeliveredChunkSql())).isEqualTo(3);
        verify(statement, times(3)).setInt(anyInt(), eq(2));
    }

    @Test
    void a_multi_queue_stuck_message_reset_that_takes_back_a_full_chunk_runs_again_on_the_next_poll() throws SQLException {
        var durableQueues = durableQueuesOnMockedConnection(3, 0);
        durableQueues.setStuckMessageResetChunkSize(3);
        var queues = List.of(QUEUE, QueueName.of("OtherQueue"));

        for (int poll = 0; poll < 3; poll++) { // full, nothing (done until the next timeout), throttled
            unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.resetMessagesStuckBeingDeliveredAcrossMultipleQueues(queues));
        }

        assertThat(statements).hasSize(2);
        assertThat(statements).allMatch(sql -> sql.contains("queue_name IN (") && sql.contains("FOR UPDATE SKIP LOCKED"));
        verify(statement, times(2)).setInt(anyInt(), eq(3));
    }

    @Test
    void a_reset_that_finds_nothing_stuck_costs_one_statement_per_message_handling_timeout() throws SQLException {
        var durableQueues = durableQueuesOnMockedConnection(0);

        for (int poll = 0; poll < 10; poll++) {
            unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.resetMessagesStuckBeingDelivered(QUEUE));
        }

        assertThat(statements).hasSize(1);
        verify(statement).setInt(anyInt(), eq(PostgresqlDurableQueues.DEFAULT_STUCK_MESSAGE_RESET_CHUNK_SIZE));
    }

    @Test
    void purge_outside_a_unit_of_work_deletes_in_chunks_each_in_its_own_transaction_until_one_deletes_nothing() throws SQLException {
        // 1 is a partial chunk but not the end: a row acknowledged meanwhile shrinks a chunk too
        var durableQueues = durableQueuesOnMockedConnection(2, 1, 2, 0);
        durableQueues.setPurgeQueueChunkSize(2);

        assertThat(durableQueues.purgeQueue(QUEUE)).isEqualTo(5);

        assertThat(statements).hasSize(4);
        assertThat(statementsMatching(durableQueues.getDurableQueuesSql().getPurgeQueueChunkSql())).isEqualTo(4);
        verify(connection, times(4)).commit();
    }

    @Test
    void purge_inside_a_callers_unit_of_work_stays_one_statement_atomic_with_it() throws SQLException {
        var durableQueues = durableQueuesOnMockedConnection(7);
        durableQueues.setPurgeQueueChunkSize(2);

        var purged = unitOfWorkFactory.withUnitOfWork(() -> durableQueues.purgeQueue(QUEUE));

        assertThat(purged).isEqualTo(7);
        assertThat(statements).containsExactly(durableQueues.getDurableQueuesSql().getPurgeQueueSql().replace(":queueName", "?"));
        verify(connection, times(1)).commit();
    }
}
