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

package dk.trustworks.essentials.components.kotlin.eventsourcing.closingbooks

import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.AggregateGeneration
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksDeciderRollover
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksDecisionPolicies
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksIdSerializer
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksSetup
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.LogicalAggregateId
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.PostgresqlEventStore
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.AggregateEventStreamConfiguration
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.OptimisticAppendToStreamException
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEvent
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEventMapper
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.SeparateTablePerAggregateEventStreamConfiguration
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.SeparateTablePerAggregateTypeEventStreamConfigurationFactory
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.SeparateTablePerAggregateTypePersistenceStrategy
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventOrder
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventRevision
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventTypeOrName
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.EventMetaData
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.IdentifierColumnType
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.JSONColumnType
import dk.trustworks.essentials.components.foundation.types.CorrelationId
import dk.trustworks.essentials.components.foundation.types.EventId
import dk.trustworks.essentials.components.kotlin.eventsourcing.Decider
import org.jdbi.v3.core.Jdbi
import org.jdbi.v3.postgres.PostgresPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.OffsetDateTime
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

sealed interface CounterCommand { val counterId: String }
data class OpenCounter(override val counterId: String) : CounterCommand
data class Increment(override val counterId: String, val amount: Long) : CounterCommand

sealed interface CounterEvent { val counterId: String }
data class CounterOpened(override val counterId: String) : CounterEvent
data class Incremented(override val counterId: String, val amount: Long) : CounterEvent
data class CounterPeriodClosed(override val counterId: String, val total: Long) : CounterEvent
data class CounterCarriedForward(override val counterId: String, val total: Long) : CounterEvent

private fun total(events: List<CounterEvent>): Long =
    events.fold(0L) { total, event ->
        when (event) {
            is CounterCarriedForward -> event.total
            is Incremented -> total + event.amount
            else -> total
        }
    }

private fun opened(events: List<CounterEvent>) = events.any { it is CounterOpened || it is CounterCarriedForward }

class OpenCounterDecider : Decider<OpenCounter, CounterEvent> {
    override fun handle(cmd: OpenCounter, events: List<CounterEvent>): CounterEvent? {
        check(!opened(events)) { "Counter '${cmd.counterId}' is already opened" }
        return CounterOpened(cmd.counterId)
    }

    override fun canHandle(cmd: Any) = cmd is OpenCounter
}

class IncrementDecider : Decider<Increment, CounterEvent> {
    override fun handle(cmd: Increment, events: List<CounterEvent>): CounterEvent? {
        check(opened(events)) { "Counter '${cmd.counterId}' is not opened" }
        return if (cmd.amount == 0L) null else Incremented(cmd.counterId, cmd.amount)
    }

    override fun canHandle(cmd: Any) = cmd is Increment
}

/** Runs [beforeDeciding] and then decides as [IncrementDecider] does; implements [Decider] directly so its command type resolves. */
class RacingIncrementDecider(private val beforeDeciding: () -> Unit) : Decider<Increment, CounterEvent> {
    private val delegate = IncrementDecider()

    override fun handle(cmd: Increment, events: List<CounterEvent>): CounterEvent? {
        beforeDeciding()
        return delegate.handle(cmd, events)
    }

    override fun canHandle(cmd: Any) = cmd is Increment
}

/**
 * Closing the books for Kotlin [Decider]s, end to end against PostgreSQL.
 */
@Testcontainers
class ClosingBooksDeciderCommandHandlerAdapterIT {
    companion object {
        private val COUNTERS = AggregateType.of("Counters")

        @Container
        @JvmStatic
        val postgreSQLContainer: PostgreSQLContainer = PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("event-store")
            .withUsername("test-user")
            .withPassword("secret-password")

        private val ROLLOVER: ClosingBooksDeciderRollover<String, CounterEvent, List<CounterEvent>> =
            ClosingBooksDeciderRollover.of(
                { context -> listOf(CounterPeriodClosed(context.logicalAggregateId().value(), total(context.aggregate().state()))) },
                { logicalId, _, closedEvents -> listOf(CounterCarriedForward(logicalId.value(), total(closedEvents))) })
    }

