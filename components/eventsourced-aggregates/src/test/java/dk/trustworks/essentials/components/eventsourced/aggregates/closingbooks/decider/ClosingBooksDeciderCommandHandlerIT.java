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

package dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.decider;

import dk.trustworks.essentials.components.eventsourced.aggregates.TestPersistableEventMapper;
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.*;
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.decider.CounterDecider.*;
import dk.trustworks.essentials.components.eventsourced.aggregates.decider.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.OptimisticAppendToStreamException;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.postgresql.SqlExecutionTimeLogger;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.postgres.PostgresPlugin;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

/**
 * Closing the books for a typed {@link Decider}, end to end against PostgreSQL, with a neutral counter aggregate.
 */
@Testcontainers
class ClosingBooksDeciderCommandHandlerIT {
    private static final AggregateType COUNTERS = AggregateType.of("Counters");

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = new PostgreSQLContainer("postgres:18.4").withDatabaseName("event-store")
                                                                                                               .withUsername("test-user")
                                                                                                               .withPassword("secret-password");

    private static final ClosingBooksDeciderRollover<String, CounterEvent, CounterState> ROLLOVER =
            ClosingBooksDeciderRollover.of(context -> List.of(new CounterPeriodClosed(context.logicalAggregateId().value(), context.aggregate().state().total())),
                                           (logicalId, nextGeneration, closedState) -> List.of(new CounterCarriedForward(logicalId.value(), closedState.total())));

    private EventStoreManagedUnitOfWorkFactory                                                     unitOfWorkFactory;
    private PostgresqlEventStore<SeparateTablePerAggregateEventStreamConfiguration>                eventStore;
    private ClosingBooksSetup<String, String>                                                      setup;
    private ClosingBooksDeciderCommandHandler<String, String, CounterCommand, CounterEvent, String, CounterState> handler;

