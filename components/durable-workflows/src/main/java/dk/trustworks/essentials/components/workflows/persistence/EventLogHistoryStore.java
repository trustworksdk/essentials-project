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

import dk.trustworks.essentials.types.LongRange;
import dk.trustworks.essentials.components.eventlog.processor.EventLogAggregateEventStreamConfiguration;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.OptimisticAppendToStreamException;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.*;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The persistent {@link HistoryStore}: one event-log aggregate type {@code wf_<name>} per workflow type, one stream per
 * instance generation (aggregate id = the workflow id for generation 0, {@code <workflowId>~<n>} for generation
 * {@code n > 0}, decision G3; {@link #generation(int)} picks the generation),
 * one event per {@link HistoryEvent}, serialized with {@link WorkflowJson} under its stable {@link HistoryEventNames event
 * name} {@code wf.<RecordName>} (decision G32), never its class name.
 * <p>
 * Every call needs an active unit of work of the event store's {@code UnitOfWorkFactory}: loads read and appends write
 * in it, so a transition's appends commit with whatever else the unit of work does. {@link #append} appends after event
 * order {@code expectedSize - 1} and turns a lost optimistic check ({@link OptimisticAppendToStreamException}) into a
 * {@link ConcurrentHistoryAppendException}. After a lost check the transaction must be rolled back (the event log's
 * rule); {@link EventLogDurableWorkflows} rolls back to a savepoint and retries.
 */
public final class EventLogHistoryStore implements HistoryStore {
    /** Prefix of every workflow type's aggregate type */
    public static final String AGGREGATE_TYPE_PREFIX = "wf_";

    private final ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore;
    private final int                                                               generation;

    /**
     * One entry of a loaded history with the id of the event that stores it, for {@code CausationContext}.
     */
    public record Entry(HistoryEvent event, EventId eventId) {
    }

    public EventLogHistoryStore(ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore) {
        this(eventStore, 0);
    }

    private EventLogHistoryStore(ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore, int generation) {
        this.eventStore = requireNonNull(eventStore, "No eventStore provided");
        this.generation = generation;
    }

    /**
     * @return a store over the same event store that reads and writes stream generation {@code generation}
     * ({@code <workflowId>~<generation>}, decision G3)
     */
    @Override
    public EventLogHistoryStore generation(int generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("Generation " + generation + " is negative");
        }
        return generation == this.generation ? this : new EventLogHistoryStore(eventStore, generation);
    }

    /**
     * @return {@code wf_<name>}
     * @throws dk.trustworks.essentials.components.foundation.postgresql.InvalidTableOrColumnNameException when the
     *                                                                                                      result is not a valid table name
     */
    public static AggregateType aggregateType(WorkflowName name) {
        var type = AGGREGATE_TYPE_PREFIX + requireNonNull(name, "No name provided");
        PostgresqlUtil.checkIsValidTableOrColumnName(type);
        return AggregateType.of(type);
    }

    /**
     * Registers {@code wf_<name>} with the event store (and so with the event log, which creates its tables) with the
     * {@link HistoryEventSerializer} of {@link WorkflowJson} and string aggregate ids.
     */
    public void register(WorkflowName name) {
        eventStore.addAggregateEventStreamConfiguration(new EventLogAggregateEventStreamConfiguration(aggregateType(name),
                                                                                                      WorkflowJson.eventSerializer(),
                                                                                                      AggregateIdSerializer.serializerFor(String.class),
                                                                                                      new TenantSerializer.NoSupportForMultiTenancySerializer()));
    }

    /**
     * @return the instance's history with the event id of each entry; empty when the stream does not exist
     */
    public List<Entry> loadEntries(WorkflowName type, WorkflowId id) {
        return loadEntries(type, streamId(id, generation), LongRange.from(0));
    }

    /**
     * @return the entries from position {@code fromOrder} (0-based) on; a snapshot's tail (phase 8)
     */
    public List<Entry> loadEntriesFrom(WorkflowName type, WorkflowId id, long fromOrder) {
        return loadEntries(type, streamId(id, generation), LongRange.from(fromOrder));
    }

    /**
     * @return the entry at position {@code order} (0-based), read alone
     * @throws IllegalStateException when the history has no entry at that position
     */
    Entry loadEntry(WorkflowName type, WorkflowId id, long order) {
        var streamId = streamId(id, generation);
        var entries = loadEntries(type, streamId, LongRange.only(order));
        if (entries.isEmpty()) {
            throw new IllegalStateException("Workflow " + type + "/" + streamId + " has no entry at position " + order + " of its history");
        }
        return entries.getFirst();
    }

    /**
     * @return the history entries of stream {@code streamId} up to and including event order {@code upToEventOrder}, as
     * the instances view reads them: never past the event it was delivered
     */
    List<HistoryEvent> load(WorkflowName type, String streamId, long upToEventOrder) {
        return loadEntries(type, streamId, LongRange.between(0, upToEventOrder)).stream().map(Entry::event).toList();
    }

    private List<Entry> loadEntries(WorkflowName type, String streamId, LongRange eventOrders) {
        var stream = eventStore.fetchStream(aggregateType(type), streamId, eventOrders);
        if (stream.isEmpty()) {
            return List.of();
        }
        var entries = new ArrayList<Entry>();
        for (var event : stream.get().eventList()) {
            HistoryEvent historyEvent;
            try {
                historyEvent = HistoryEventSerializer.deserialize(event.event());
            } catch (IllegalStateException e) {
                throw new IllegalStateException("Workflow " + type + "/" + streamId + " has an event in its history stream that is not a workflow history record: " +
                                                e.getMessage(), e);
            }
            entries.add(new Entry(historyEvent, event.eventId()));
        }
        return entries;
    }

    @Override
    public List<HistoryEvent> load(WorkflowName type, WorkflowId id) {
        return loadEntries(type, id).stream().map(Entry::event).toList();
    }

    @Override
    public void append(WorkflowName type, WorkflowId id, int expectedSize, List<HistoryEvent> events) {
        requireNonNull(events, "No events provided");
        if (events.isEmpty()) {
            return;
        }
        try {
            eventStore.appendToStream(aggregateType(type), streamId(id, generation), Optional.of((long) expectedSize - 1), List.copyOf(events));
        } catch (OptimisticAppendToStreamException e) {
            throw new ConcurrentHistoryAppendException("History of " + type + "/" + streamId(id, generation) + " has grown past the " + expectedSize +
                                                       " entries the transition was computed from", e);
        }
    }

    /**
     * @return the aggregate id of the instance's stream of generation {@code generation}: the workflow id itself for
     * generation 0, {@code <workflowId>~<generation>} after it (decision G3; a workflow id holds no {@code ~}, G68)
     */
    public static String streamId(WorkflowId id, int generation) {
        requireNonNull(id, "No id provided");
        return generation == 0 ? id.toString() : id + "~" + generation;
    }
}
