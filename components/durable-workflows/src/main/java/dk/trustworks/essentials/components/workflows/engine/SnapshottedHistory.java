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

import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.WorkflowUpgraded;

import java.util.*;
import java.util.function.Supplier;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * An instance's history loaded as a {@link HistorySnapshot} plus the entries after it, the tail (phase 8).
 * <p>
 * It is the whole history as a {@link List}: {@link #size()} is the full size, and an entry after the snapshot is read
 * from the tail. Reading an entry the snapshot covers loads the full history once, through the supplier given at
 * construction, so code that needs the prefix (for example an upgrade, the resume of a diverged instance, or a repeated
 * start, which compares the recorded input) stays correct; only the hot paths, {@link HistoryView#of(List)}, the {@link TransitionLoop}'s fold and the {@link UpgradedHistory} lookups of
 * queued ids, use the snapshot instead. Code that needs one entry of an open step or a pending timer takes its position
 * from {@link HistoryView#openStepOrder} or {@link HistoryView#pendingTimerOrder} and reads that entry alone.
 * <p>
 * The snapshot is {@link #usable() usable} only while the tail holds no {@code WorkflowUpgraded}: an upgrade renames
 * step ids in the entries before it, the snapshot's among them.
 */
public final class SnapshottedHistory extends AbstractList<HistoryEvent> {
    private final HistorySnapshot              snapshot;
    private final List<HistoryEvent>           tail;
    private final Supplier<List<HistoryEvent>> fullHistory;
    private final boolean                      usable;
    private       List<HistoryEvent>           full;

    /**
     * @param snapshot    the snapshot
     * @param tail        the entries after the snapshot, from position {@code snapshot.size()} on
     * @param fullHistory loads the full history, {@code snapshot.size() + tail.size()} entries; called at most once
     */
    public SnapshottedHistory(HistorySnapshot snapshot, List<HistoryEvent> tail, Supplier<List<HistoryEvent>> fullHistory) {
        this.snapshot = requireNonNull(snapshot, "No snapshot provided");
        this.tail = List.copyOf(requireNonNull(tail, "No tail provided"));
        this.fullHistory = requireNonNull(fullHistory, "No fullHistory provided");
        this.usable = this.tail.stream().noneMatch(WorkflowUpgraded.class::isInstance);
    }

    public HistorySnapshot snapshot() {
        return snapshot;
    }

    /**
     * @return the entries after the snapshot
     */
    public List<HistoryEvent> tail() {
        return tail;
    }

    /**
     * @return true when the snapshot stands for the prefix it covers: the tail has no upgrade
     */
    public boolean usable() {
        return usable;
    }

    /**
     * @return true once the full history has been loaded
     */
    public boolean isMaterialized() {
        return full != null;
    }

    /**
     * @return the full history, loaded on the first call
     */
    public List<HistoryEvent> full() {
        if (full == null) {
            var loaded = requireNonNull(fullHistory.get(), "fullHistory returned null");
            if (loaded.size() != size()) {
                throw new IllegalStateException("The full history has " + loaded.size() + " entries, the snapshot and its tail " + size());
            }
            full = loaded;
        }
        return full;
    }

    @Override
    public HistoryEvent get(int index) {
        if (index >= snapshot.size() && index < size()) {
            return tail.get(index - snapshot.size());
        }
        return full().get(index);
    }

    @Override
    public int size() {
        return snapshot.size() + tail.size();
    }
}
