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

/**
 * Another transition of the same instance appended first. The in-memory loop does not retry; the persistent engine
 * (phase 3) retries the whole transition a bounded number of times, then leaves it to queue redelivery.
 */
public final class ConcurrentHistoryAppendException extends RuntimeException {
    public ConcurrentHistoryAppendException(String message) {
        super(message);
    }

    public ConcurrentHistoryAppendException(String message, Throwable cause) {
        super(message, cause);
    }
}
