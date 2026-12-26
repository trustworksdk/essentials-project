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
package dk.trustworks.essentials.components.workflows.activity;

/**
 * A rollback-only activity ({@link WorkflowActivity#rollbackOnly()}) appended to the event store. Its unit of work is
 * always rolled back, and an append that is rolled back after it has drawn a {@code global_order} leaves a hole in the
 * order that subscribers wait on, so the engine refuses the append before it draws one (G50). The attempt then fails
 * non-retryably with this exception, also when the activity caught it. Defer the append to the commit
 * ({@code StatefulAggregateRepository}) of a later transactional step, or append in a transactional step.
 */
public final class RollbackOnlyAppendRefusedException extends RuntimeException {
    public RollbackOnlyAppendRefusedException(String message) {
        super(message);
    }
}
