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

/**
 * Why an activity failed, as recorded in the history. The persistent engine cuts a very long message or exception type
 * before it records the failure and before the definition decides on it (G49,
 * {@link dk.trustworks.essentials.components.workflows.engine.TransitionLimits#bounded(Failure)}).
 *
 * @param exceptionType the failing exception's class name, or {@code null} for a timeout
 * @param message       the failure's message
 * @param timedOut      true when the attempt's lease or start-to-close timeout ran out
 */
public record Failure(String exceptionType, String message, boolean timedOut) {
    public static Failure of(Throwable cause) {
        return new Failure(cause.getClass().getName(), cause.getMessage(), false);
    }

    public static Failure timeout(String message) {
        return new Failure(null, message, true);
    }
}
