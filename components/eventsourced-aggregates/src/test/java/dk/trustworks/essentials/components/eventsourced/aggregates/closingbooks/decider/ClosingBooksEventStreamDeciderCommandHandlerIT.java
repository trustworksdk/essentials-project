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
import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamDecider;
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
 * Closing the books for {@link EventStreamDecider}s, end to end against PostgreSQL: one decider per command, both on the
 * same counter aggregate, seeing only the open generation's events.
 */
@Testcontainers
class ClosingBooksEventStreamDeciderCommandHandlerIT {
    private static final AggregateType COUNTERS = AggregateType.of("Counters");

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = new PostgreSQLContainer("postgres:18.4").withDatabaseName("event-store")
                                                                                                               .withUsername("test-user")
                                                                                                               .withPassword("secret-password");

    /** The counter's total in a generation's events: the carried-forward total plus the increments. */
    static long total(List<Object> events) {
        long total = 0;
        for (var event : events) {
            if (event instanceof CounterCarriedForward carried) {
                total = carried.total();
            } else if (event instanceof Incremented incremented) {
                total += incremented.amount();
            }
        }
        return total;
    }

    static boolean opened(List<Object> events) {
        return events.stream().anyMatch(event -> event instanceof CounterOpened || event instanceof CounterCarriedForward);
    }

    static class OpenCounterDecider implements EventStreamDecider<OpenCounter, Object> {
        @Override
        public Optional<Object> handle(OpenCounter command, List<Object> events) {
            if (opened(events)) {
                throw new IllegalStateException("Counter '" + command.counterId() + "' is already opened");
            }
            return Optional.of(new CounterOpened(command.counterId()));
        }

        @Override
        public boolean canHandle(Class<?> command) {
            return OpenCounter.class.equals(command);
        }
    }

    static class IncrementDecider implements EventStreamDecider<Increment, Object> {
        @Override
        public Optional<Object> handle(Increment command, List<Object> events) {
            if (!opened(events)) {
                throw new IllegalStateException("Counter '" + command.counterId() + "' is not opened");
            }
            return command.amount() == 0 ? Optional.empty() : Optional.of(new Incremented(command.counterId(), command.amount()));
        }

        @Override
        public boolean canHandle(Class<?> command) {
            return Increment.class.equals(command);
        }
    }

    private static final ClosingBooksDeciderRollover<String, Object, List<Object>> ROLLOVER =
            ClosingBooksDeciderRollover.of(context -> List.of(new CounterPeriodClosed(context.logicalAggregateId().value(), total(context.aggregate().state()))),
                                           (logicalId, nextGeneration, closedEvents) -> List.of(new CounterCarriedForward(logicalId.value(), total(closedEvents))));

    private EventStoreManagedUnitOfWorkFactory                                      unitOfWorkFactory;
    private PostgresqlEventStore<SeparateTablePerAggregateEventStreamConfiguration> eventStore;
    private ClosingBooksSetup<String, String>                                       setup;
    private ClosingBooksEventStreamDeciderCommandHandler<String, String>            handler;

