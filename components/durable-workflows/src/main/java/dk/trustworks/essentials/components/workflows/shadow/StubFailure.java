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

package dk.trustworks.essentials.components.workflows.shadow;

import dk.trustworks.essentials.components.workflows.Failure;

/**
 * Thrown by a {@link ShadowRun#stub stub} to fail the attempt with a {@link Failure} whose
 * {@link Failure#exceptionType()} is the given name, rather than this class's own name. The name is a plain string
 * written into the failure: no class is loaded from it, so a shadow run can simulate an exception type its class path
 * does not have.
 */
public final class StubFailure extends RuntimeException {
    private final String exceptionType;

    public StubFailure(String exceptionType, String message) {
        super(message);
        if (exceptionType == null || exceptionType.isBlank()) {
            throw new IllegalArgumentException("No exceptionType provided");
        }
        this.exceptionType = exceptionType;
    }

    /** The name written into {@link Failure#exceptionType()} */
    public String exceptionType() {
        return exceptionType;
    }

    Failure toFailure() {
        return new Failure(exceptionType, getMessage(), false);
    }
}
