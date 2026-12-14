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

import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.workflows.engine.RequestEquality;
import tools.jackson.databind.*;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;

/**
 * The JSON mapper of a workflow's history: {@code EssentialsObjectMappers}' Jackson 3 mapper, plus a polymorphic type
 * validator that lets the history records name the class of the application object they carry (an input, request,
 * result or signal is declared {@code Object}, and Jackson 3 refuses class names for {@code Object} by default).
 * <p>
 * Only the {@code wf_<name>} aggregate types are serialized with it (their stream configuration is registered by
 * {@link EventLogDurableWorkflows}), so no other event type gains class-name typing. The JSON it reads comes from the
 * application's own database, as every event store payload does.
 */
public final class WorkflowJson {
    private static final ObjectMapper MAPPER = EssentialsObjectMappers.createJackson3ObjectMapper()
                                                                      .rebuild()
                                                                      .polymorphicTypeValidator(BasicPolymorphicTypeValidator.builder()
                                                                                                                             .allowIfBaseType(Object.class)
                                                                                                                             .build())
                                                                      .build();

    private WorkflowJson() {
    }

    /**
     * @return the history mapper; immutable and shared
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * The JSON tree of {@code value} as {@link #mapper()} writes it. Never {@code mapper().valueToTree(value)}: that
     * writes into a token buffer, which refuses the {@code writeNumber(String)} a {@code NumberType}'s serializer (for
     * example {@code Amount}) uses, so a payload holding one could not be turned into a tree at all.
     */
    public static tools.jackson.databind.JsonNode toTree(Object value) {
        return RequestEquality.toTree(MAPPER, value);
    }

    /**
     * @return a new event serializer over {@link #mapper()}, for the {@code wf_<name>} stream configurations; it persists
     * each history record under its stable {@link HistoryEventNames event name}, not its class name (decision G32)
     */
    public static HistoryEventSerializer eventSerializer() {
        return new HistoryEventSerializer(MAPPER);
    }

}
