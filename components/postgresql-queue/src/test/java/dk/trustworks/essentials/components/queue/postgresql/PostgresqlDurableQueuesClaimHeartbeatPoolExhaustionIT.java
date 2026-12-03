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
 * Instance A runs {@link #HANDLERS} parallel consumers on a pool with one connection per handler plus the one its
 * {@code MultiTableChangeListener} keeps for {@code LISTEN}. Every handler runs well
 * above {@code messageHandlingTimeout}, and - not being a {@code UnitOfWorkBoundaryOwningQueuedMessageHandler} - holds
 * a pool connection for its whole run. Instance B shares the table on its own, unpooled connections and consumes the
 * same queue, so its stuck-message reset takes back any of A's claims the heartbeat did not refresh in time, and B's
 * handler then counts the second delivery.
 * <p>
 * The control runs the same load on a pool with headroom for the heartbeat.
 */
@Testcontainers
class PostgresqlDurableQueuesClaimHeartbeatPoolExhaustionIT {
    private static final String    QUEUE_TABLE      = "heartbeat_pool_queue";
    private static final QueueName QUEUE            = QueueName.of("HeartbeatPoolQueue");
    private static final Duration  HANDLING_TIMEOUT = Duration.ofSeconds(1);
    /**
     * How long each handler on instance A blocks: four timeouts, so an unrefreshed claim is taken back several times over
     */
    private static final Duration  HANDLER_DURATION = HANDLING_TIMEOUT.multipliedBy(4);
    private static final int       HANDLERS         = 3;

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = EssentialsTestContainers.postgres("heartbeat-pool-db");

    private final List<PostgresqlDurableQueues> instances = new ArrayList<>();
    private final List<DurableQueueConsumer>    consumers = new ArrayList<>();
    private final CountDownLatch                release   = new CountDownLatch(1);

    private final ConcurrentHashMap<String, AtomicInteger> deliveriesPerMessageId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> inFlightPerMessageId   = new ConcurrentHashMap<>();
    private final AtomicInteger                            maxInFlightPerId       = new AtomicInteger();
    private final List<String>                             deliveries             = new CopyOnWriteArrayList<>();

    private JdbiUnitOfWorkFactory unpooledUnitOfWorkFactory;
    private HikariDataSource      pool;
    private ScheduledExecutorService poolSampler;
    private final List<String>    poolSamples = new CopyOnWriteArrayList<>();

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
        // One connection per handler, plus the one the builder's MultiTableChangeListener keeps for LISTEN
        runSlowHandlersOnPoolOf(HANDLERS + 1);
        assertEveryMessageDeliveredOnce();
    }

    @Test
    void control_no_message_is_delivered_twice_when_the_pool_has_room_for_the_heartbeat() {
        runSlowHandlersOnPoolOf(HANDLERS + 3);
        assertEveryMessageDeliveredOnce();
    }

    private void runSlowHandlersOnPoolOf(int poolSize) {
        var config = new HikariConfig();
        config.setJdbcUrl(postgreSQLContainer.getJdbcUrl());
        config.setUsername(postgreSQLContainer.getUsername());
        config.setPassword(postgreSQLContainer.getPassword());
        config.setMaximumPoolSize(poolSize);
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
        consumers.add(consume(a, "A", HANDLERS, HANDLER_DURATION));
        pooledUnitOfWorkFactory.usingUnitOfWork(() -> {
            for (var i = 0; i < HANDLERS; i++) {
                a.queueMessage(QUEUE, Message.of("slow-" + i));
            }
        });
        Awaitility.waitAtMost(Duration.ofSeconds(5))
                  .pollInterval(Duration.ofMillis(10))
                  .until(() -> deliveries.size() >= HANDLERS);

        // Only now, so every message was first claimed by A
        var b = startInstance(unpooledUnitOfWorkFactory);
        consumers.add(consume(b, "B", HANDLERS, Duration.ZERO));

        // Past A's handlers finishing, so every take-back B could do has been done
        var started = Instant.now();
        try {
            Awaitility.await()
                      .during(HANDLER_DURATION.plus(HANDLING_TIMEOUT))
                      .atMost(HANDLER_DURATION.plus(HANDLING_TIMEOUT).plusSeconds(1))
                      .pollInterval(Duration.ofMillis(20))
                      .until(() -> deliveries.size() == HANDLERS);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // fall through to the assertion, which carries the evidence
        }
        System.out.printf("%n=== Deliveries, pool %d, %d handlers (checked for %d ms) ===%n%s%n%n",
                          poolSize, HANDLERS, Duration.between(started, Instant.now()).toMillis(), String.join("\n", deliveries));
        System.out.printf("=== Pool samples ===%n%s%n%n", String.join("\n", poolSamples));
    }

    private void assertEveryMessageDeliveredOnce() {
        assertThat(deliveriesPerMessageId.values().stream().mapToInt(AtomicInteger::get).max().orElse(0))
                .as("a message delivered more than once, messageHandlingTimeout %s ms, handler %s ms. Deliveries:%n%s",
                    HANDLING_TIMEOUT.toMillis(), HANDLER_DURATION.toMillis(), String.join("\n", deliveries))
                .isEqualTo(1);
        assertThat(maxInFlightPerId.get())
                .as("a message in two handlers at once. Deliveries:%n%s", String.join("\n", deliveries))
                .isEqualTo(1);
        assertThat(deliveriesPerMessageId).hasSize(HANDLERS);
    }

    private PostgresqlDurableQueues startInstance(JdbiUnitOfWorkFactory unitOfWorkFactory) {
        var queues = PostgresqlDurableQueues.builder()
                                            .setUnitOfWorkFactory(unitOfWorkFactory)
                                            .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                            .setSharedQueueTableName(QUEUE_TABLE)
                                            .setMessageHandlingTimeout(HANDLING_TIMEOUT)
                                            .setMaxClaimRefreshDuration(HANDLING_TIMEOUT.multipliedBy(10)) // the claim heartbeat is opt-in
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
