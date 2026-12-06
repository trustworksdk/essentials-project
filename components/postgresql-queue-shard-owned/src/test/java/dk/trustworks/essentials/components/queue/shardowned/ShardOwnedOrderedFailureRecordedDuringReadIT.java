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
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ordered owner does not deliver a message again because a read of its row overlapped the delivery's handler - the
 * ordered counterpart of {@link ShardOwnedFailureRecordedDuringReadIT}.
 * <p>
 * The ordered owner keeps a message's sequence value in {@code seen} while the message is held, so a read that meets the
 * row again leaves it alone. Two paths took the value out while a read could still return the row:
 * <ul>
 *     <li>the dead-letter move, on the handler thread: a read whose snapshot predated the move returned the row once the
 *     handler had left its key, the owner took it for the dead letter resurrected (same {@code key_order} as the block)
 *     and delivered it again - counted from 0, the row gone;</li>
 *     <li>putting a due retry back at its key's head: from then on nothing remembered the row, so any read while the retry
 *     ran - no stale snapshot needed - queued it behind its own delivery, and when the handler succeeded the message was
 *     delivered a second time.</li>
 * </ul>
 * The hazard is constructed, not hoped for: the head sweep's statement is held, once it has executed, until the handler it
 * raced has returned; or a pass runs while the retry's handler is held.
 */
@Testcontainers(disabledWithoutDocker = true)
class ShardOwnedOrderedFailureRecordedDuringReadIT {

    private static final short  QUEUE_ID = 1;
    private static final int    SHARD    = 0;
    private static final String INSTANCE = "instance-1";
    private static final String KEY      = "key-1";

    @Container
    static PostgreSQLContainer postgres = LabPostgres.create();

    private HikariDataSource  dataSource;
    private ExecutorService   handlerExecutor;
    private ShardOwnedStorage storage;

