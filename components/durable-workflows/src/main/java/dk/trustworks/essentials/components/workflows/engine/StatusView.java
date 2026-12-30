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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.WorkflowUpgraded;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * A {@link HistoryView} without payloads and closed steps that still gives the instance's {@link WorkflowStatus}, for a
 * caller that keeps many of them in memory (the instances view). It holds, among others, the open steps and their failed
 * attempts, the pending timers, the times, the business key and the last error, but no request, result or signal, and of
 * a closed step at most its error, while that is the last one. So the entries it holds follow the steps and timers open
 * now, not the length of the history or the size of its payloads.
 * <p>
 * It is folded by {@link HistoryView} itself, so {@link #toStatus} is the status {@link HistoryView#toStatus} gives for
 * the same history.
 */
public final class StatusView {
    private final HistoryView view;

    private StatusView(HistoryView view) {
        this.view = view;
    }

    /**
     * @return the view after every entry of {@code history}, upgrades included
     */
    public static StatusView of(List<HistoryEvent> history) {
        return new StatusView(HistoryView.of(history).statusOnly());
    }

    /**
     * Folds {@code tail}, the entries that directly follow the {@link #size()} entries this view covers, onto this
     * view in place, so it then equals {@link #of} of the whole history (the instances view's per-page fold, phase 11).
     * A tail holding a {@link WorkflowUpgraded} is refused, because an upgrade re-maps every entry before it, which
     * only {@link #of} on the whole history can do; entries after the last upgrade are read as stored, so any other
     * tail folds as it is.
     *
     * @return false, the view left unchanged, when {@code tail} holds a {@link WorkflowUpgraded}
     */
    public boolean extend(List<HistoryEvent> tail) {
        requireNonNull(tail, "No tail provided");
        for (var event : tail) {
            if (event instanceof WorkflowUpgraded) {
                return false;
            }
        }
        tail.forEach(view::applyStatusOnly);
        return true;
    }

    /**
     * @return the number of history entries this view covers
     */
    public int size() {
        return view.size();
    }

    /**
     * @return {@link HistoryView#isStopped()} of the same history
     */
    public boolean isStopped() {
        return view.isStopped();
    }

    /**
     * @return {@link HistoryView#toStatus} of the same history: the status of generation {@code generation} of instance
     * {@code id}; empty before the instance is started
     */
    public Optional<WorkflowStatus> toStatus(WorkflowId id, int generation) {
        return view.toStatus(id, generation);
    }

    /** @return everything this view holds; for tests */
    HistoryView.Memento held() {
        return view.memento();
    }
}
