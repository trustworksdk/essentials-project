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


package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.types.*;

import java.time.OffsetDateTime;

/**
 * Records the workflow step's causation on every account event, so an event can be traced to the step that wrote it
 */
public final class CausationRecordingMapper implements PersistableEventMapper {
    @Override
    public PersistableEvent map(Object aggregateId, AggregateEventStreamConfiguration configuration, Object event, EventOrder eventOrder) {
        return PersistableEvent.from(EventId.random(), configuration.aggregateType, aggregateId, EventTypeOrName.with(event.getClass()), event, eventOrder,
                                     EventRevision.of(1), new EventMetaData(), OffsetDateTime.now(), CausationContext.current().orElse(null),
                                     CorrelationId.random(), null);
    }
}
