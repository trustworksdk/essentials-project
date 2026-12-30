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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.spring;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.AggregateIdSerializer;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.spring.test_data.OrderId;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.postgresql.SqlExecutionTimeLogger;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.types.*;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.postgres.PostgresPlugin;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardSingleTenantConfiguration;
import static org.assertj.core.api.Assertions.*;

/**
 * Savepoints taken through a {@link SpringTransactionAwareEventStoreUnitOfWorkFactory} unit of work: a rollback to one
 * takes the database back and also what the unit of work was handed since, so that the commit neither publishes the
 * events that were rolled back nor runs the lifecycle callback of a resource registered since.
 */
@SpringBootTest
@DirtiesContext
@Testcontainers
class SpringTransactionAwareEventStoreUnitOfWorkFactory_SavepointIT {
    private static final AggregateType ORDERS    = AggregateType.of("SavepointOrders");
    private static final EventMetaData META_DATA = EventMetaData.of("Key1", "Value1");

    @Container
    static PostgreSQLContainer postgreSQLContainer = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("test")
            .withPassword("test")
            .withUsername("test");

    @DynamicPropertySource
    static void setProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgreSQLContainer::getJdbcUrl);
        registry.add("spring.datasource.password", postgreSQLContainer::getPassword);
        registry.add("spring.datasource.username", postgreSQLContainer::getUsername);
    }

    @Autowired
    Jdbi jdbi;

    @Autowired
    PlatformTransactionManager transactionManager;

    private SpringTransactionAwareEventStoreUnitOfWorkFactory                       unitOfWorkFactory;
    private PostgresqlEventStore<SeparateTablePerAggregateEventStreamConfiguration> eventStore;
    private RecordingPersistedEventsCommitLifecycleCallback                         recordingCallback;

    @BeforeEach
    void setup() {
        jdbi.installPlugin(new PostgresPlugin());
        jdbi.setSqlLogger(new SqlExecutionTimeLogger());

        unitOfWorkFactory = new SpringTransactionAwareEventStoreUnitOfWorkFactory(jdbi, transactionManager);
        var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(jdbi,
                                                                                       unitOfWorkFactory,
                                                                                       new TestPersistableEventMapper(),
                                                                                       standardSingleTenantConfiguration(EssentialsJSONEventSerializers.create(),
                                                                                                                         IdentifierColumnType.UUID,
                                                                                                                         JSONColumnType.JSONB));
        eventStore = new PostgresqlEventStore<>(unitOfWorkFactory, persistenceStrategy);
        eventStore.addAggregateEventStreamConfiguration(ORDERS, AggregateIdSerializer.serializerFor(OrderId.class));
        persistenceStrategy.resetEventStorageFor(ORDERS);

        recordingCallback = new RecordingPersistedEventsCommitLifecycleCallback();
        unitOfWorkFactory.registerPersistedEventsCommitLifeCycleCallback(recordingCallback);
    }

    @AfterEach
    void cleanup() {
        unitOfWorkFactory.getCurrentUnitOfWork().ifPresent(UnitOfWork::rollback);
    }

    @Test
    void events_persisted_and_resources_registered_since_a_savepoint_are_taken_back_by_a_rollback_to_it() {
        var before     = OrderId.random();
        var rolledBack = OrderId.random();
        var after      = OrderId.random();
        var resources  = new RecordingResourceCallback();

        unitOfWorkFactory.usingUnitOfWork(uow -> {
            eventStore.appendToStream(ORDERS, before, List.of(new OrderPlaced(before)));
            uow.registerLifecycleCallbackForResource("before", resources);
            uow.savepoint("attempt");
            eventStore.appendToStream(ORDERS, rolledBack, List.of(new OrderPlaced(rolledBack)));
            uow.registerLifecycleCallbackForResource("rolled back", resources);
            uow.rollbackToSavepoint("attempt");
            eventStore.appendToStream(ORDERS, after, List.of(new OrderPlaced(after)));
            uow.registerLifecycleCallbackForResource("after", resources);
        });

        assertThat(recordingCallback.beforeCommitEvents).extracting(persistedEvent -> persistedEvent.aggregateId()).containsExactly(before, after);
        assertThat(recordingCallback.afterCommitEvents).extracting(persistedEvent -> persistedEvent.aggregateId()).containsExactly(before, after);
        assertThat(resources.beforeCommit).containsExactly("before", "after");
        assertThat(resources.afterCommit).containsExactly("before", "after");
        assertThat(streamExists(before)).isTrue();
        assertThat(streamExists(rolledBack)).as("the append was rolled back with the savepoint").isFalse();
        assertThat(streamExists(after)).isTrue();
    }

    @Test
    void what_was_done_since_a_released_savepoint_stays_in_the_unit_of_work() {
        var orderId   = OrderId.random();
        var resources = new RecordingResourceCallback();

        unitOfWorkFactory.usingUnitOfWork(uow -> {
            uow.savepoint("attempt");
            eventStore.appendToStream(ORDERS, orderId, List.of(new OrderPlaced(orderId)));
            uow.registerLifecycleCallbackForResource("kept", resources);
            uow.releaseSavepoint("attempt");
        });

        assertThat(recordingCallback.afterCommitEvents).extracting(persistedEvent -> persistedEvent.aggregateId()).containsExactly(orderId);
        assertThat(resources.afterCommit).containsExactly("kept");
        assertThat(streamExists(orderId)).isTrue();
    }

    @Test
    void a_unit_of_work_whose_nested_call_failed_commits_after_a_rollback_to_the_savepoint_before_the_call() {
        var before     = OrderId.random();
        var rolledBack = OrderId.random();

        unitOfWorkFactory.usingUnitOfWork(uow -> {
            eventStore.appendToStream(ORDERS, before, List.of(new OrderPlaced(before)));
            uow.savepoint("attempt");
            assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(nested -> {
                eventStore.appendToStream(ORDERS, rolledBack, List.of(new OrderPlaced(rolledBack)));
                throw new IllegalStateException("the nested call failed");
            })).isInstanceOf(UnitOfWorkException.class);
            uow.rollbackToSavepoint("attempt");
        });

        assertThat(recordingCallback.afterCommitEvents).extracting(persistedEvent -> persistedEvent.aggregateId()).containsExactly(before);
        assertThat(streamExists(before)).as("the unit of work committed").isTrue();
        assertThat(streamExists(rolledBack)).isFalse();
    }

    private boolean streamExists(OrderId orderId) {
        // The event stream is read lazily, so its presence is resolved inside the UnitOfWork
        return unitOfWorkFactory.withUnitOfWork(uow -> eventStore.fetchStream(ORDERS, orderId).isPresent());
    }

    private static class RecordingResourceCallback implements UnitOfWorkLifecycleCallback<String> {
        private final List<String> beforeCommit = new CopyOnWriteArrayList<>();
        private final List<String> afterCommit  = new CopyOnWriteArrayList<>();

        @Override
        public BeforeCommitProcessingStatus beforeCommit(UnitOfWork unitOfWork, List<String> associatedResources) {
            if (beforeCommit.isEmpty()) {
                beforeCommit.addAll(associatedResources);
            }
            return BeforeCommitProcessingStatus.COMPLETED;
        }

        @Override
        public void afterCommit(UnitOfWork unitOfWork, List<String> associatedResources) {
            afterCommit.addAll(associatedResources);
        }

        @Override
        public void beforeRollback(UnitOfWork unitOfWork, List<String> associatedResources, Throwable causeOfTheRollback) {
        }

        @Override
        public void afterRollback(UnitOfWork unitOfWork, List<String> associatedResources, Throwable causeOfTheRollback) {
        }
    }

    public static class OrderPlaced {
        public final OrderId orderId;

        public OrderPlaced(OrderId orderId) {
            this.orderId = orderId;
        }
    }

    private static class RecordingPersistedEventsCommitLifecycleCallback implements PersistedEventsCommitLifecycleCallback {
        private final List<PersistedEvent> beforeCommitEvents  = new CopyOnWriteArrayList<>();
        private final List<PersistedEvent> afterCommitEvents   = new CopyOnWriteArrayList<>();
        private final List<PersistedEvent> afterRollbackEvents = new CopyOnWriteArrayList<>();

        @Override
        public void beforeCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents) {
            beforeCommitEvents.addAll(persistedEvents);
        }

        @Override
        public void afterCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents) {
            afterCommitEvents.addAll(persistedEvents);
        }

        @Override
        public void afterRollback(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents) {
            afterRollbackEvents.addAll(persistedEvents);
        }
    }

    private static class TestPersistableEventMapper implements PersistableEventMapper {
        private final CorrelationId correlationId   = CorrelationId.random();
        private final EventId       causedByEventId = EventId.random();

        @Override
        public PersistableEvent map(Object aggregateId, AggregateEventStreamConfiguration aggregateEventStreamConfiguration, Object event, EventOrder eventOrder) {
            return PersistableEvent.from(EventId.random(),
                                         aggregateEventStreamConfiguration.aggregateType,
                                         aggregateId,
                                         EventTypeOrName.with(event.getClass()),
                                         event,
                                         eventOrder,
                                         EventRevision.of(1),
                                         META_DATA,
                                         OffsetDateTime.now(),
                                         causedByEventId,
                                         correlationId,
                                         null);
        }
    }
}
