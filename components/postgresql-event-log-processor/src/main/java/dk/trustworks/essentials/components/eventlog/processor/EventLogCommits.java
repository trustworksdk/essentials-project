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

package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.eventlog.EventLog;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Tier 2's commit path: after an append to {@code aggregateType} on an application transaction,
 * register here so that {@link EventLog#afterCommit(Collection)} runs once the transaction has committed - never before -
 * and {@link EventLog#afterRollback(Collection)} once it has rolled back, so the rolled-back writer's hole retires on a
 * probe made at once instead of on the hole probe clock.
 */
public final class EventLogCommits {
    private EventLogCommits() {
    }

    /** On foundation's {@link UnitOfWork} (JDBI or Spring-managed): registers {@link EventLog#commitCallback()} */
    public static void afterCommit(UnitOfWork unitOfWork, EventLog eventLog, String aggregateType) {
        requireNonNull(unitOfWork, "No unitOfWork provided");
        requireNonNull(eventLog, "No eventLog provided");
        requireNonNull(aggregateType, "No aggregateType provided");
        if (!unitOfWork.getUnitOfWorkLifecycleCallbackResources(eventLog.commitCallback()).contains(aggregateType)) {
            unitOfWork.registerLifecycleCallbackForResource(aggregateType, eventLog.commitCallback());
        }
    }

    /**
     * On the current Spring transaction: one {@code org.springframework.transaction.support.TransactionSynchronization} per transaction and event log calls
     * {@link EventLog#commitCallback()} with every type registered, after commit or after rollback. Without an active synchronization
     * (autocommit) it wakes at once.
     */
    public static void afterSpringCommit(EventLog eventLog, String aggregateType) {
        requireNonNull(eventLog, "No eventLog provided");
        requireNonNull(aggregateType, "No aggregateType provided");
        // Spring's types live only in SpringCommitSynchronization, loaded on this call: spring-tx is provided, and an application
        // on foundation's JDBI unit of work, without Spring on its class path, must be able to load and link this class
        SpringCommitSynchronization.register(eventLog, aggregateType);
    }
}
