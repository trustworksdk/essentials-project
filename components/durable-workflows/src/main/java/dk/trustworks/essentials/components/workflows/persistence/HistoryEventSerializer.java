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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.EventMetaData;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.*;
import dk.trustworks.essentials.components.foundation.json.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventName;
import tools.jackson.databind.ObjectMapper;

import static dk.trustworks.essentials.shared.Exceptions.rethrowIfCriticalError;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;
import static dk.trustworks.essentials.shared.MessageFormatter.msg;

/**
 * The {@link JSONEventSerializer} of the {@code wf_<name>} stream configurations. It writes each {@link HistoryEvent}
 * with {@link WorkflowJson#mapper()} under its stable {@link HistoryEventNames event name} ({@code wf.<RecordName>},
 * decision G32) instead of its class name, the event store's {@code EventName} variant of an event type.
 * <p>
 * The event store hands back an event persisted under an {@code EventName} as raw JSON ({@code EventJSON#deserialize()}
 * only resolves class names), so a history is read with {@link #deserialize(EventJSON)}, which maps the name back to the
 * record class. Metadata is written as {@code Jackson3JSONEventSerializer} writes it.
 */
public final class HistoryEventSerializer extends Jackson3JSONSerializer implements JSONEventSerializer {

    HistoryEventSerializer(ObjectMapper objectMapper) {
        super(objectMapper);
    }

    /**
     * @throws IllegalArgumentException when {@code objectToSerialize} is not a {@link HistoryEvent}: only history records
     *                                  are appended to a {@code wf_<name>} stream
     */
    @Override
    public EventJSON serializeEvent(Object objectToSerialize) {
        requireNonNull(objectToSerialize, "No objectToSerialize provided");
        if (!(objectToSerialize instanceof HistoryEvent record)) {
            throw new IllegalArgumentException(msg("Only workflow history records are appended to a workflow stream, not a {}",
                                                   objectToSerialize.getClass().getName()));
        }
        var name = HistoryEventNames.nameOf(record);
        try {
            return new EventJSON(this, record, name, objectMapper.writeValueAsString(record));
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            throw new JSONSerializationException(msg("Failed to serialize {} to JSON", name), e);
        }
    }

    @Override
    public EventMetaDataJSON serializeMetaData(EventMetaData metaData) {
        requireNonNull(metaData, "No metaData provided");
        try {
            return new EventMetaDataJSON(this, metaData, metaData.getClass().getName(), objectMapper.writeValueAsString(metaData));
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            throw new JSONSerializationException(msg("Failed to serialize {} to JSON", metaData.getClass().getName()), e);
        }
    }

    /**
     * @return the history record stored in {@code event}: the payload just appended when the event store still holds it,
     * otherwise its JSON read as the record class its {@link HistoryEventNames event name} maps to
     * @throws IllegalStateException when the event is not stored under a history record's event name
     */
    public static HistoryEvent deserialize(EventJSON event) {
        requireNonNull(event, "No event provided");
        var name = event.getEventName()
                        .orElseThrow(() -> new IllegalStateException(msg("Event of type '{}' in a workflow stream is not a workflow history record",
                                                                          event.getEventTypeOrNamePersistenceValue())));
        Class<? extends HistoryEvent> type;
        try {
            type = HistoryEventNames.typeOf(name);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        var appended = event.getJsonDeserialized();
        if (appended.isPresent() && type.isInstance(appended.get())) {
            return type.cast(appended.get());
        }
        return read(name, type, event.getJson());
    }

    /**
     * @return the history record stored as {@code json} under event name {@code name}; how the instances view reads a
     * delivered event's payload, which the event log hands over as JSON because history records are stored by name
     * @throws IllegalStateException when {@code name} is not a history record's event name
     */
    static HistoryEvent deserialize(EventName name, String json) {
        requireNonNull(name, "No name provided");
        requireNonNull(json, "No json provided");
        try {
            return read(name, HistoryEventNames.typeOf(name), json);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static HistoryEvent read(EventName name, Class<? extends HistoryEvent> type, String json) {
        try {
            return WorkflowJson.mapper().readValue(json, type);
        } catch (Throwable e) {
            rethrowIfCriticalError(e);
            throw new JSONDeserializationException(msg("Failed to deserialize workflow history record '{}'", name), e);
        }
    }
}
