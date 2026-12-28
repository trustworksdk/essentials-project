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

package dk.trustworks.essentials.components.foundation.transaction;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Remembers what a {@link UnitOfWork} was handed since each of its open savepoints, so that a rollback to a savepoint
 * can also take back the in-memory part of the work: the database forgets the rows, but the unit of work would otherwise
 * still hold the resources registered and the events persisted after the savepoint, and act on them at commit.<br>
 * Savepoints nest: an entry is remembered by every open savepoint, and rolling back to (or releasing) one also closes
 * the savepoints taken after it, as the database does.<br>
 * Not thread safe, like the {@link UnitOfWork} it belongs to.
 *
 * @param <T> the type of entry remembered
 */
public final class SavepointJournal<T> {
    private record Savepoint<T>(String name, List<T> entries) {
    }

    private final Deque<Savepoint<T>> open = new ArrayDeque<>();
    /**
     * How many of the savepoints open now were already open at the last {@link #markedRollbackOnly()}: a rollback to one of
     * those takes the mark back. 0 when there is no mark, or none that a rollback to an open savepoint can take back
     */
    private int savepointsOpenAtMark;

    /**
     * A savepoint was taken
     *
     * @param name the name of the savepoint; a name already open is shadowed until the newer one is closed
     */
    public void savepoint(String name) {
        open.push(new Savepoint<>(requireNonNull(name, "No savepoint name provided"), new ArrayList<>()));
    }

    /**
     * Remember an entry with every open savepoint. Without an open savepoint nothing is kept
     *
     * @param entry the entry
     */
    public void record(T entry) {
        requireNonNull(entry, "No entry provided");
        open.forEach(savepoint -> savepoint.entries.add(entry));
    }

    /**
     * The savepoint was rolled back to: it, and every savepoint taken after it, is closed
     *
     * @param name the name of the savepoint
     * @return the entries recorded since the savepoint was taken, oldest first; empty when no savepoint of that name is open
     */
    public List<T> rollbackTo(String name) {
        return close(name).map(savepoint -> List.copyOf(savepoint.entries)).orElse(List.of());
    }

    /**
     * The savepoint was released: it, and every savepoint taken after it, is closed. What they recorded stays with the
     * savepoints still open
     *
     * @param name the name of the savepoint
     */
    public void release(String name) {
        close(name);
        savepointsOpenAtMark = Math.min(savepointsOpenAtMark, open.size());
    }

    /**
     * Forget every savepoint, as when the transaction ends
     */
    public void clear() {
        open.clear();
        savepointsOpenAtMark = 0;
    }

    /**
     * @return true if a savepoint is open
     */
    public boolean hasOpenSavepoints() {
        return !open.isEmpty();
    }

    /**
     * The unit of work was marked rollback-only: remember which of the open savepoints were taken before the mark
     */
    public void markedRollbackOnly() {
        savepointsOpenAtMark = open.size();
    }

    /**
     * Call after {@link #rollbackTo(String)}, to learn if the rollback-only mark goes with the work rolled back
     *
     * @return true if a savepoint taken before the {@link #markedRollbackOnly() mark} was rolled back to. The mark is then
     * forgotten, so the next call returns false
     */
    public boolean takeBackRollbackOnlyMark() {
        if (savepointsOpenAtMark <= open.size()) {
            return false;
        }
        savepointsOpenAtMark = 0;
        return true;
    }

    private Optional<Savepoint<T>> close(String name) {
        requireNonNull(name, "No savepoint name provided");
        if (open.stream().noneMatch(savepoint -> savepoint.name.equals(name))) {
            return Optional.empty();
        }
        while (true) {
            var closed = open.pop();
            if (closed.name.equals(name)) {
                return Optional.of(closed);
            }
        }
    }
}
