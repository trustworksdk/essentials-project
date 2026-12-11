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
import dk.trustworks.essentials.components.workflows.Fact;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.*;
import tools.jackson.databind.deser.std.StdDeserializer;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.module.SimpleModule;

/**
 * The JSON mapper of a workflow's history: {@code EssentialsObjectMappers}' Jackson 3 mapper, plus a polymorphic type
 * validator that lets the history records name the class of the application object they carry (an input, request,
 * result or signal is declared {@code Object}, and Jackson 3 refuses class names for {@code Object} by default).
 * <p>
 * Only the {@code wf_<name>} aggregate types are serialized with it (their stream configuration is registered by
 * {@link EventLogDurableWorkflows}), so no other event type gains class-name typing. The JSON it reads comes from the
 * application's own database, as every event store payload does.
 * <p>
 * {@link Fact} gets a deserializer of its own that only hands over to the subtype named in the JSON. Without it,
 * Jackson builds a bean deserializer for the interface itself (the declared type of {@code FactIgnored.fact}), and
 * {@code EssentialsImmutableJacksonModule}, when on the class path, fails doing that (it asks Objenesis for an instance
 * of an interface).
 */
public final class WorkflowJson {
    private static final ObjectMapper MAPPER = EssentialsObjectMappers.createJackson3ObjectMapper()
                                                                      .rebuild()
                                                                      .polymorphicTypeValidator(BasicPolymorphicTypeValidator.builder()
                                                                                                                             .allowIfBaseType(Object.class)
                                                                                                                             .build())
                                                                      .addModule(new SimpleModule("durable-workflows-history").addDeserializer(Fact.class, new FactDeserializer()))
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
     * @return a new event serializer over {@link #mapper()}, for the {@code wf_<name>} stream configurations; it persists
     * each history record under its stable {@link HistoryEventNames event name}, not its class name (decision G32)
     */
    public static HistoryEventSerializer eventSerializer() {
        return new HistoryEventSerializer(MAPPER);
    }

    /**
     * Reads a {@link Fact} only through its type information (the subtype's name); see the class comment.
     */
    private static final class FactDeserializer extends StdDeserializer<Fact> {
        FactDeserializer() {
            super(Fact.class);
        }

        @Override
        public Fact deserialize(JsonParser parser, DeserializationContext context) {
            return context.reportInputMismatch(Fact.class, "A Fact is read only with its type name, e.g. {\"Started\": {...}}");
        }
    }
}
