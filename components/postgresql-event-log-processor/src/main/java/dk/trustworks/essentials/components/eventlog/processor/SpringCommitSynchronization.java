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
import org.springframework.transaction.support.*;

import java.util.*;

/**
 * The Spring half of {@link EventLogCommits}: every {@code org.springframework} reference of the commit path lives here, so
 * {@link EventLogCommits} loads and links without spring-tx on the class path (it is {@code provided}). Only
 * {@link EventLogCommits#afterSpringCommit(EventLog, String)} loads this class.
 */
final class SpringCommitSynchronization {
    private SpringCommitSynchronization() {
    }

    static void register(EventLog eventLog, String aggregateType) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            eventLog.afterCommit(List.of(aggregateType));
            return;
        }
        var key     = new Key(eventLog);
        var pending = (Synchronization) TransactionSynchronizationManager.getResource(key);
        if (pending == null) {
            pending = new Synchronization(eventLog, key);
            TransactionSynchronizationManager.bindResource(key, pending);
            TransactionSynchronizationManager.registerSynchronization(pending);
        }
        pending.types.add(aggregateType);
    }

    private record Key(EventLog eventLog) {
    }

    private static final class Synchronization implements TransactionSynchronization {
        private final EventLog          eventLog;
        private final Key               key;
        private final Set<String>       types = new LinkedHashSet<>();

        Synchronization(EventLog eventLog, Key key) {
            this.eventLog = eventLog;
            this.key = key;
        }

        @Override
        public void afterCommit() {
            eventLog.commitCallback().afterCommit(null, List.copyOf(types));
        }

        @Override
        public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(key);
            if (status == STATUS_ROLLED_BACK) {
                eventLog.commitCallback().afterRollback(null, List.copyOf(types), null);
            }
        }
    }
}