    private val eventMapper = object : PersistableEventMapper {
        override fun map(aggregateId: Any, configuration: AggregateEventStreamConfiguration, event: Any, eventOrder: EventOrder): PersistableEvent =
            PersistableEvent.from(EventId.random(), configuration.aggregateType, aggregateId, EventTypeOrName.with(event.javaClass), event, eventOrder,
                                  EventRevision.of(1), EventMetaData(), OffsetDateTime.now(), null, CorrelationId.random(), null)
    }

    private lateinit var unitOfWorkFactory: EventStoreManagedUnitOfWorkFactory
    private lateinit var eventStore: PostgresqlEventStore<SeparateTablePerAggregateEventStreamConfiguration>
    private lateinit var setup: ClosingBooksSetup<String, String>

    @BeforeEach
    fun setUp() {
        val jdbi = Jdbi.create(postgreSQLContainer.jdbcUrl, postgreSQLContainer.username, postgreSQLContainer.password)
        jdbi.installPlugin(PostgresPlugin())
        unitOfWorkFactory = EventStoreManagedUnitOfWorkFactory(jdbi)
        unitOfWorkFactory.usingUnitOfWork { uow ->
            uow.handle().execute("DROP TABLE IF EXISTS aggregate_generations")
            uow.handle().execute("DROP TABLE IF EXISTS counters_events")
        }
        eventStore = PostgresqlEventStore(
            unitOfWorkFactory,
            SeparateTablePerAggregateTypePersistenceStrategy(
                jdbi, unitOfWorkFactory, eventMapper,
                SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardSingleTenantConfiguration(
                    EssentialsJSONEventSerializers.create(), IdentifierColumnType.TEXT, JSONColumnType.JSONB)))
        setup = ClosingBooksSetup.builder<String, String>(COUNTERS, List::class.java)
            .setLogicalAggregateIdSerializer(ClosingBooksIdSerializer.stringBased())
            .setStreamIdSerializer(ClosingBooksIdSerializer.stringBased())
            .setUnitOfWorkFactory(unitOfWorkFactory)
            .build()
    }

    @AfterEach
    fun cleanup() {
        unitOfWorkFactory.currentUnitOfWork.ifPresent { it.rollback() }
    }

    private class Handlers(val open: ClosingBooksDeciderCommandHandlerAdapter<OpenCounter, CounterEvent, String>,
                           val increment: ClosingBooksDeciderCommandHandlerAdapter<Increment, CounterEvent, String>,
                           val streams: dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksGenerationStreams<String, String, CounterEvent, List<CounterEvent>>)

    private fun handlers(incrementDecider: Decider<Increment, CounterEvent> = IncrementDecider(), onAccessEventThreshold: Long? = null): Handlers {
        val streams = eventListGenerationStreams(
            eventStore, setup, ROLLOVER, String::class.java,
            onAccessEventThreshold?.let { threshold -> ClosingBooksDecisionPolicies.closeAndOpenNextWhenAggregate { generation -> generation.eventCount() >= threshold } })
        return Handlers(ClosingBooksDeciderCommandHandlerAdapter(OpenCounterDecider(), streams, { it.counterId }, { it.counterId }),
                        ClosingBooksDeciderCommandHandlerAdapter(incrementDecider, streams, { it.counterId }, { it.counterId }),
                        streams)
    }

    private fun Handlers.handle(command: CounterCommand): Any? = unitOfWorkFactory.withUnitOfWork { ->
        if (command is OpenCounter) open.handle(command) else increment.handle(command)
    }

    private fun eventsIn(streamAggregateId: String): List<Any> = unitOfWorkFactory.withUnitOfWork { ->
        eventStore.fetchStream(COUNTERS, streamAggregateId).map { stream -> stream.events().map { it.event().deserialize<Any>() }.toList() }.orElse(listOf())
    }