    @BeforeEach
    void setUp() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(10);
        dataSource = new HikariDataSource(config);
        ShardOwnedSchema.recreate(dataSource);
        ShardOwnedSchema.registerQueue(dataSource, QUEUE_ID, 1);
        handlerExecutor = Executors.newVirtualThreadPerTaskExecutor();
        storage = new ShardOwnedStorage(dataSource, QUEUE_ID);
        try (var connection = dataSource.getConnection()) {
            storage.enqueueOrderedBatch(connection, SHARD, List.of(
                    new ShardOwnedStorage.OrderedPayload(KEY, 1L, "failing".getBytes(StandardCharsets.UTF_8), 1)));
        }
    }

    @AfterEach
    void tearDown() {
        if (handlerExecutor != null) {
            handlerExecutor.shutdownNow();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void a_message_dead_lettered_while_a_sweep_read_it_is_not_delivered_again() throws Exception {
        var metrics    = new ShardOwnerMetrics();
        var deliveries = new AtomicInteger();
        var sweepRead  = new CountDownLatch(1);
        var owner = owner(RedeliveryPolicy.fixed(Duration.ofMinutes(1), 1), metrics, attempt -> {
            awaitOrFail(sweepRead, "the head sweep to read the row");
            throw new IllegalStateException("always fails");
        }, deliveries);

        try (var connection = dataSource.getConnection()) {
            owner.onTakeover(connection);
            // The cursor read delivers the message; its handler waits for the sweep
            owner.pumpOnce(connection);
            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> deliveries.get() == 1);
            assertThat(owner.inFlight()).as("premise: its handler is still running").isEqualTo(1);

            Thread.sleep(5);
            sweepWhileTheHandlerRecordsItsFailure(owner, connection, sweepRead);
            settle(owner, connection);
        }

        assertThat(deliveries.get()).as("delivered once, not again after its dead letter").isEqualTo(1);
        assertThat(metrics.deadLettered.sum()).as("premise: the failure dead-lettered the message").isEqualTo(1L);
    }

    @Test
    void a_retried_message_dead_lettered_while_a_sweep_read_it_is_not_delivered_again() throws Exception {
        var metrics    = new ShardOwnerMetrics();
        var deliveries = new AtomicInteger();
        var sweepRead  = new CountDownLatch(1);
        var owner = owner(RedeliveryPolicy.fixed(Duration.ofMillis(50), 2), metrics, attempt -> {
            if (attempt == 2) {
                awaitOrFail(sweepRead, "the head sweep to read the row");
            }
            throw new IllegalStateException("always fails");
        }, deliveries);

        try (var connection = dataSource.getConnection()) {
            owner.onTakeover(connection);
            dispatchTheRetry(owner, connection, metrics, deliveries);

            Thread.sleep(5);
            sweepWhileTheHandlerRecordsItsFailure(owner, connection, sweepRead);
            settle(owner, connection);
        }

        assertThat(deliveries.get()).as("delivered twice, not again after its dead letter").isEqualTo(2);
        assertThat(metrics.deadLettered.sum()).as("premise: the second failure dead-lettered the message").isEqualTo(1L);
    }

    @Test
    void a_retried_message_read_while_its_handler_runs_is_not_delivered_again_once_it_succeeds() throws Exception {
        var metrics        = new ShardOwnerMetrics();
        var deliveries     = new AtomicInteger();
        var releaseHandler = new CountDownLatch(1);
        var owner = owner(RedeliveryPolicy.fixed(Duration.ofMillis(50), 3), metrics, attempt -> {
            if (attempt == 1) {
                throw new IllegalStateException("fails once");
            }
            awaitOrFail(releaseHandler, "the test to release the handler");
        }, deliveries);

        try (var connection = dataSource.getConnection()) {
            owner.onTakeover(connection);
            dispatchTheRetry(owner, connection, metrics, deliveries);

            // A pass while the retry's handler runs: its reads meet the row, which is still in the table and visible
            var sweepsBefore = metrics.headSweeps.sum();
            Thread.sleep(5);
            owner.pumpOnce(connection);
            assertThat(metrics.headSweeps.sum()).as("premise: the pass ran the head sweep").isGreaterThan(sweepsBefore);
            assertThat(owner.inFlight()).as("premise: the retry's handler is still running").isEqualTo(1);

            releaseHandler.countDown();
            settle(owner, connection);
        }

        assertThat(deliveries.get()).as("delivered twice: the failure and the retry that succeeded").isEqualTo(2);
        assertThat(metrics.delivered.sum()).as("premise: the retry succeeded").isEqualTo(1L);
    }

    /**
     * Pins that the ordered lane never had the unordered lane's backoff skip: the message stays known while it waits out its
     * retry, so a sweep that read it during the failure leaves it to the retry.
     */
    @Test
    void a_message_whose_retry_was_scheduled_while_a_sweep_read_it_waits_out_its_backoff() throws Exception {
        var metrics    = new ShardOwnerMetrics();
        var deliveries = new AtomicInteger();
        var sweepRead  = new CountDownLatch(1);
        var owner = owner(RedeliveryPolicy.fixed(Duration.ofMinutes(1), 3), metrics, attempt -> {
            awaitOrFail(sweepRead, "the head sweep to read the row");
            throw new IllegalStateException("always fails");
        }, deliveries);

        try (var connection = dataSource.getConnection()) {
            owner.onTakeover(connection);
            owner.pumpOnce(connection);
            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> deliveries.get() == 1);

            Thread.sleep(5);
            sweepWhileTheHandlerRecordsItsFailure(owner, connection, sweepRead);
            settle(owner, connection);
        }

        assertThat(deliveries.get()).as("not redelivered before its backoff has passed").isEqualTo(1);
        assertThat(metrics.retriesScheduled.sum()).as("premise: the failure scheduled a retry").isEqualTo(1L);
        assertThat(storedAttempts()).as("one attempt, not a second one without the backoff").isEqualTo(1);
    }

    private interface Attempt {
        void handle(int attempt);
    }

    private OrderedShardOwner owner(RedeliveryPolicy policy, ShardOwnerMetrics metrics, Attempt attempt, AtomicInteger deliveries) throws SQLException {
        var grant = storage.acquireLeaseGrant("ordered", SHARD, INSTANCE, Duration.ofSeconds(30).toMillis()).orElseThrow();
        var settings = ShardOwnerSettings.builder()
                                         .setSweepInterval(Duration.ofMillis(1))
                                         .build();
        return new OrderedShardOwner(storage, SHARD, grant.fence(), settings,
                                     (messageId, key, payload, payloadType) -> attempt.handle(deliveries.incrementAndGet()),
                                     metrics, policy, INSTANCE, new ShardWakeup(), new HandlerDispatch(handlerExecutor, 8),
                                     grant.previousOwnerReleased());
    }

    /**
     * Deliver the message, let its first attempt fail, and run passes until its retry - due at once - is in its handler.
     */
    private static void dispatchTheRetry(OrderedShardOwner owner, Connection connection, ShardOwnerMetrics metrics,
                                         AtomicInteger deliveries) throws Exception {
        owner.pumpOnce(connection);
        Awaitility.await().atMost(Duration.ofSeconds(10))
                  .until(() -> metrics.retriesScheduled.sum() == 1 && owner.inFlight() == 0);
        // Past the backoff by both clocks: the memory schedule and the row's visible_at
        Thread.sleep(200);
        Awaitility.await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(10)).until(() -> {
            owner.pumpOnce(connection);
            return deliveries.get() == 2;
        });
        assertThat(owner.inFlight()).as("premise: the retry's handler is still running").isEqualTo(1);
    }

    /**
     * Run a pass whose head sweep reads the row while its handler runs, and goes on with what it read only once that handler
     * has recorded its failure and left its key.
     */
    private static void sweepWhileTheHandlerRecordsItsFailure(OrderedShardOwner owner, Connection connection,
                                                              CountDownLatch sweepRead) throws SQLException {
        var swept = new AtomicBoolean();
        owner.pumpOnce(holdingTheSweep(connection, () -> {
            swept.set(true);
            sweepRead.countDown();
            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> owner.inFlight() == 0);
        }));
        assertThat(swept).as("premise: the pass ran the head sweep").isTrue();
    }

    /**
     * Run a few more passes and give anything they delivered time to run.
     */
    private static void settle(OrderedShardOwner owner, Connection connection) throws Exception {
        for (var pass = 0; pass < 3; pass++) {
            owner.pumpOnce(connection);
            Thread.sleep(20);
        }
        Awaitility.await().pollDelay(Duration.ofMillis(200)).atMost(Duration.ofSeconds(10)).until(() -> owner.inFlight() == 0);
    }

    /**
     * {@code connection}, whose head sweep statement runs {@code afterExecute} once it has executed (its snapshot taken
     * and its rows fetched) and before its rows are handed back.
     */
    private static Connection holdingTheSweep(Connection connection, Runnable afterExecute) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            var result = invoke(connection, method, args);
            if ("prepareStatement".equals(method.getName()) && args != null && args[0] instanceof String sql
                    && sql.contains("min(visible_at) - now()") && sql.contains(ShardOwnedSchema.ORDERED_TABLE)) {
                var statement = (PreparedStatement) result;
                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                                              (statementProxy, statementMethod, statementArgs) -> {
                                                  var statementResult = invoke(statement, statementMethod, statementArgs);
                                                  if ("executeQuery".equals(statementMethod.getName())) {
                                                      afterExecute.run();
                                                  }
                                                  return statementResult;
                                              });
            }
            return result;
        });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static void awaitOrFail(CountDownLatch latch, String what) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for " + what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for " + what, e);
        }
    }

    private int storedAttempts() throws Exception {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var resultSet = statement.executeQuery("SELECT coalesce(max(attempts), 0) FROM " + ShardOwnedSchema.ORDERED_TABLE)) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }
}
