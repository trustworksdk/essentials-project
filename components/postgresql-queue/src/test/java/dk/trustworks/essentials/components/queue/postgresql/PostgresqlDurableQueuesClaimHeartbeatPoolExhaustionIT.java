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

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import org.awaitility.Awaitility;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The claim heartbeat writes through the same connection pool as the handlers it protects (review finding F-010), so
 * it holds a connection of its own, taken when the queues start, instead of asking the pool on every refresh.
 * <p>
 * Instance A runs on a pool sized for what it needs with the heartbeat on ({@link #POOL_SIZE}): one connection per
 * slow handler ({@link #HANDLERS}), the one its {@code MultiTableChangeListener} keeps for {@code LISTEN}, and the
 * heartbeat's own. It gets one more consumer thread and message than it has handler connections, so every pool
 * connection beside the listener's is wanted by a handler - the load under which the heartbeat, when it still asked
 * the pool on every refresh, waited behind the handlers until their claims were older than the timeout. Every handler
 * runs well above {@code messageHandlingTimeout}, and - not being a {@code UnitOfWorkBoundaryOwningQueuedMessageHandler}
 * - holds a pool connection for its whole run. Instance B shares the table on its own, unpooled connections and
 * consumes the same queue, so its stuck-message reset takes back any of A's claims the heartbeat did not refresh in
 * time, and B's handler then counts the second delivery. B also takes the message A has no free connection for.
 * <p>
 * The control runs the same load on a pool with room to spare.
 */
@Testcontainers
class PostgresqlDurableQueuesClaimHeartbeatPoolExhaustionIT {
    private static final String    QUEUE_TABLE      = "heartbeat_pool_queue";
    private static final QueueName QUEUE            = QueueName.of("HeartbeatPoolQueue");
    private static final Duration  HANDLING_TIMEOUT = Duration.ofSeconds(1);
    /**
     * How many slow handlers instance A's pool has a connection for
     */
    private static final int       HANDLERS         = 3;
    /**
     * Instance A's pool: a connection per handler, plus the listener's and the claim heartbeat's
     */
    private static final int       POOL_SIZE        = HANDLERS + 2;
    /**
     * Instance A's connections carry this {@code application_name}, so the heartbeat's backend can be found
     */
    private static final String    APPLICATION_NAME = "heartbeat-pool-instance-a";

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = EssentialsTestContainers.postgres("heartbeat-pool-db");

    private final List<PostgresqlDurableQueues> instances = new ArrayList<>();
    private final List<DurableQueueConsumer>    consumers = new ArrayList<>();
    private final CountDownLatch                release   = new CountDownLatch(1);

    private final ConcurrentHashMap<String, AtomicInteger> deliveriesPerMessageId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> inFlightPerMessageId   = new ConcurrentHashMap<>();
    private final AtomicInteger                            maxInFlightPerId       = new AtomicInteger();
    private final List<String>                             deliveries             = new CopyOnWriteArrayList<>();

    private       JdbiUnitOfWorkFactory    unpooledUnitOfWorkFactory;
    private       HikariDataSource         pool;
    private       ScheduledExecutorService poolSampler;
    private final List<String>             poolSamples = new CopyOnWriteArrayList<>();

    /**
     * Per test: the message-handling timeout. Each handler on instance A blocks four of them, so an unrefreshed claim
     * is taken back several times over
     */
    private Duration handlingTimeout = HANDLING_TIMEOUT;

    @BeforeEach
    void setUp() {
        unpooledUnitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(postgreSQLContainer.getJdbcUrl(),
                                                                           postgreSQLContainer.getUsername(),
                                                                           postgreSQLContainer.getPassword()));
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        consumers.forEach(DurableQueueConsumer::cancel);
        instances.forEach(PostgresqlDurableQueues::stop);
        if (poolSampler != null) {
            poolSampler.shutdownNow();
        }
        if (pool != null) {
            pool.close();
        }
        unpooledUnitOfWorkFactory.usingUnitOfWork(uow -> uow.handle().execute("DROP TABLE IF EXISTS " + QUEUE_TABLE));
    }

    /**
     * F-010: with every other pool connection held by a running handler, the heartbeat used to wait for a pool
     * connection until the claims were older than the timeout, and instance B delivered the messages a second time
     * beside A's still-running handlers. The heartbeat now takes its own connection when the queues start and holds it.
     */
    @Test
    void no_message_is_delivered_twice_when_as_many_slow_handlers_run_as_the_pool_has_connections() {
        // One consumer thread and message more than A has handler connections: every connection beside the
        // listener's is wanted by a handler
        runSlowHandlersOnPoolOf(POOL_SIZE, HANDLERS + 1, () -> {
        });
        assertEveryMessageDeliveredOnce(HANDLERS + 1);
    }

    @Test
    void control_no_message_is_delivered_twice_when_the_pool_has_room_to_spare() {
        runSlowHandlersOnPoolOf(POOL_SIZE + 2, HANDLERS + 1, () -> {
        });
        assertEveryMessageDeliveredOnce(HANDLERS + 1);
    }

    /**
     * The heartbeat's own connection is lost while the handlers run (its backend is terminated): the failed refresh
     * gives it back, the next refresh takes a new one from the pool, and the claims are still kept alive - no message
     * is delivered a second time.
     * <p>
     * A timeout of two seconds, not one: the failed refresh costs one heartbeat interval (a third of the timeout), so
     * the refresh on the new connection comes about two thirds of the timeout after the last successful one.
     */
    @Test
    void the_heartbeat_takes_a_new_connection_after_losing_its_own_and_keeps_the_claims_alive() {
        handlingTimeout = HANDLING_TIMEOUT.multipliedBy(2);
        var backends = new int[2];
        runSlowHandlersOnPoolOf(POOL_SIZE, HANDLERS, () -> {
            // The heartbeat's first refresh shows which backend is its connection
            var heartbeatBackend = awaitHeartbeatBackendOtherThan(-1);
            var terminated = unpooledUnitOfWorkFactory.withUnitOfWork(uow -> uow.handle()
                                                                                 .createQuery("SELECT pg_terminate_backend(:pid)")
                                                                                 .bind("pid", heartbeatBackend)
                                                                                 .mapTo(Boolean.class)
                                                                                 .one());
            assertThat(terminated).as("terminated the heartbeat's backend %d", heartbeatBackend).isTrue();
            backends[0] = heartbeatBackend;
            backends[1] = awaitHeartbeatBackendOtherThan(heartbeatBackend);
        });
        assertThat(backends[1]).as("the heartbeat refreshes on a new connection").isNotEqualTo(backends[0]);
        assertEveryMessageDeliveredOnce(HANDLERS);
    }

    private Duration handlerDuration() {
        return handlingTimeout.multipliedBy(4);
    }

    /**
     * @return the pid of an instance A backend whose last statement is the heartbeat's refresh, other than {@code otherThan}
     */
    private int awaitHeartbeatBackendOtherThan(int otherThan) {
        var pid = new AtomicInteger();
        Awaitility.waitAtMost(handlingTimeout.multipliedBy(2))
                  .pollInterval(Duration.ofMillis(20))
                  .until(() -> {
                      var pids = unpooledUnitOfWorkFactory.withUnitOfWork(uow -> uow.handle()
                                                                                     .createQuery("SELECT pid FROM pg_stat_activity WHERE application_name = :applicationName " +
                                                                                                          "AND query LIKE '%unnest(CAST(%' AND pid <> :otherThan")
                                                                                     .bind("applicationName", APPLICATION_NAME)
                                                                                     .bind("otherThan", otherThan)
                                                                                     .mapTo(Integer.class)
                                                                                     .list());
                      if (pids.isEmpty()) {
                          return false;
                      }
                      pid.set(pids.getFirst());
                      return true;
                  });
        return pid.get();
    }

    private void runSlowHandlersOnPoolOf(int poolSize, int slowMessages, Runnable whileTheHandlersRun) {
        var config = new HikariConfig();
        config.setJdbcUrl(postgreSQLContainer.getJdbcUrl());
        config.setUsername(postgreSQLContainer.getUsername());
        config.setPassword(postgreSQLContainer.getPassword());
        config.setMaximumPoolSize(poolSize);
        config.addDataSourceProperty("ApplicationName", APPLICATION_NAME);
        // Below Hikari's 30 s default only to keep the test short; still far above the handling timeout
        config.setConnectionTimeout(Duration.ofSeconds(10).toMillis());
        pool = new HikariDataSource(config);
        // Evidence for the failure message: how the pool is used while the handlers run
        poolSampler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("pool-sampler").factory());
        poolSampler.scheduleAtFixedRate(() -> {
            var mx = pool.getHikariPoolMXBean();
            if (mx != null) {
                poolSamples.add(String.format("%s active=%d idle=%d waiting=%d", Instant.now(), mx.getActiveConnections(), mx.getIdleConnections(), mx.getThreadsAwaitingConnection()));
            }
        }, 0, 250, TimeUnit.MILLISECONDS);

        var pooledUnitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(pool));
        var a                       = startInstance(pooledUnitOfWorkFactory);
        consumers.add(consume(a, "A", slowMessages, handlerDuration()));
        pooledUnitOfWorkFactory.usingUnitOfWork(() -> {
            for (var i = 0; i < slowMessages; i++) {
                a.queueMessage(QUEUE, Message.of("slow-" + i));
            }
        });
        // At least the HANDLERS that A has connections for
        Awaitility.waitAtMost(Duration.ofSeconds(5))
                  .pollInterval(Duration.ofMillis(10))
                  .until(() -> deliveries.size() >= HANDLERS);

        // Only now, so every message A had a connection for was first claimed by A
        var b = startInstance(unpooledUnitOfWorkFactory);
        consumers.add(consume(b, "B", slowMessages, Duration.ZERO));

        var started = Instant.now();
        whileTheHandlersRun.run();
        // Past A's handlers finishing, so every take-back B could do has been done
        try {
            Awaitility.await()
                      .during(handlerDuration().plus(handlingTimeout))
                      .atMost(handlerDuration().plus(handlingTimeout).plusSeconds(1))
                      .pollInterval(Duration.ofMillis(20))
                      .until(() -> deliveries.size() == slowMessages);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // fall through to the assertion, which carries the evidence
        }
        System.out.printf("%n=== Deliveries, pool %d, %d messages (checked for %d ms) ===%n%s%n%n",
                          poolSize, slowMessages, Duration.between(started, Instant.now()).toMillis(), String.join("\n", deliveries));
        System.out.printf("=== Pool samples ===%n%s%n%n", String.join("\n", poolSamples));
    }

    private void assertEveryMessageDeliveredOnce(int messages) {
        assertThat(deliveriesPerMessageId.values().stream().mapToInt(AtomicInteger::get).max().orElse(0))
                .as("a message delivered more than once, messageHandlingTimeout %s ms, handler %s ms. Deliveries:%n%s",
                    handlingTimeout.toMillis(), handlerDuration().toMillis(), String.join("\n", deliveries))
                .isEqualTo(1);
        assertThat(maxInFlightPerId.get())
                .as("a message in two handlers at once. Deliveries:%n%s", String.join("\n", deliveries))
                .isEqualTo(1);
        assertThat(deliveriesPerMessageId).hasSize(messages);
    }

    private PostgresqlDurableQueues startInstance(JdbiUnitOfWorkFactory unitOfWorkFactory) {
        var queues = PostgresqlDurableQueues.builder()
                                            .setUnitOfWorkFactory(unitOfWorkFactory)
                                            .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                            .setSharedQueueTableName(QUEUE_TABLE)
                                            .setMessageHandlingTimeout(handlingTimeout)
                                            .setMaxClaimRefreshDuration(handlingTimeout.multipliedBy(10)) // the claim heartbeat is opt-in
                                            .setUseCentralizedMessageFetcher(false)
                                            .build();
        instances.add(queues);
        queues.start();
        return queues;
    }

    private DurableQueueConsumer consume(PostgresqlDurableQueues queues, String instance, int parallelConsumers, Duration handlerDuration) {
        return queues.consumeFromQueue(ConsumeFromQueue.builder()
                                                       .setQueueName(QUEUE)
                                                       .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3))
                                                       .setParallelConsumers(parallelConsumers)
                                                       .setPollingInterval(Duration.ofMillis(20))
                                                       .setQueueMessageHandler(queued -> handle(instance, queued, handlerDuration))
                                                       .build());
    }

    private void handle(String instance, QueuedMessage queued, Duration handlerDuration) {
        var id       = queued.getId().toString();
        var count    = deliveriesPerMessageId.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
        var inFlight = inFlightPerMessageId.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
        maxInFlightPerId.accumulateAndGet(inFlight, Math::max);
        deliveries.add(String.format("%s instance=%s thread=%s id=%s payload=%s delivery#=%d inFlightForId=%d deliveryTs=%s",
                                     Instant.now(), instance, Thread.currentThread().getName(), id, queued.getPayload(), count, inFlight,
                                     queued.getDeliveryTimestamp()));
        try {
            if (!handlerDuration.isZero()) {
                release.await(handlerDuration.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            inFlightPerMessageId.get(id).decrementAndGet();
        }
    }
}
