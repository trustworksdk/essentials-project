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

package dk.trustworks.essentials.components.queue.shardowned.adapter;

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import dk.trustworks.essentials.components.queue.shardowned.ShardOwnedSchema;
import org.awaitility.Awaitility;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shard-owned adapter dead-letters a failure on its first delivery exactly where {@code PostgresqlDurableQueues}
 * does ({@link MessageDeliveryClassifier}): a type on the built-in permanent-error list anywhere in the cause chain,
 * unless {@code alwaysRetryOn(...)} opts out, and a {@code MessageDeliveryErrorHandler} that says permanent. It used to
 * retry every failure until the {@code RedeliveryPolicy} ran out. Each case runs on both lanes.
 */
@Testcontainers(disabledWithoutDocker = true)
class PermanentErrorsOnShardOwnedIT {

    private static final QueueName QUEUE = QueueName.of("permanent-errors");
    /**
     * Five deliveries in all, quickly: a message retried until the policy runs out is delivered five times, one
     * dead-lettered as permanent once.
     */
    private static final int       MAX_REDELIVERIES = 4;

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.5-bookworm");

    private final AtomicInteger deliveries = new AtomicInteger();

    private HikariDataSource        dataSource;
    private JdbiUnitOfWorkFactory   unitOfWorkFactory;
    private RegisteredMessageQueues queues;
    private ShardOwnedDurableQueues durableQueues;

