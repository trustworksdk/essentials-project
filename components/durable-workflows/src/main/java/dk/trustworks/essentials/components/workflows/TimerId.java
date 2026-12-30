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

package dk.trustworks.essentials.components.workflows;

import dk.trustworks.essentials.types.*;

/**
 * The name of a timer started by a workflow. Unique within an instance.
 */
public final class TimerId extends CharSequenceType<TimerId> implements Identifier {
    public TimerId(CharSequence value) {
        super(value);
    }

    public TimerId(String value) {
        super(value);
    }

    public static TimerId of(CharSequence value) {
        return new TimerId(value);
    }

    /**
     * Matches this timer id against a name, for use in a {@code switch} guard in a Decider:
     * {@code case TimerFired(var timer) when timer.is("day-close") -> ...}.
     *
     * @param name the timer name written in the definition
     * @return true when this id's value equals {@code name}
     */
    public boolean is(String name) {
        return toString().equals(name);
    }
}
