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

import dk.trustworks.essentials.components.workflows.WorkflowType;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.WorkflowUpgraded;

import java.util.List;
import java.util.function.Supplier;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * A snapshot of an instance's folded state at one history size (phase 8): the engine's bookkeeping
 * ({@link HistoryView.Memento}), the upgrades the covered prefix holds, and the definition's state.
 * <p>
 * A snapshot is a cache, never the source of truth: {@link SnapshottedHistory} falls back to the full history whenever
 * the snapshot cannot be used, and the definition's state is only taken from it for the same version.
 *
 * @param size     the history size the snapshot covers: entries {@code 0 .. size-1}
 * @param type     the version the instance ran at {@code size}
 * @param view     the engine's bookkeeping after the covered prefix
 * @param upgrades every {@code WorkflowUpgraded} in the covered prefix, with its position; read by
 *                 {@link UpgradedHistory} to map a queued step or timer id without the prefix
 * @param state    a new copy of the definition's state after the covered prefix on every call (a definition's
 *                 {@code evolve} may change the state it is given); it throws when the state cannot be read, and the
 *                 caller then folds the full history
 */
public record HistorySnapshot(int size, WorkflowType type, HistoryView.Memento view, List<UpgradeAt> upgrades, Supplier<Object> state) {
    public HistorySnapshot {
        requireTrue(size >= 1, "A snapshot covers at least one entry");
        requireNonNull(type, "No type provided");
        requireNonNull(view, "No view provided");
        requireTrue(view.size() == size, "The view covers " + view.size() + " entries, not " + size);
        upgrades = List.copyOf(requireNonNull(upgrades, "No upgrades provided"));
        requireNonNull(state, "No state provided");
    }

    /**
     * A {@code WorkflowUpgraded} and its position in the history
     *
     * @param order    the entry's position (0-based)
     * @param upgraded the entry
     */
    public record UpgradeAt(int order, WorkflowUpgraded upgraded) {
        public UpgradeAt {
            requireTrue(order >= 0, "order must be at least 0");
            requireNonNull(upgraded, "No upgraded provided");
        }
    }

    /**
     * @return every {@code WorkflowUpgraded} in {@code history}, with its position, from position {@code offset} on
     */
    public static List<UpgradeAt> upgradesIn(List<HistoryEvent> history, int offset) {
        requireNonNull(history, "No history provided");
        var upgrades = new java.util.ArrayList<UpgradeAt>(1);
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i) instanceof WorkflowUpgraded upgraded) {
                upgrades.add(new UpgradeAt(offset + i, upgraded));
            }
        }
        return upgrades;
    }
}