    @BeforeEach
    void setUp() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(20);
        dataSource = new HikariDataSource(config);
        unitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(dataSource));

        ShardOwnedSchema.recreate(dataSource);
        ShardOwnedSchema.registerQueue(dataSource, dk.trustworks.essentials.components.queue.shardowned.spi.QueueName.of(QUEUE.toString()), 2);

        queues = new RegisteredMessageQueues(dataSource);
        durableQueues = ShardOwnedDurableQueues.builder()
                                               .setQueues(queues)
                                               .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                               .setUnitOfWorkFactory(unitOfWorkFactory)
                                               .setDataSource(dataSource)
                                               .build();
        durableQueues.start();
        deliveries.set(0);
    }

    @AfterEach
    void tearDown() {
        if (durableQueues != null) {
            durableQueues.stop();
        }
        if (queues != null) {
            queues.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @ParameterizedTest(name = "ordered={0}")
    @ValueSource(booleans = {false, true})
    void an_illegal_argument_exception_is_dead_lettered_on_its_first_delivery(boolean ordered) {
        consume(MessageDeliveryErrorHandler.alwaysRetry(), new IllegalArgumentException("order-1 is not valid"));

        var id = enqueue(ordered);

        awaitDeadLetter(id);
        assertThat(deliveries.get()).as("dead-lettered on the first delivery, although the policy allows %d redeliveries", MAX_REDELIVERIES)
                                    .isEqualTo(1);
        assertThat(durableQueues.getDeadLetterMessage(id).orElseThrow().getLastDeliveryError())
                .contains("IllegalArgumentException: order-1 is not valid")
                .doesNotContain("DeadLetterRequested");
    }

    @ParameterizedTest(name = "ordered={0}")
    @ValueSource(booleans = {false, true})
    void an_illegal_argument_exception_deep_in_the_cause_chain_is_dead_lettered_on_its_first_delivery(boolean ordered) {
        consume(MessageDeliveryErrorHandler.alwaysRetry(),
                new RuntimeException("outer", new IllegalStateException("middle", new IllegalArgumentException("order-1 is not valid"))));

        var id = enqueue(ordered);

        awaitDeadLetter(id);
        assertThat(deliveries.get()).isEqualTo(1);
    }

    @ParameterizedTest(name = "ordered={0}")
    @ValueSource(booleans = {false, true})
    void always_retry_on_illegal_argument_exception_keeps_it_retrying_until_the_policy_runs_out(boolean ordered) {
        consume(MessageDeliveryErrorHandler.builder().alwaysRetryOn(IllegalArgumentException.class).build(),
                new IllegalArgumentException("order-1 is not valid yet"));

        var id = enqueue(ordered);

        awaitDeadLetter(id);
        assertThat(deliveries.get()).as("every delivery the policy allows").isEqualTo(MAX_REDELIVERIES + 1);
    }

    @ParameterizedTest(name = "ordered={0}")
    @ValueSource(booleans = {false, true})
    void a_delivery_error_handler_that_says_permanent_is_honoured(boolean ordered) {
        consume(MessageDeliveryErrorHandler.stopRedeliveryOn(ShipmentRefusedException.class),
                new ShipmentRefusedException("order-1 can never ship"));

        var id = enqueue(ordered);

        awaitDeadLetter(id);
        assertThat(deliveries.get()).isEqualTo(1);
    }

    @ParameterizedTest(name = "ordered={0}")
    @ValueSource(booleans = {false, true})
    void a_failure_neither_on_the_list_nor_permanent_to_the_handler_is_retried_until_the_policy_runs_out(boolean ordered) {
        consume(MessageDeliveryErrorHandler.alwaysRetry(), new IllegalStateException("try again later"));

        var id = enqueue(ordered);

        awaitDeadLetter(id);
        assertThat(deliveries.get()).isEqualTo(MAX_REDELIVERIES + 1);
    }

    private void consume(MessageDeliveryErrorHandler errorHandler, RuntimeException failure) {
        durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                       .setQueueName(QUEUE)
                                                       .setRedeliveryPolicy(RedeliveryPolicy.builder()
                                                                                            .setInitialRedeliveryDelay(Duration.ofMillis(10))
                                                                                            .setFollowupRedeliveryDelay(Duration.ofMillis(10))
                                                                                            .setFollowupRedeliveryDelayMultiplier(1.0d)
                                                                                            .setMaximumFollowupRedeliveryDelayThreshold(Duration.ofMillis(10))
                                                                                            .setMaximumNumberOfRedeliveries(MAX_REDELIVERIES)
                                                                                            .setDeliveryErrorHandler(errorHandler)
                                                                                            .build())
                                                       .setParallelConsumers(1)
                                                       .setQueueMessageHandler(message -> {
                                                           deliveries.incrementAndGet();
                                                           throw failure;
                                                       })
                                                       .build());
    }

    private QueueEntryId enqueue(boolean ordered) {
        return unitOfWorkFactory.withUnitOfWork(() -> durableQueues.queueMessage(QUEUE, ordered
                                                                                        ? OrderedMessage.of("order-1", "key-1", 0)
                                                                                        : Message.of("order-1")));
    }

    private void awaitDeadLetter(QueueEntryId id) {
        Awaitility.await().atMost(Duration.ofSeconds(30))
                  .untilAsserted(() -> assertThat(durableQueues.getDeadLetterMessage(id)).isPresent());
    }

    private static final class ShipmentRefusedException extends RuntimeException {
        ShipmentRefusedException(String message) {
            super(message);
        }
    }

    private static final class RegisteredMessageQueues
            implements dk.trustworks.essentials.components.queue.shardowned.spi.MessageQueues, AutoCloseable {
        private final javax.sql.DataSource dataSource;
        private final Map<dk.trustworks.essentials.components.queue.shardowned.spi.QueueName,
                dk.trustworks.essentials.components.queue.shardowned.PostgresqlMessageQueue> built = new LinkedHashMap<>();

        RegisteredMessageQueues(javax.sql.DataSource dataSource) {
            this.dataSource = dataSource;
        }

        @Override
        public synchronized List<dk.trustworks.essentials.components.queue.shardowned.spi.QueueName> queueNames()
                throws java.sql.SQLException {
            return ShardOwnedSchema.queueNames(dataSource);
        }

        @Override
        public synchronized Optional<dk.trustworks.essentials.components.queue.shardowned.spi.MessageQueue> findQueue(
                dk.trustworks.essentials.components.queue.shardowned.spi.QueueName queueName) throws java.sql.SQLException {
            var registered = ShardOwnedSchema.resolve(dataSource, queueName);
            if (registered.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(built.computeIfAbsent(
                    queueName,
                    name -> dk.trustworks.essentials.components.queue.shardowned.PostgresqlMessageQueue
                            .builder()
                            .setDataSource(dataSource)
                            .setQueueName(name)
                            .setInstanceId("permanent-errors-test")
                            .build()));
        }

        @Override
        public synchronized void close() {
            built.values().forEach(dk.trustworks.essentials.components.queue.shardowned.PostgresqlMessageQueue::close);
        }
    }
}
