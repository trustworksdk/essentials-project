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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.postgresql.ListenNotify;
import dk.trustworks.essentials.components.foundation.schema.SchemaOwnership;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import org.awaitility.Awaitility;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link QueueChangeNotification#AFTER_COMMIT}: no trigger on the queue table, and a consumer on another instance is
 * still woken by an enqueue - through the notification sent after the enqueuing transaction committed.
 * {@link QueueChangeNotification#TABLE_TRIGGER} still installs the trigger.
 */
@Testcontainers
class AfterCommitChangeNotificationIT {
    private static final QueueName QUEUE = QueueName.of("AfterCommitQueue");

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = EssentialsTestContainers.postgres("after-commit-notification-db");

    private       JdbiUnitOfWorkFactory         unitOfWorkFactory;
    private final List<PostgresqlDurableQueues> instances = new ArrayList<>();

    @BeforeEach
    void setUp() {
        unitOfWorkFactory = new JdbiUnitOfWorkFactory(Jdbi.create(postgreSQLContainer.getJdbcUrl(),
                                                                   postgreSQLContainer.getUsername(),
                                                                   postgreSQLContainer.getPassword()));
    }

    @AfterEach
    void tearDown() {
        instances.forEach(PostgresqlDurableQueues::close);
    }

    @Test
    void an_enqueue_on_one_instance_wakes_a_backed_off_consumer_on_another_without_a_trigger() {
        var table     = "after_commit_wake_queue";
        var instanceA = build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, null);
        var optimizer = new NeverPollingOptimizer();
        var instanceB = build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, optimizer);
        instanceA.start();
        instanceB.start();
        assertThat(userTriggersOn(table)).as("AFTER_COMMIT installs no trigger").isEmpty();
        assertThat(instanceB.getChangeNotification()).isEqualTo(QueueChangeNotification.AFTER_COMMIT);

        // B's consumer never polls, so only a notification can reach it
        instanceB.consumeFromQueue(ConsumeFromQueue.builder()
                                                   .setQueueName(QUEUE)
                                                   .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3))
                                                   .setParallelConsumers(1)
                                                   .setQueueMessageHandler(message -> {
                                                   })
                                                   .build());
        unitOfWorkFactory.usingUnitOfWork(() -> {
            instanceA.queueMessage(QUEUE, Message.of("one"));
            instanceA.queueMessage(QUEUE, Message.of("two"));
        });

        Awaitility.waitAtMost(Duration.ofSeconds(5))
                  .until(() -> optimizer.notifications.get() >= 1);
        assertThat((Object) optimizer.lastNotified.getQueueName()).isEqualTo(QUEUE);
        assertThat(instanceA.getAfterCommitQueueNotifier().orElseThrow().failedSends()).isZero();
        // One transaction, one queue name: one notification, not one per row
        Awaitility.await()
                  .during(Duration.ofMillis(300))
                  .atMost(Duration.ofSeconds(2))
                  .until(() -> optimizer.notifications.get() == 1);
    }

    @Test
    void the_trigger_is_installed_by_table_trigger_and_dropped_by_after_commit_only_where_the_component_owns_the_schema() {
        var table = "after_commit_schema_queue";
        build(table, QueueChangeNotification.TABLE_TRIGGER, SchemaOwnership.COMPONENT, null);
        assertThat(userTriggersOn(table)).as("TABLE_TRIGGER installs the trigger").containsExactly("notify_on_" + table + "_changes");

        build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.HARNESS, null);
        assertThat(userTriggersOn(table)).as("no DDL when the harness owns the schema").containsExactly("notify_on_" + table + "_changes");

        build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, null);
        assertThat(userTriggersOn(table)).as("AFTER_COMMIT drops the trigger").isEmpty();
        assertThat(notifyFunctionExists(table)).isFalse();
        // Again, with nothing left to drop
        build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, null);
        assertThat(userTriggersOn(table)).isEmpty();

        build(table, QueueChangeNotification.TABLE_TRIGGER, SchemaOwnership.COMPONENT, null);
        assertThat(userTriggersOn(table)).as("TABLE_TRIGGER installs it again").containsExactly("notify_on_" + table + "_changes");
    }

    @Test
    void only_committed_messages_deliverable_now_are_announced_with_a_payload_older_releases_parse() throws Exception {
        var table    = "after_commit_filter_queue";
        var instance = build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, null);
        instance.start();
        var delayedQueue    = QueueName.of("DelayedQueue");
        var rolledBackQueue = QueueName.of("RolledBackQueue");

        try (var listener = java.sql.DriverManager.getConnection(postgreSQLContainer.getJdbcUrl(), postgreSQLContainer.getUsername(), postgreSQLContainer.getPassword())) {
            try (var statement = listener.createStatement()) {
                statement.execute("LISTEN " + ListenNotify.resolveTableChangeChannelName(table));
            }
            // A message scheduled for later: not announced
            unitOfWorkFactory.usingUnitOfWork(() -> instance.queueMessage(delayedQueue, Message.of("later"), Duration.ofMinutes(10)));
            // An enqueue whose transaction rolls back: not announced
            try {
                unitOfWorkFactory.usingUnitOfWork(() -> {
                    instance.queueMessage(rolledBackQueue, Message.of("rolled back"));
                    throw new IllegalStateException("roll back");
                });
            } catch (RuntimeException expected) {
                // rolled back
            }
            // A committed message deliverable now: announced. The two above were handed over (or not) before it, so
            // they would be in the same or an earlier notification batch
            unitOfWorkFactory.usingUnitOfWork(() -> instance.queueMessage(QUEUE, Message.of("now")));

            var payloads = new ArrayList<String>();
            var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (payloads.stream().noneMatch(payload -> payload.contains("\"" + QUEUE + "\"")) && System.nanoTime() < deadline) {
                var notifications = listener.unwrap(org.postgresql.PGConnection.class).getNotifications(200);
                if (notifications != null) {
                    Arrays.stream(notifications).forEach(notification -> payloads.add(notification.getParameter()));
                }
            }

            assertThat(payloads).as("only the queue with a committed, due message").hasSize(1);
            var json = EssentialsObjectMappers.createJSONSerializer().deserialize(payloads.getFirst(), Map.class);
            assertThat(json.get("table_name")).isEqualTo(table);
            assertThat(json.get("queue_name")).isEqualTo(QUEUE.toString());
            assertThat(json.get("added_ts")).as("older releases' DefaultQueuedMessage requires added_ts").isNotNull();
        }
    }

    @Test
    void an_after_commit_instance_detects_the_trigger_another_instance_installed() {
        var table = "after_commit_detect_queue";
        build(table, QueueChangeNotification.TABLE_TRIGGER, SchemaOwnership.COMPONENT, null);
        // HARNESS: this instance runs no DDL, so the trigger stays - as after a TABLE_TRIGGER instance re-installed it
        var afterCommit = build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.HARNESS, null);
        assertThat(afterCommit.isChangeNotificationTriggerInstalled()).isTrue();
        var logger      = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PostgresqlDurableQueues.class);
        var logAppender = new ListAppender<ILoggingEvent>();
        logAppender.start();
        logger.addAppender(logAppender);
        try {
            afterCommit.warnIfChangeNotificationTriggerInstalled();
            // Once per detection, not on every check
            afterCommit.warnIfChangeNotificationTriggerInstalled();
        } finally {
            logger.detachAppender(logAppender);
        }
        assertThat(logAppender.list).filteredOn(event -> event.getLevel() == Level.WARN)
                                    .singleElement()
                                    .satisfies(event -> assertThat(event.getFormattedMessage()).contains("notify_on_" + table + "_changes"));

        build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, null);
        assertThat(afterCommit.isChangeNotificationTriggerInstalled()).as("dropped by an AFTER_COMMIT instance that owns the schema").isFalse();
    }

    /**
     * Without the trigger, every operation that makes a message deliverable now must hand its queue name to the
     * notifier itself - not just an enqueue: a retry, a release and a resurrection are announced too.
     */
    @Test
    void a_retry_a_release_and_a_resurrection_are_announced() throws Exception {
        var table          = "after_commit_operations_queue";
        var instance       = build(table, QueueChangeNotification.AFTER_COMMIT, SchemaOwnership.COMPONENT, null);
        var retryQueue     = QueueName.of("RetryQueue");
        var releaseQueue   = QueueName.of("ReleaseQueue");
        var resurrectQueue = QueueName.of("ResurrectQueue");
        instance.start();

        try (var listener = java.sql.DriverManager.getConnection(postgreSQLContainer.getJdbcUrl(), postgreSQLContainer.getUsername(), postgreSQLContainer.getPassword())) {
            try (var statement = listener.createStatement()) {
                statement.execute("LISTEN " + ListenNotify.resolveTableChangeChannelName(table));
            }
            // Scheduled for later, so the enqueues themselves are not announced
            var toRetry     = unitOfWorkFactory.withUnitOfWork(() -> instance.queueMessage(retryQueue, Message.of("retry"), Duration.ofMinutes(10)));
            var toRelease   = unitOfWorkFactory.withUnitOfWork(() -> instance.queueMessage(releaseQueue, Message.of("release"), Duration.ofMinutes(10)));
            var toResurrect = unitOfWorkFactory.withUnitOfWork(() -> instance.queueMessage(resurrectQueue, Message.of("resurrect"), Duration.ofMinutes(10)));
            // A release needs a claim: set one directly, as a consumer's claim would (no notification)
            unitOfWorkFactory.usingUnitOfWork(uow -> uow.handle().createUpdate("UPDATE " + table + " SET is_being_delivered = TRUE, delivery_ts = now() WHERE id = :id")
                                                       .bind("id", toRelease.toString())
                                                       .execute());
            unitOfWorkFactory.usingUnitOfWork(() -> instance.markAsDeadLetterMessage(toResurrect, new RuntimeException("dead")));
            var payloads = new ArrayList<String>();
            assertThat(awaitPayloadFor(listener, retryQueue, payloads, Duration.ofMillis(500))).as("nothing announced before the operations").isFalse();

            unitOfWorkFactory.usingUnitOfWork(() -> instance.retryMessage(toRetry, new RuntimeException("retry"), Duration.ZERO));
            assertThat(awaitPayloadFor(listener, retryQueue, payloads, Duration.ofSeconds(5))).as("retryMessage announced").isTrue();

            unitOfWorkFactory.usingUnitOfWork(() -> assertThat(instance.releaseUndeliveredMessage(toRelease, Duration.ZERO)).isPresent());
            assertThat(awaitPayloadFor(listener, releaseQueue, payloads, Duration.ofSeconds(5))).as("releaseUndeliveredMessage announced").isTrue();

            unitOfWorkFactory.usingUnitOfWork(() -> assertThat(instance.resurrectDeadLetterMessage(toResurrect, Duration.ZERO)).isPresent());
            assertThat(awaitPayloadFor(listener, resurrectQueue, payloads, Duration.ofSeconds(5))).as("resurrectDeadLetterMessage announced").isTrue();
            assertThat(instance.getAfterCommitQueueNotifier().orElseThrow().failedSends()).isZero();
        }
    }

    /**
     * @return whether a notification for {@code queueName} arrived within {@code wait}; every payload read is added to {@code payloads}
     */
    private static boolean awaitPayloadFor(java.sql.Connection listener, QueueName queueName, List<String> payloads, Duration wait) throws java.sql.SQLException {
        var deadline = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < deadline) {
            if (payloads.stream().anyMatch(payload -> payload.contains("\"" + queueName + "\""))) {
                return true;
            }
            var notifications = listener.unwrap(org.postgresql.PGConnection.class).getNotifications(100);
            if (notifications != null) {
                Arrays.stream(notifications).forEach(notification -> payloads.add(notification.getParameter()));
            }
        }
        return payloads.stream().anyMatch(payload -> payload.contains("\"" + queueName + "\""));
    }

    private PostgresqlDurableQueues build(String table, QueueChangeNotification changeNotification, SchemaOwnership schemaOwnership, QueuePollingOptimizer optimizer) {
        var builder = PostgresqlDurableQueues.builder()
                                             .setUnitOfWorkFactory(unitOfWorkFactory)
                                             .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                             .setSharedQueueTableName(table)
                                             .setSchemaOwnership(schemaOwnership)
                                             .setChangeNotification(changeNotification);
        if (optimizer != null) {
            builder.setCentralizedQueuePollingOptimizerFactory(queueName -> optimizer);
        }
        var instance = builder.build();
        instances.add(instance);
        return instance;
    }

    private List<String> userTriggersOn(String table) {
        return unitOfWorkFactory.getJdbi().withHandle(handle -> handle.createQuery("SELECT tgname FROM pg_trigger WHERE tgrelid = to_regclass(:table) AND NOT tgisinternal")
                                                                      .bind("table", table)
                                                                      .mapTo(String.class)
                                                                      .list());
    }

    private boolean notifyFunctionExists(String table) {
        return unitOfWorkFactory.getJdbi().withHandle(handle -> handle.createQuery("SELECT to_regprocedure(:function) IS NOT NULL")
                                                                      .bind("function", "notify_" + table + "_change()")
                                                                      .mapTo(Boolean.class)
                                                                      .one());
    }

    private static final class NeverPollingOptimizer implements QueuePollingOptimizer {
        private final    AtomicInteger notifications = new AtomicInteger();
        private volatile QueuedMessage lastNotified;

        @Override
        public void messageAdded(QueuedMessage queuedMessage) {
            lastNotified = queuedMessage;
            notifications.incrementAndGet();
        }

        @Override
        public boolean shouldSkipPolling() {
            return true;
        }

        @Override
        public void queuePollingReturnedNoMessages() {
        }

        @Override
        public void queuePollingReturnedMessage(QueuedMessage queuedMessage) {
        }
    }
}
