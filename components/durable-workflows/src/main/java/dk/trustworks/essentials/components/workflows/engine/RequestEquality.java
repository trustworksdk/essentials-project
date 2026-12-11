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

import java.util.Objects;

/**
 * Decides whether a re-issued {@code ScheduleActivity} asks for the same thing as the one already in the history.
 * Equal: the effect is dropped as a no-op. Different: the instance diverges.
 * <p>
 * Decision G4 defines equality as <b>equal request type name and equal JSON as written by
 * {@code EssentialsObjectMappers}</b>, never {@code equals()}, so a request with a non-value field cannot make every
 * replay diverge. Phase 1 has no serialization yet, so {@link #typeNameAndEquals()} stands in for it with
 * {@code Objects.equals}, which is right for records of values. Phase 3 switches the engine to the JSON comparison.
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
}
