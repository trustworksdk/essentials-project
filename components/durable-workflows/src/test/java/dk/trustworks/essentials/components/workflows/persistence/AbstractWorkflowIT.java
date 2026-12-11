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

package dk.trustworks.essentials.components.workflows.persistence;

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.EventLogEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.foundation.types.*;
import dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

/**
 * A fresh {@code public} schema per test: the event log, an {@code EventLogEventStore} whose mapper records
 * {@code CausationContext}, durable queues on the event store's unit-of-work factory, and an {@code effects} table the
 * transactional test activities write to.
 */
@Testcontainers
abstract class AbstractWorkflowIT {
    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    protected PGSimpleDataSource                engineDataSource;
    protected HikariDataSource                  pool;
    protected Jdbi                              jdbi;
    protected EventStoreManagedUnitOfWorkFactory unitOfWorkFactory;
    protected EventLog                          eventLog;
    protected EventLogEventStore                eventStore;
    protected DurableQueues                     durableQueues;
    protected EventLogDurableWorkflows          workflows;

    /** Records the bound {@code CausationContext} as each event's cause, as the repositories' mappers do */
    static final class CausationRecordingMapper implements PersistableEventMapper {
        @Override
        public PersistableEvent map(Object aggregateId, AggregateEventStreamConfiguration configuration, Object event, EventOrder eventOrder) {
            return PersistableEvent.from(EventId.random(), configuration.aggregateType, aggregateId, EventTypeOrName.with(event.getClass()), event, eventOrder,
                                         EventRevision.of(1), new EventMetaData(), OffsetDateTime.now(), CausationContext.current().orElse(null),
                                         CorrelationId.random(), null);
        }
    }

    @BeforeEach
    void setUpDatabase() throws SQLException {
        engineDataSource = new PGSimpleDataSource();
        engineDataSource.setUrl(postgres.getJdbcUrl());
        engineDataSource.setUser(postgres.getUsername());
        engineDataSource.setPassword(postgres.getPassword());
        try (var connection = engineDataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
            statement.execute("CREATE TABLE effects (workflow_id TEXT NOT NULL, step TEXT NOT NULL, detail TEXT)");
        }
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(16);
        pool = new HikariDataSource(config);
        jdbi = Jdbi.create(pool);
        unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);
        CURRENT_FACTORY = unitOfWorkFactory;
        eventLog = EventLog.builder()
                           .setDataSource(engineDataSource)
                           .setSettings(EventLogSettings.defaults())
                           .build();
        eventLog.start();
        eventStore = new EventLogEventStore(eventLog, unitOfWorkFactory, EssentialsJSONEventSerializers.create(), new CausationRecordingMapper());
        durableQueues = createDurableQueues();
    }

    /**
     * @return started durable queues on {@link #unitOfWorkFactory}; plain {@code PostgresqlDurableQueues} by default
     */
    protected DurableQueues createDurableQueues() throws SQLException {
        var queues = PostgresqlDurableQueues.builder()
                                            .setUnitOfWorkFactory(unitOfWorkFactory)
                                            .build();
        queues.start();
        return queues;
    }

    @AfterEach
    void tearDown() {
        if (workflows != null) {
            workflows.stop();
        }
        if (durableQueues != null) {
            durableQueues.stop();
        }
        stopQueues();
        if (eventLog != null) {
            eventLog.stop();
        }
        if (pool != null) {
            pool.close();
        }
    }

    protected void stopQueues() {
    }

    /** Builds and starts the engine with fast engine-level redelivery */
    protected EventLogDurableWorkflows startWorkflows(WorkflowRegistry registry, Consumer<EventLogDurableWorkflows.Builder> customizer) {
        var builder = EventLogDurableWorkflows.builder()
                                              .setRegistry(registry)
                                              .setEventStore(eventStore)
                                              .setDurableQueues(durableQueues)
                                              .setParallelConsumers(2)
                                              .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 50))
                                              .setShutdownGracePeriod(Duration.ofSeconds(1));
        customizer.accept(builder);
        workflows = builder.build();
        workflows.start();
        return workflows;
    }

    protected EventLogDurableWorkflows startWorkflows(WorkflowRegistry registry) {
        return startWorkflows(registry, b -> {
        });
    }

    protected List<HistoryEvent> history(WorkflowName type, WorkflowId id) {
        return unitOfWorkFactory.withUnitOfWork(uow -> workflows.historyStore().load(type, id));
    }

    /** Waits for the instance's status, and shows its history, queue and dead letters when it does not get there */
    protected void awaitStatus(WorkflowName type, WorkflowId id, WorkflowInstanceStatus status) {
        try {
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(20))
                                     .until(() -> workflows.status(type, id).map(WorkflowStatus::status).orElse(null) == status);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            var queued = durableQueues.getQueuedMessages(EventLogDurableWorkflows.queueName(type), DurableQueues.QueueingSortOrder.ASC, 0, 50);
            var dead = durableQueues.getDeadLetterMessages(EventLogDurableWorkflows.queueName(type), DurableQueues.QueueingSortOrder.ASC, 0, 50);
            throw new AssertionError("Workflow " + type + "/" + id + " did not reach " + status + "\nhistory: " + history(type, id) +
                                     "\nqueued: " + queued + "\ndead letters: " + dead, e);
        }
    }

    protected List<EventLogHistoryStore.Entry> entries(WorkflowName type, WorkflowId id) {
        return unitOfWorkFactory.withUnitOfWork(uow -> workflows.historyStore().loadEntries(type, id));
    }

    protected List<PersistedEvent> persistedEvents(WorkflowName type, WorkflowId id) {
        return unitOfWorkFactory.withUnitOfWork(uow -> eventStore.fetchStream(EventLogHistoryStore.aggregateType(type), id.toString())
                                                                 .map(s -> s.eventList()).orElse(List.of()));
    }

    protected List<String> effects(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT step FROM effects WHERE workflow_id = :id ORDER BY step")
                                     .bind("id", id.toString()).mapTo(String.class).list());
    }

    protected long queued(WorkflowName type) {
        return durableQueues.getTotalMessagesQueuedFor(EventLogDurableWorkflows.queueName(type));
    }

    protected long deadLetters(WorkflowName type) {
        return durableQueues.getTotalDeadLetterMessagesQueuedFor(EventLogDurableWorkflows.queueName(type));
    }

    /** Writes the effect row of a transactional activity through the transition's unit of work */
    protected static void writeEffect(dk.trustworks.essentials.components.workflows.activity.ActivityContext ctx, String detail) {
        current().handle().createUpdate("INSERT INTO effects (workflow_id, step, detail) VALUES (:id, :step, :detail)")
                 .bind("id", ctx.workflowId().toString())
                 .bind("step", ctx.stepId().toString())
                 .bind("detail", detail)
                 .execute();
    }

    static EventStoreManagedUnitOfWorkFactory CURRENT_FACTORY;

    static dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWork current() {
        return CURRENT_FACTORY.getRequiredUnitOfWork();
    }
}
