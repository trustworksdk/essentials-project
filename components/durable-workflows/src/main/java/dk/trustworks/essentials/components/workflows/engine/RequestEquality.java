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

package dk.trustworks.essentials.components.workflows.engine;

import tools.jackson.core.exc.StreamWriteException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Decides whether a re-issued {@code ScheduleActivity} asks for the same thing as the one already in the history.
 * Equal: the effect is dropped as a no-op. Different: the instance diverges.
 * <p>
 * Decision G4 defines equality as <b>equal request type name and equal JSON as written by
 * {@code EssentialsObjectMappers}</b>, never {@code equals()}, so a request with a non-value field cannot make every
 * replay diverge. The persistent engine uses {@link #json(tools.jackson.databind.ObjectMapper)}; the in-memory loop of
 * tests and shadow runs keeps {@link #typeNameAndEquals()}, which is right for records of values and needs no mapper.
 */
@FunctionalInterface
public interface RequestEquality {
    /**
     * @param recorded the request in the history
     * @param reissued the request {@code decide} asked for again under the same step id
     */
    boolean equal(Object recorded, Object reissued);

    /**
     * Phase 1's stand-in: equal request type names and {@code Objects.equals}.
     */
    static RequestEquality typeNameAndEquals() {
        return (recorded, reissued) -> {
            if (recorded == null || reissued == null) {
                return recorded == reissued;
            }
            return recorded.getClass().getName().equals(reissued.getClass().getName()) && Objects.equals(recorded, reissued);
        };
    }

    /**
     * Decision G4: equal request type names and equal JSON trees as {@code mapper} writes them. Pass the mapper the
     * history is serialized with ({@code WorkflowJson.mapper()}), so "equal" means "would be stored the same".
     */
    static RequestEquality json(tools.jackson.databind.ObjectMapper mapper) {
        requireNonNull(mapper, "No mapper provided");
        return (recorded, reissued) -> {
            if (recorded == null || reissued == null) {
                return recorded == reissued;
            }
            return recorded.getClass().getName().equals(reissued.getClass().getName()) &&
                    toTree(mapper, recorded).equals(toTree(mapper, reissued));
        };
    }

    /**
     * {@code value} as a JSON tree, as {@code mapper} writes it. The fast path is {@code mapper.valueToTree(value)}. That
     * writes into a token buffer, which refuses the {@code writeNumber(String)} of a {@code NumberType}'s serializer (an
     * {@code Amount} in a request) with a {@link StreamWriteException}; only then is the value written as a string and
     * read back. Without the fallback every transition that re-issued such a request failed.
     */
    static JsonNode toTree(ObjectMapper mapper, Object value) {
        try {
            return mapper.valueToTree(value);
        } catch (StreamWriteException e) {
            return mapper.readTree(mapper.writeValueAsString(value));
        }
    }
}