    private fun openGeneration(counterId: String): Optional<AggregateGeneration<String>> = unitOfWorkFactory.withUnitOfWork { ->
        setup.coordinator().resolveCurrentGeneration(LogicalAggregateId(counterId))
    }

    @Test
    fun `the first command for a new logical aggregate opens generation 1 and lands in its stream`() {
        val handlers = handlers()

        assertEquals(CounterOpened("K-1"), handlers.handle(OpenCounter("K-1")))

        assertEquals("K-1#1", openGeneration("K-1").get().streamAggregateId())
        assertEquals(listOf<Any>(CounterOpened("K-1")), eventsIn("K-1#1"))
        assertEquals(listOf(), eventsIn("K-1"))
    }

    @Test
    fun `a rejected first command opens no generation and a command without an event appends nothing`() {
        val handlers = handlers()

        val e = assertFailsWith<Exception> { handlers.handle(Increment("K-2", 1)) }
        assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("is not opened") == true }, "the decider's rejection: $e")
        assertTrue(openGeneration("K-2").isEmpty)

        handlers.handle(OpenCounter("K-2"))
        assertNull(handlers.handle(Increment("K-2", 0)))
        assertEquals(listOf<Any>(CounterOpened("K-2")), eventsIn("K-2#1"))
    }

    @Test
    fun `a rollover carries the state forward and the deciders see only the open generation`() {
        val handlers = handlers()
        handlers.handle(OpenCounter("K-3"))
        handlers.handle(Increment("K-3", 5))
        handlers.handle(Increment("K-3", 7))

        unitOfWorkFactory.usingUnitOfWork { -> handlers.streams.rollover(LogicalAggregateId("K-3")) }
        handlers.handle(Increment("K-3", 3))

        assertEquals(listOf(CounterOpened("K-3"), Incremented("K-3", 5), Incremented("K-3", 7), CounterPeriodClosed("K-3", 12)), eventsIn("K-3#1"))
        assertEquals(listOf(CounterCarriedForward("K-3", 12), Incremented("K-3", 3)), eventsIn("K-3#2"))
        val e = assertFailsWith<Exception> { handlers.handle(OpenCounter("K-3")) }
        assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("already opened") == true }, "the opening event counts as opened: $e")
    }

    @Test
    fun `a command racing a rollover conflicts instead of landing in the closed generation`() {
        val plain = handlers()
        plain.handle(OpenCounter("K-4"))
        plain.handle(Increment("K-4", 2))

        // The rollover commits after the command loaded generation 1's events and before it appends
        val rolledOver = AtomicBoolean()
        val racing = handlers(RacingIncrementDecider {
            if (rolledOver.compareAndSet(false, true)) {
                CompletableFuture.runAsync { unitOfWorkFactory.usingUnitOfWork { -> plain.streams.rollover(LogicalAggregateId("K-4")) } }.join()
            }
        })

        val e = assertFailsWith<Exception> { racing.handle(Increment("K-4", 100)) }
        assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it is OptimisticAppendToStreamException }, "an optimistic append conflict: $e")

        assertEquals(listOf(CounterOpened("K-4"), Incremented("K-4", 2), CounterPeriodClosed("K-4", 2)), eventsIn("K-4#1"))
        assertEquals(listOf<Any>(CounterCarriedForward("K-4", 2)), eventsIn("K-4#2"))
    }

    @Test
    fun `the on-access policy rolls over before the command`() {
        val handlers = handlers(onAccessEventThreshold = 3)
        handlers.handle(OpenCounter("K-5"))
        handlers.handle(Increment("K-5", 1))
        handlers.handle(Increment("K-5", 1))

        handlers.handle(Increment("K-5", 1))

        assertEquals(listOf(CounterOpened("K-5"), Incremented("K-5", 1), Incremented("K-5", 1), CounterPeriodClosed("K-5", 2)), eventsIn("K-5#1"))
        assertEquals(listOf(CounterCarriedForward("K-5", 2), Incremented("K-5", 1)), eventsIn("K-5#2"))
    }
}
