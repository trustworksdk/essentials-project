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

package dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;

import java.util.*;

/**
 * What the {@link EventStoreUnitOfWork} implementations share for a rollback to a savepoint
 */
public final class SavepointRollbacks {
    private SavepointRollbacks() {
    }

    /**
     * Remove the events persisted since a savepoint that was rolled back to, matched by identity, from the lists of
     * events an {@link EventStoreUnitOfWork} still has to publish
     *
     * @param rolledBack the events persisted since the savepoint
     * @param pending    the lists to remove them from
     */
    @SafeVarargs
    public static void removeRolledBack(List<PersistedEvent> rolledBack, List<PersistedEvent>... pending) {
        if (rolledBack.isEmpty()) {
            return;
        }
        var identities = Collections.<PersistedEvent>newSetFromMap(new IdentityHashMap<>());
        identities.addAll(rolledBack);
        for (var events : pending) {
            events.removeIf(identities::contains);
        }
    }
}
