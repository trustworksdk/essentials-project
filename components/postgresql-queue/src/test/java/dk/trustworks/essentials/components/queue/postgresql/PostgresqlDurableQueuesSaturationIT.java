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

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A saturated queue is not held to one poll per polling interval.
 * <p>
 * The {@code CentralizedMessageFetcher} claims at most a queue's free worker slots per poll. Polling only once per
 * interval capped a queue at {@code parallelConsumers / pollingInterval} messages per second however fast its handler
 * was - with the long interval used here, 8 / 5 s = 1.6 msg/s, so draining the backlog would take at least 625 s. When a
 * poll fills every free slot the fetcher now polls again as soon as slots free up, so the drain is bounded by the
 * handler and the database rather than by the interval.
 * <p>
 * The interval is deliberately long so the test does not measure the build machine. The drain is limited to
 * {@link #DRAIN_LIMIT}, a fifth of what one poll per interval needs, and still several times what a slow CI runner
 * takes (about 9 s for this backlog, plus up to one interval before the first poll). With 200 ms and 2,000 messages
 * the fixed-rate floor was 50 s and the limit a third of it, which a loaded runner (17-18 s against 2.6 s locally)
 * crossed from time to time.
 */
@Testcontainers
class PostgresqlDurableQueuesSaturationIT {
    private static final QueueName QUEUE              = QueueName.of("SaturationQueue");
    private static final int       MESSAGES           = 1_000;
    private static final int       PARALLEL_CONSUMERS = 8;
    private static final Duration  POLLING_INTERVAL   = Duration.ofSeconds(5);
    /** One poll per interval: {@code MESSAGES / PARALLEL_CONSUMERS} polls, one {@code POLLING_INTERVAL} apart (625 s) */
    private static final Duration  FIXED_RATE_DRAIN   = POLLING_INTERVAL.multipliedBy(MESSAGES / PARALLEL_CONSUMERS);
    private static final Duration  DRAIN_LIMIT        = FIXED_RATE_DRAIN.dividedBy(5);

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = EssentialsTestContainers.postgres("saturation-db");

    private JdbiUnitOfWorkFactory   unitOfWorkFactory;
    private PostgresqlDurableQueues durableQueues;
    private DurableQueueConsumer    consumer;

    @BeforeEach
    void setUp() {
        unitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(postgreSQLContainer.getJdbcUrl(),
                                                                   postgreSQLContainer.getUsername(),
                                                                   postgreSQLContainer.getPassword()));
        durableQueues = PostgresqlDurableQueues.builder()
                                               .setUnitOfWorkFactory(unitOfWorkFactory)
                                               .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                               .setCentralizedMessageFetcherPollingInterval(POLLING_INTERVAL)
                                               .build();
        durableQueues.start();
    }

    @AfterEach
    void tearDown() {
        if (consumer != null) {
            consumer.cancel();
        }
        if (durableQueues != null) {
            durableQueues.stop();
        }
    }

    @Test
    void a_saturated_queue_drains_faster_than_one_poll_per_polling_interval_allows() {
        for (var offset = 0; offset < MESSAGES; offset += 500) {
            var messages = new ArrayList<Message>(500);
            for (var i = offset; i < offset + 500; i++) {
                messages.add(Message.of("payload-" + i));
            }
            unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.queueMessages(QUEUE, messages));
        }

        var handled   = new AtomicInteger();
        var startedAt = System.nanoTime();
        consumer = durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                                  .setQueueName(QUEUE)
                                                                  .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3))
                                                                  .setParallelConsumers(PARALLEL_CONSUMERS)
                                                                  .setQueueMessageHandler(message -> handled.incrementAndGet())
                                                                  .build());

        // Fails within DRAIN_LIMIT, so a fetcher back at one poll per interval fails the test in 2 minutes, not 10
        Awaitility.waitAtMost(DRAIN_LIMIT)
                  .pollInterval(Duration.ofMillis(50))
                  .untilAsserted(() -> assertThat(handled.get())
                          .as("messages handled within %s; one poll per %s ms interval needs at least %s", DRAIN_LIMIT, POLLING_INTERVAL.toMillis(), FIXED_RATE_DRAIN)
                          .isEqualTo(MESSAGES));
        var elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        System.out.printf("%n=== Drained %,d messages with %d consumers and %d ms polling in %,d ms "
                                  + "(limit %,d ms; one poll per interval would need at least %,d ms) ===%n%n",
                          MESSAGES, PARALLEL_CONSUMERS, POLLING_INTERVAL.toMillis(), elapsed.toMillis(), DRAIN_LIMIT.toMillis(), FIXED_RATE_DRAIN.toMillis());
    }
}
