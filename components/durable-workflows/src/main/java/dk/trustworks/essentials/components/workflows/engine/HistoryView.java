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
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;

import java.time.Instant;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * What the engine knows about an instance from its history, independent of the definition's own state: which steps are
 * scheduled and which of them are still open, which timers are pending, and whether the instance has stopped.
 * <p>
 * Phase 1 tells apart only {@link WorkflowInstanceStatus#RUNNING} and the three stopped states
 * ({@code COMPLETED}, {@code FAILED}, {@code DIVERGED}); the waiting states come with the instances view (phase 6).
 */
public final class HistoryView {
    private WorkflowType                             type;
    private final LinkedHashMap<StepId, ActivityScheduled> scheduled     = new LinkedHashMap<>();
    private final Set<StepId>                        closedSteps   = new HashSet<>();
    private final LinkedHashMap<TimerId, Instant>    pendingTimers = new LinkedHashMap<>();
    private WorkflowInstanceStatus                   status        = WorkflowInstanceStatus.RUNNING;
    private Object                                   result;
    private String                                   stopReason;
    private int                                      size;

    private HistoryView() {
    }

    /**
     * @return the view after every entry of {@code history}
     */
    public static HistoryView of(List<HistoryEvent> history) {
        requireNonNull(history, "No history provided");
        var view = new HistoryView();
        history.forEach(view::apply);
        return view;
    }

    HistoryView copy() {
        var copy = new HistoryView();
        copy.type = type;
        copy.scheduled.putAll(scheduled);
        copy.closedSteps.addAll(closedSteps);
        copy.pendingTimers.putAll(pendingTimers);
        copy.status = status;
        copy.result = result;
        copy.stopReason = stopReason;
        copy.size = size;
        return copy;
    }

    void apply(HistoryEvent event) {
        size++;
        switch (event) {
            case WorkflowStarted started -> type = started.type();
            case HistoryEvent.ActivityCompleted completed -> closedSteps.add(completed.step());
            case HistoryEvent.ActivityFailed failed -> closedSteps.add(failed.step());
            case HistoryEvent.TimerFired fired -> pendingTimers.remove(fired.timer());
            case HistoryEvent.SignalReceived ignored -> {
            }
            case HistoryEvent.CancelRequested ignored -> {
            }
            case ActivityScheduled s -> scheduled.put(s.step(), s);
            case TimerStarted s -> pendingTimers.put(s.timer(), s.dueAt());
            case TimerCancelled c -> pendingTimers.remove(c.timer());
            case WorkflowCompleted c -> {
                status = WorkflowInstanceStatus.COMPLETED;
                result = c.result();
            }
            case WorkflowFailed f -> {
                status = WorkflowInstanceStatus.FAILED;
                stopReason = f.reason();
            }
            case WorkflowDiverged d -> {
                status = WorkflowInstanceStatus.DIVERGED;
                stopReason = d.reason();
            }
            case FactIgnored ignored -> {
            }
        }
    }

    /**
     * @return the type and version recorded at the start; empty before the instance is started
     */
    public Optional<WorkflowType> type() {
        return Optional.ofNullable(type);
    }

    public WorkflowInstanceStatus status() {
        return status;
    }

    /**
     * @return true after {@code Complete}, {@code Fail} or a divergence: every later fact is recorded as ignored
     */
    public boolean isStopped() {
        return status != WorkflowInstanceStatus.RUNNING;
    }

    /**
     * @return the workflow's result once {@link WorkflowInstanceStatus#COMPLETED}
     */
    public Optional<Object> result() {
        return Optional.ofNullable(result);
    }

    /**
     * @return the failure or divergence reason once {@code FAILED} or {@code DIVERGED}
     */
    public Optional<String> stopReason() {
        return Optional.ofNullable(stopReason);
    }

    /**
     * @return the step's scheduling entry, whether it is still open or not
     */
    public Optional<ActivityScheduled> scheduled(StepId step) {
        return Optional.ofNullable(scheduled.get(step));
    }

    /**
     * @return true when the step is scheduled and has neither completed nor failed
     */
    public boolean isOpen(StepId step) {
        return scheduled.containsKey(step) && !closedSteps.contains(step);
    }

    /**
     * @return the scheduled steps that have neither completed nor failed, in scheduling order
     */
    public List<ActivityScheduled> openSteps() {
        return scheduled.values().stream().filter(s -> !closedSteps.contains(s.step())).toList();
    }

    /**
     * @return pending timers and their due instants, in the order they were started
     */
    public Map<TimerId, Instant> pendingTimers() {
        return Collections.unmodifiableMap(pendingTimers);
    }

    /**
     * @return the number of history entries this view was built from
     */
    public int size() {
        return size;
    }
}
