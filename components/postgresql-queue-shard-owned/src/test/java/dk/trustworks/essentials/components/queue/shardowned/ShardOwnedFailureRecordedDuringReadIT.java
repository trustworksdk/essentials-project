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
 * A row the unordered owner read while that row's handler was still recording its failure is not delivered again once the
 * handler has returned.
 * <p>
 * The owner's reads run on its pump thread and its handlers on the handler executor, and a handler records its failure -
 * a retry pushing {@code visible_at} out, or the dead-letter move - inside its in-flight slot, so a read that sees the slot
 * taken leaves the row alone. A read whose snapshot was taken before that write committed still returns the row as it was
 * (visible, still in the table), and when the handler had left its slot by the time the pump got to the row, nothing in
 * memory said it had just been delivered: it was delivered again. The memory retry and the row's {@code visible_at} come
 * due together by construction, so a pass that dispatched the retry and then ran the head sweep had that sweep read the row
 * while its handler ran. A failure on the last attempt then delivered a dead-lettered message once more, counted from 0
 * because the row was gone; an earlier one burned the next attempt with no backoff.
 * <p>
 * The hazard is constructed, not hoped for: the head sweep's statement is held, once it has executed, until the handler it
 * raced has returned.
 */
@Testcontainers(disabledWithoutDocker = true)
class ShardOwnedFailureRecordedDuringReadIT {

    private static final short  QUEUE_ID = 1;
    private static final int    SHARD    = 0;
    private static final String INSTANCE = "instance-1";

    @Container
    static PostgreSQLContainer postgres = LabPostgres.create();

    private HikariDataSource dataSource;
    private ExecutorService  handlerExecutor;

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
        var outcome = raceTheSweepAgainstAFailure(RedeliveryPolicy.fixed(Duration.ofMinutes(1), 1));

        assertThat(outcome.deliveries()).as("delivered once, not again after its dead letter").isEqualTo(1);
        assertThat(outcome.metrics().deadLettered.sum()).as("premise: the failure dead-lettered the message").isEqualTo(1L);
    }

    @Test
    void a_message_whose_retry_was_scheduled_while_a_sweep_read_it_waits_out_its_backoff() throws Exception {
        var outcome = raceTheSweepAgainstAFailure(RedeliveryPolicy.fixed(Duration.ofMinutes(1), 3));

        assertThat(outcome.deliveries()).as("not redelivered before its backoff has passed").isEqualTo(1);
        assertThat(outcome.metrics().retriesScheduled.sum()).as("premise: the failure scheduled a retry").isEqualTo(1L);
        assertThat(storedAttempts()).as("one attempt, not a second one without the backoff").isEqualTo(1);
    }

    private record Outcome(int deliveries, ShardOwnerMetrics metrics) {
    }

    /**
     * Deliver the shard's one message to a handler that fails once the head sweep has read the row, and let the pump go on
     * with what the sweep read only once that handler has returned.
     */
    private Outcome raceTheSweepAgainstAFailure(RedeliveryPolicy policy) throws Exception {
        var storage = new ShardOwnedStorage(dataSource, QUEUE_ID);
        try (var connection = dataSource.getConnection()) {
            storage.enqueueBatch(connection, SHARD, List.of("failing".getBytes(StandardCharsets.UTF_8)), 1);
        }
        var grant = storage.acquireLeaseGrant("unordered", SHARD, INSTANCE, Duration.ofSeconds(30).toMillis()).orElseThrow();

        var deliveries = new AtomicInteger();
        var sweepRead  = new CountDownLatch(1);
        var metrics    = new ShardOwnerMetrics();
        var settings = ShardOwnerSettings.builder()
                                         .setSweepInterval(Duration.ofMillis(1))
                                         .build();
        var ownerHolder = new AtomicReference<ShardOwner>();
        var owner = new ShardOwner(storage, SHARD, grant.fence(), settings, (messageId, payload, payloadType) -> {
            deliveries.incrementAndGet();
            awaitOrFail(sweepRead, "the head sweep to read the row");
            throw new IllegalStateException("always fails");
        }, metrics, policy, new ShardWakeup(), INSTANCE, new HandlerDispatch(handlerExecutor, 8), grant.previousOwnerReleased());
        ownerHolder.set(owner);

        try (var connection = dataSource.getConnection()) {
            owner.onTakeover(connection);
            // The cursor read delivers the message; its handler waits for the sweep
            owner.pumpOnce(connection);
            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> deliveries.get() == 1);
            assertThat(owner.inFlight()).as("premise: its handler is still running").isEqualTo(1);

            Thread.sleep(5);
            // The next pass's head sweep reads the row while the handler runs, then waits for the handler to have recorded its
            // failure and left its slot before the pump goes on to deliver what the sweep read
            var swept = new AtomicBoolean();
            owner.pumpOnce(holdingTheSweep(connection, () -> {
                swept.set(true);
                sweepRead.countDown();
                Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> ownerHolder.get().inFlight() == 0);
            }));
            assertThat(swept).as("premise: the pass ran the head sweep").isTrue();
            // Anything the pass did deliver has had time to run
            Awaitility.await().pollDelay(Duration.ofMillis(200)).atMost(Duration.ofSeconds(10)).until(() -> owner.inFlight() == 0);
        }
        return new Outcome(deliveries.get(), metrics);
    }

    /**
     * {@code connection}, whose head sweep statement runs {@code afterExecute} once it has executed (its snapshot taken
     * and its rows fetched) and before its rows are handed back.
     */
    private static Connection holdingTheSweep(Connection connection, Runnable afterExecute) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            var result = invoke(connection, method, args);
            if ("prepareStatement".equals(method.getName()) && args != null && args[0] instanceof String sql
                    && sql.contains("enqueued_at <= now() - make_interval")) {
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
             var resultSet = statement.executeQuery("SELECT coalesce(max(attempts), 0) FROM " + ShardOwnedSchema.UNORDERED_TABLE)) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }
}