    @BeforeEach
    void setup() {
        var jdbi = Jdbi.create(postgreSQLContainer.getJdbcUrl(), postgreSQLContainer.getUsername(), postgreSQLContainer.getPassword());
        jdbi.installPlugin(new PostgresPlugin());
        jdbi.setSqlLogger(new SqlExecutionTimeLogger());
        unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);
        // The container is shared across methods, so reset what this class writes
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            uow.handle().execute("DROP TABLE IF EXISTS aggregate_generations");
            uow.handle().execute("DROP TABLE IF EXISTS counters_events");
        });
        eventStore = new PostgresqlEventStore<>(unitOfWorkFactory,
                                                new SeparateTablePerAggregateTypePersistenceStrategy(jdbi,
                                                                                                     unitOfWorkFactory,
                                                                                                     new TestPersistableEventMapper(),
                                                                                                     SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardSingleTenantConfiguration(EssentialsJSONEventSerializers.create(),
                                                                                                                                                                                                    IdentifierColumnType.TEXT,
                                                                                                                                                                                                    JSONColumnType.JSONB)));
        setup = ClosingBooksSetup.<String, String>builder(COUNTERS, CounterState.class)
                                 .setLogicalAggregateIdSerializer(ClosingBooksIdSerializer.stringBased())
                                 .setStreamIdSerializer(ClosingBooksIdSerializer.stringBased())
                                 .setUnitOfWorkFactory(unitOfWorkFactory)
                                 .build();
        handler = handlerBuilder(new CounterDecider()).build();
    }

    @AfterEach
    void cleanup() {
        unitOfWorkFactory.getCurrentUnitOfWork().ifPresent(UnitOfWork::rollback);
        assertThat(unitOfWorkFactory.getCurrentUnitOfWork()).isEmpty();
    }

    private ClosingBooksDeciderCommandHandler.Builder<String, String, CounterCommand, CounterEvent, String, CounterState> handlerBuilder(Decider<CounterCommand, CounterEvent, String, CounterState> decider) {
        return ClosingBooksDeciderCommandHandler.<String, String, CounterCommand, CounterEvent, String, CounterState>builder()
                                                .setEventStore(eventStore)
                                                .setClosingBooksSetup(setup)
                                                .setStreamIdType(String.class)
                                                .setLogicalAggregateIdFromCommandResolver(cmd -> Optional.of(cmd.counterId()))
                                                .setLogicalAggregateIdFromEventResolver(event -> Optional.of(event.counterId()))
                                                .setDecider(decider)
                                                .setRollover(ROLLOVER);
    }

    private HandlerResult<String, CounterEvent> handle(CounterCommand command) {
        return unitOfWorkFactory.withUnitOfWork(() -> handler.handle(command));
    }

    private List<Object> eventsIn(String streamAggregateId) {
        return unitOfWorkFactory.withUnitOfWork(() -> eventStore.fetchStream(COUNTERS, streamAggregateId)
                                                                .map(stream -> stream.events().map(e -> e.event().deserialize()).toList())
                                                                .orElse(List.of()));
    }

    private Optional<AggregateGeneration<String>> openGeneration(String counterId) {
        return unitOfWorkFactory.withUnitOfWork(() -> setup.coordinator().resolveCurrentGeneration(new LogicalAggregateId<>(counterId)));
    }

    @Test
    void the_first_command_for_a_new_logical_aggregate_opens_generation_1_and_lands_in_its_stream() {
        handle(new OpenCounter("C-1")).shouldSucceedWith(new CounterOpened("C-1"));

        assertThat(openGeneration("C-1")).hasValueSatisfying(generation -> assertThat(generation.streamAggregateId()).isEqualTo("C-1#1"));
        assertThat(eventsIn("C-1#1")).containsExactly(new CounterOpened("C-1"));
        assertThat(eventsIn("C-1")).as("nothing is in the un-numbered stream").isEmpty();
    }

    @Test
    void a_rejected_first_command_opens_no_generation() {
        handle(new Increment("C-2", 1)).shouldFailWith("Counter 'C-2' is not opened");

        assertThat(openGeneration("C-2")).isEmpty();
    }

    @Test
    void a_rollover_closes_the_generation_and_carries_the_state_forward() {
        handle(new OpenCounter("C-3"));
        handle(new Increment("C-3", 5));
        handle(new Increment("C-3", 7));

        var next = unitOfWorkFactory.withUnitOfWork(() -> handler.rollover(new LogicalAggregateId<>("C-3")));
        handle(new Increment("C-3", 3)).shouldSucceedWith(new Incremented("C-3", 3));

        assertThat(next.streamAggregateId()).isEqualTo("C-3#2");
        assertThat(eventsIn("C-3#1")).containsExactly(new CounterOpened("C-3"),
                                                      new Incremented("C-3", 5),
                                                      new Incremented("C-3", 7),
                                                      new CounterPeriodClosed("C-3", 12));
        assertThat(eventsIn("C-3#2")).containsExactly(new CounterCarriedForward("C-3", 12),
                                                      new Incremented("C-3", 3));
        assertThat(unitOfWorkFactory.withUnitOfWork(() -> setup.coordinator().loadGenerations(new LogicalAggregateId<>("C-3"))))
                .extracting(AggregateGeneration::isOpen)
                .containsExactly(false, true);
    }

    @Test
    void a_command_racing_a_rollover_conflicts_instead_of_landing_in_the_closed_generation() {
        handle(new OpenCounter("C-4"));
        handle(new Increment("C-4", 2));

        // The rollover commits after the command loaded generation 1's state and before it appends
        var rolledOver   = new AtomicBoolean();
        var rollingDecider = new CounterDecider() {
            @Override
            public HandlerResult<String, CounterEvent> handle(CounterCommand cmd, CounterState state) {
                if (rolledOver.compareAndSet(false, true)) {
                    CompletableFuture.runAsync(() -> unitOfWorkFactory.usingUnitOfWork(() -> handler.rollover(new LogicalAggregateId<>("C-4")))).join();
                }
                return super.handle(cmd, state);
            }
        };
        var racingHandler = handlerBuilder(rollingDecider).build();

        assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(() -> racingHandler.handle(new Increment("C-4", 100))))
                .satisfies(e -> assertThat(hasCause(e, OptimisticAppendToStreamException.class)).as("an optimistic append conflict: " + e).isTrue());

        assertThat(eventsIn("C-4#1")).containsExactly(new CounterOpened("C-4"),
                                                      new Incremented("C-4", 2),
                                                      new CounterPeriodClosed("C-4", 2));
        assertThat(eventsIn("C-4#2")).containsExactly(new CounterCarriedForward("C-4", 2));
    }

    @Test
    void the_on_access_policy_rolls_over_before_the_command_and_the_command_runs_on_the_next_generation() {
        handler = handlerBuilder(new CounterDecider())
                .setOnAccessPolicy(ClosingBooksDecisionPolicies.closeAndOpenNextWhenAggregate(generation -> generation.eventCount() >= 3))
                .build();
        handle(new OpenCounter("C-5"));
        handle(new Increment("C-5", 1));
        handle(new Increment("C-5", 1));

        handle(new Increment("C-5", 1)).shouldSucceedWith(new Incremented("C-5", 1));

        assertThat(eventsIn("C-5#1")).containsExactly(new CounterOpened("C-5"),
                                                      new Incremented("C-5", 1),
                                                      new Incremented("C-5", 1),
                                                      new CounterPeriodClosed("C-5", 2));
        assertThat(eventsIn("C-5#2")).containsExactly(new CounterCarriedForward("C-5", 2),
                                                      new Incremented("C-5", 1));
    }

    @Test
    void a_command_for_a_logical_aggregate_whose_books_are_closed_is_refused() {
        handle(new OpenCounter("C-6"));
        unitOfWorkFactory.usingUnitOfWork(() -> setup.generationRepository().closeCurrentGeneration(COUNTERS, new LogicalAggregateId<>("C-6")));

        assertThatThrownBy(() -> handle(new OpenCounter("C-6")))
                .satisfies(e -> assertThat(hasCause(e, IllegalStateException.class)).as(e.toString()).isTrue())
                .hasMessageContaining("are closed");
        assertThat(eventsIn("C-6#2")).isEmpty();
    }

    @Test
    void a_rollover_without_closing_events_is_refused_and_rolls_nothing() {
        handle(new OpenCounter("C-7"));
        handler = handlerBuilder(new CounterDecider())
                .setRollover(ClosingBooksDeciderRollover.of(context -> List.of(), (logicalId, next, state) -> List.of()))
                .build();

        assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(() -> handler.rollover(new LogicalAggregateId<>("C-7"))))
                .hasMessageContaining("no closing events");
        assertThat(openGeneration("C-7")).hasValueSatisfying(generation -> assertThat(generation.generation()).isEqualTo(1L));
    }

    @Test
    void a_scheduled_scan_rolls_a_decider_generation_with_the_handlers_loader_and_rollover() {
        handle(new OpenCounter("C-8"));
        handle(new Increment("C-8", 4));
        handle(new OpenCounter("C-9"));

        var scanProcessor = DefaultClosingBooksScheduledScanProcessor.<String, ClosingBooksDeciderState<CounterState>>builder()
                                                                     .setAggregateType(COUNTERS)
                                                                     .setGenerationRepository((ClosingBooksOpenGenerationRepository<String>) setup.generationRepository())
                                                                     .setCoordinator(setup.coordinator())
                                                                     .setAggregateLoader(handler.aggregateLoader())
                                                                     .setPolicy(ClosingBooksDecisionPolicies.closeAndOpenNextWhenAggregate(generation -> generation.eventCount() >= 2))
                                                                     .setScanRollover(handler.asScanRollover())
                                                                     .build();
        scanProcessor.processNextBatch(10);

        assertThat(eventsIn("C-8#1")).containsExactly(new CounterOpened("C-8"),
                                                      new Incremented("C-8", 4),
                                                      new CounterPeriodClosed("C-8", 4));
        assertThat(eventsIn("C-8#2")).containsExactly(new CounterCarriedForward("C-8", 4));
        assertThat(openGeneration("C-9")).as("below the threshold, so kept open")
                                         .hasValueSatisfying(generation -> assertThat(generation.generation()).isEqualTo(1L));
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        for (var cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