    @BeforeEach
    void setup() {
        var jdbi = Jdbi.create(postgreSQLContainer.getJdbcUrl(), postgreSQLContainer.getUsername(), postgreSQLContainer.getPassword());
        jdbi.installPlugin(new PostgresPlugin());
        jdbi.setSqlLogger(new SqlExecutionTimeLogger());
        unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);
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
        setup = ClosingBooksSetup.<String, String>builder(COUNTERS, List.class)
                                 .setLogicalAggregateIdSerializer(ClosingBooksIdSerializer.stringBased())
                                 .setStreamIdSerializer(ClosingBooksIdSerializer.stringBased())
                                 .setUnitOfWorkFactory(unitOfWorkFactory)
                                 .build();
        handler = handlerBuilder(List.of(new OpenCounterDecider(), new IncrementDecider())).build();
    }

    @AfterEach
    void cleanup() {
        unitOfWorkFactory.getCurrentUnitOfWork().ifPresent(UnitOfWork::rollback);
        assertThat(unitOfWorkFactory.getCurrentUnitOfWork()).isEmpty();
    }

    private ClosingBooksEventStreamDeciderCommandHandler.Builder<String, String> handlerBuilder(List<EventStreamDecider<?, ?>> deciders) {
        return ClosingBooksEventStreamDeciderCommandHandler.<String, String>builder()
                                                           .setEventStore(eventStore)
                                                           .setClosingBooksSetup(setup)
                                                           .setStreamIdType(String.class)
                                                           .setLogicalAggregateIdFromCommandResolver(cmd -> Optional.of(((CounterCommand) cmd).counterId()))
                                                           .setLogicalAggregateIdFromEventResolver(event -> Optional.of(((CounterEvent) event).counterId()))
                                                           .setDeciders(deciders)
                                                           .setRollover(ROLLOVER);
    }

    private Object handle(Object command) {
        return unitOfWorkFactory.withUnitOfWork(() -> handler.handle(command));
    }

    private List<Object> eventsIn(String streamAggregateId) {
        return unitOfWorkFactory.withUnitOfWork(() -> eventStore.fetchStream(COUNTERS, streamAggregateId)
                                                                .map(stream -> stream.events().map(e -> (Object) e.event().deserialize()).toList())
                                                                .orElse(List.of()));
    }

    private Optional<AggregateGeneration<String>> openGeneration(String counterId) {
        return unitOfWorkFactory.withUnitOfWork(() -> setup.coordinator().resolveCurrentGeneration(new LogicalAggregateId<>(counterId)));
    }

    @Test
    void the_handler_routes_each_command_type_to_its_decider() {
        assertThat(handler.handledCommandTypes()).containsExactlyInAnyOrder(OpenCounter.class, Increment.class);
        assertThat(handler.canHandle(Increment.class)).isTrue();
        assertThat(handler.canHandle(String.class)).isFalse();
    }

    @Test
    void the_first_command_for_a_new_logical_aggregate_opens_generation_1_and_lands_in_its_stream() {
        assertThat(handle(new OpenCounter("E-1"))).isEqualTo(new CounterOpened("E-1"));

        assertThat(openGeneration("E-1")).hasValueSatisfying(generation -> assertThat(generation.streamAggregateId()).isEqualTo("E-1#1"));
        assertThat(eventsIn("E-1#1")).containsExactly(new CounterOpened("E-1"));
        assertThat(eventsIn("E-1")).as("nothing is in the un-numbered stream").isEmpty();
    }

    @Test
    void a_rejected_first_command_opens_no_generation() {
        assertThatThrownBy(() -> handle(new Increment("E-2", 1))).hasMessageContaining("is not opened");

        assertThat(openGeneration("E-2")).isEmpty();
    }

    @Test
    void a_command_without_an_event_appends_nothing() {
        handle(new OpenCounter("E-3"));

        assertThat(handle(new Increment("E-3", 0))).isNull();
        assertThat(eventsIn("E-3#1")).containsExactly(new CounterOpened("E-3"));
    }

    @Test
    void a_rollover_carries_the_state_forward_and_the_deciders_see_only_the_open_generation() {
        handle(new OpenCounter("E-4"));
        handle(new Increment("E-4", 5));
        handle(new Increment("E-4", 7));

        unitOfWorkFactory.usingUnitOfWork(() -> handler.rollover(new LogicalAggregateId<>("E-4")));
        handle(new Increment("E-4", 3));

        assertThat(eventsIn("E-4#1")).containsExactly(new CounterOpened("E-4"),
                                                      new Incremented("E-4", 5),
                                                      new Incremented("E-4", 7),
                                                      new CounterPeriodClosed("E-4", 12));
        assertThat(eventsIn("E-4#2")).containsExactly(new CounterCarriedForward("E-4", 12),
                                                      new Incremented("E-4", 3));
        assertThatThrownBy(() -> handle(new OpenCounter("E-4"))).as("the opening event counts as opened")
                                                                .hasMessageContaining("already opened");
    }

    @Test
    void a_command_racing_a_rollover_conflicts_instead_of_landing_in_the_closed_generation() {
        handle(new OpenCounter("E-5"));
        handle(new Increment("E-5", 2));

        // The rollover commits after the command loaded generation 1's events and before it appends
        var rolledOver = new AtomicBoolean();
        var racingIncrement = new IncrementDecider() {
            @Override
            public Optional<Object> handle(Increment command, List<Object> events) {
                if (rolledOver.compareAndSet(false, true)) {
                    CompletableFuture.runAsync(() -> unitOfWorkFactory.usingUnitOfWork(() -> handler.rollover(new LogicalAggregateId<>("E-5")))).join();
                }
                return super.handle(command, events);
            }
        };
        var racingHandler = handlerBuilder(List.of(new OpenCounterDecider(), racingIncrement)).build();

        assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(() -> racingHandler.handle(new Increment("E-5", 100))))
                .satisfies(e -> assertThat(hasCause(e, OptimisticAppendToStreamException.class)).as("an optimistic append conflict: " + e).isTrue());

        assertThat(eventsIn("E-5#1")).containsExactly(new CounterOpened("E-5"),
                                                      new Incremented("E-5", 2),
                                                      new CounterPeriodClosed("E-5", 2));
        assertThat(eventsIn("E-5#2")).containsExactly(new CounterCarriedForward("E-5", 2));
    }

    @Test
    void the_on_access_policy_rolls_over_before_the_command() {
        handler = handlerBuilder(List.of(new OpenCounterDecider(), new IncrementDecider()))
                .setOnAccessPolicy(ClosingBooksDecisionPolicies.closeAndOpenNextWhenAggregate(generation -> generation.eventCount() >= 3))
                .build();
        handle(new OpenCounter("E-6"));
        handle(new Increment("E-6", 1));
        handle(new Increment("E-6", 1));

        handle(new Increment("E-6", 1));

        assertThat(eventsIn("E-6#1")).containsExactly(new CounterOpened("E-6"),
                                                      new Incremented("E-6", 1),
                                                      new Incremented("E-6", 1),
                                                      new CounterPeriodClosed("E-6", 2));
        assertThat(eventsIn("E-6#2")).containsExactly(new CounterCarriedForward("E-6", 2),
                                                      new Incremented("E-6", 1));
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
