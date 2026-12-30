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

import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksDeciderRollover
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksDeciderState
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksDecisionPolicy
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksGenerationStreams
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.ClosingBooksSetup
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.LogicalAggregateId
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore
import dk.trustworks.essentials.components.kotlin.eventsourcing.Decider
import dk.trustworks.essentials.reactive.command.CommandHandler
import dk.trustworks.essentials.shared.types.GenericType
import org.slf4j.LoggerFactory
import java.util.Optional

/**
 * Closing the books for a Kotlin [Decider]: a [CommandHandler] that runs each command against the open generation of the
 * logical aggregate it addresses. Create one per decider; all deciders of one aggregate type share one
 * [ClosingBooksGenerationStreams], built with [eventListGenerationStreams].
 *
 * The decider receives only the open generation's events - its opening events first - so the
 * [ClosingBooksDeciderRollover]'s opening events must carry everything any decider of the aggregate type checks in its
 * history. The generation handling (first generation opened only when the decider returns an event, appends at the
 * expected event order, rollover with closing and opening events, the opt-in on-access policy, closed books refused) is
 * [ClosingBooksGenerationStreams]'s.
 *
 * Requires `eventsourced-aggregates` on the class path: `kotlin-eventsourcing` declares it optional, so add it to the
 * application. Register the adapter with `commandBus.addCommandHandler(adapter)` rather than through
 * `DeciderAndAggregateTypeConfigurator`, which registers the aggregate type with the logical id type, while a
 * closing-books aggregate type's streams are named by generation stream ids. Every command must be handled inside a
 * unit of work.
 *
 * @param decider the decider
 * @param generationStreams the aggregate type's generation streams, shared by all its deciders
 * @param commandLogicalAggregateIdResolver the logical id a command addresses; `null` for a command that creates an aggregate
 * @param eventLogicalAggregateIdResolver the logical id of an event; used for a command whose id is `null`
 */
class ClosingBooksDeciderCommandHandlerAdapter<CMD : Any, EVENT : Any, LOGICAL_ID : Any>(
    private val decider: Decider<CMD, EVENT>,
    private val generationStreams: ClosingBooksGenerationStreams<LOGICAL_ID, *, EVENT, List<EVENT>>,
    private val commandLogicalAggregateIdResolver: (CMD) -> LOGICAL_ID?,
    private val eventLogicalAggregateIdResolver: (EVENT) -> LOGICAL_ID?
) : CommandHandler {
    private val deciderHandlesCommandOfType: Class<*> =
        GenericType.resolveGenericTypeForInterface(decider.javaClass, Decider::class.java, 0)
            ?: throw IllegalArgumentException("Couldn't resolve the command type from ${decider::class.qualifiedName}")
    private val log = LoggerFactory.getLogger(javaClass.name + ".${decider::class.simpleName}")

    override fun canHandle(commandType: Class<*>?): Boolean = commandType == deciderHandlesCommandOfType

    override fun handledCommandTypes(): Set<Class<*>> = setOf(deciderHandlesCommandOfType)

    /**
     * @return the event the decider returned and that was appended, or `null` when it returned none
     */
    @Suppress("UNCHECKED_CAST")
    override fun handle(command: Any): Any? {
        val cmd = command as CMD
        val current = generationStreams.current(Optional.ofNullable(commandLogicalAggregateIdResolver(cmd)).map { LogicalAggregateId(it) })
        val event = decider.handle(cmd, current.state())
        if (event == null) {
            log.debug("[{}] Command '{}' for logical aggregate '{}' resulted in no event", generationStreams.aggregateType(), deciderHandlesCommandOfType, current.logicalAggregateId())
            return null
        }
        generationStreams.append(current, listOf(event)) { Optional.ofNullable(eventLogicalAggregateIdResolver(it)) }
        return event
    }
}

/**
 * The [ClosingBooksGenerationStreams] for Kotlin [Decider]s of one aggregate type: a generation's events are collected
 * into the list a decider receives. Share the result between the aggregate type's [ClosingBooksDeciderCommandHandlerAdapter]s.
 *
 * @param eventStore the event store; must share its unit-of-work factory with [setup]
 * @param setup the aggregate type's closing-books setup
 * @param rollover the closing and opening events of a rollover; its state is the generation's list of events
 * @param streamIdType registers the aggregate type on the event store with this stream id type when it is not registered yet
 * @param onAccessPolicy evaluated before every command against an existing generation; `null` for none
 */
fun <LOGICAL_ID : Any, STREAM_ID : Any, EVENT : Any> eventListGenerationStreams(
    eventStore: ConfigurableEventStore<*>,
    setup: ClosingBooksSetup<LOGICAL_ID, STREAM_ID>,
    rollover: ClosingBooksDeciderRollover<LOGICAL_ID, EVENT, List<EVENT>>,
    streamIdType: Class<STREAM_ID>? = null,
    onAccessPolicy: ClosingBooksDecisionPolicy<LOGICAL_ID, ClosingBooksDeciderState<List<EVENT>>>? = null
): ClosingBooksGenerationStreams<LOGICAL_ID, STREAM_ID, EVENT, List<EVENT>> {
    val builder = ClosingBooksGenerationStreams.builder<LOGICAL_ID, STREAM_ID, EVENT, List<EVENT>>()
        .setEventStore(eventStore)
        .setClosingBooksSetup(setup)
        .setInitialState { emptyList() }
        .setEvolver { events, event -> events + event }
        .setRollover(rollover)
    streamIdType?.let { builder.setStreamIdType(it) }
    onAccessPolicy?.let { builder.setOnAccessPolicy(it) }
    return builder.build()
}
