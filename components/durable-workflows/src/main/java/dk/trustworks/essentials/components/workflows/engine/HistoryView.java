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
 * It tells apart only {@link WorkflowInstanceStatus#RUNNING}, {@link WorkflowInstanceStatus#CANCELLING} (a cancel was
 * recorded and the instance has not stopped; also for a definition that ignores the cancel) and the stopped states ({@code COMPLETED}, {@code FAILED},
 * {@code DIVERGED}, {@code TERMINATED}; a generation that continued as new counts as {@code COMPLETED}); the waiting
 * states come with the instances view (phase 6).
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
    private final Map<StepId, Integer>               failedAttempts = new HashMap<>();
    private final Map<StepId, ActivityStarted>       started        = new HashMap<>();
    private Instant                                  startedAt;
    private String                                   businessKey;
    private Instant                                  lastAt;
    private String                                   lastError;
    private boolean                                  cancelRequested;

    private HistoryView() {
    }

    /**
     * @return the view after every entry of {@code history}
     */
    public static HistoryView of(List<HistoryEvent> history) {
        requireNonNull(history, "No history provided");
        var view = new HistoryView();
        // events before an upgrade are read through its step id map (phase 7); size() stays the stored history's size
        UpgradedHistory.map(history).forEach(view::apply);
        view.size = history.size();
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
        copy.failedAttempts.putAll(failedAttempts);
        copy.started.putAll(started);
        copy.startedAt = startedAt;
        copy.businessKey = businessKey;
        copy.lastAt = lastAt;
        copy.lastError = lastError;
        copy.cancelRequested = cancelRequested;
        return copy;
    }

    void apply(HistoryEvent event) {
        size++;
        lastAt = event.at();
        switch (event) {
            case WorkflowStarted started -> {
                type = started.type();
                startedAt = started.at();
                businessKey = started.businessKey();
            }
            case HistoryEvent.ActivityCompleted completed -> closedSteps.add(completed.step());
            case HistoryEvent.ActivityFailed failed -> {
                closedSteps.add(failed.step());
                lastError = describe(failed.failure());
            }
            case HistoryEvent.TimerFired fired -> pendingTimers.remove(fired.timer());
            case HistoryEvent.SignalReceived ignored -> {
            }
            case HistoryEvent.CancelRequested ignored -> {
                cancelRequested = true;
                if (status == WorkflowInstanceStatus.RUNNING) {
                    status = WorkflowInstanceStatus.CANCELLING;
                }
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
                lastError = f.reason();
            }
            case WorkflowDiverged d -> {
                status = WorkflowInstanceStatus.DIVERGED;
                stopReason = d.reason();
                lastError = d.reason();
            }
            case ActivityStarted s -> started.put(s.step(), s);
            case ActivityAttemptFailed failed -> {
                failedAttempts.merge(failed.step(), 1, Integer::sum);
                lastError = describe(failed.failure());
            }
            case WorkflowTerminated t -> {
                status = WorkflowInstanceStatus.TERMINATED;
                stopReason = t.reason();
                pendingTimers.clear();
            }
            case WorkflowContinuedAsNew ignored -> status = WorkflowInstanceStatus.COMPLETED;
            case FactIgnored ignored -> {
            }
            case WorkflowUpgraded upgraded -> {
                type = upgraded.to();
                runAgainIfDiverged();
            }
            case WorkflowResumed ignored -> runAgainIfDiverged();
        }
    }

    /**
     * @return the type and version recorded at the start; empty before the instance is started
     */
    private void runAgainIfDiverged() {
        if (status == WorkflowInstanceStatus.DIVERGED) {
            status = cancelRequested ? WorkflowInstanceStatus.CANCELLING : WorkflowInstanceStatus.RUNNING;
            stopReason = null;
        }
    }

    /**
     * @return the attempts that are claimed and not yet finished: an open step whose current attempt has an
     * {@code ActivityStarted} (an upgrade is refused while there is one)
     */
    public List<ActivityStarted> runningAttempts() {
        return openSteps().stream()
                          .map(s -> started.get(s.step()))
                          .filter(s -> s != null && s.attempt() == currentAttempt(s.step()))
                          .toList();
    }

    public Optional<WorkflowType> type() {
        return Optional.ofNullable(type);
    }

    public WorkflowInstanceStatus status() {
        return status;
    }

    /**
     * @return true after {@code Complete}, {@code Fail}, a divergence or a termination: every later fact is recorded as
     * ignored. {@link WorkflowInstanceStatus#CANCELLING} (a cancel was recorded, the instance has not stopped yet) is not
     * stopped
     */
    public boolean isStopped() {
        return status != WorkflowInstanceStatus.RUNNING && status != WorkflowInstanceStatus.CANCELLING;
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
    /** @return every step id the history scheduled, in scheduling order */
    public List<StepId> scheduledSteps() {
        return List.copyOf(scheduled.keySet());
    }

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
     * @return the attempt of {@code step} that runs next (or runs now): 1 plus the attempts recorded as
     * {@link ActivityAttemptFailed}
     */
    public int currentAttempt(StepId step) {
        return 1 + failedAttempts.getOrDefault(requireNonNull(step, "No step provided"), 0);
    }

    /**
     * @return the step's latest {@link ActivityStarted}: the claim of its newest claimed attempt, which is the current
     * attempt only when its {@code attempt} equals {@link #currentAttempt(StepId)}; empty when no attempt of the step
     * was claimed (a transactional activity's never is)
     */
    public Optional<ActivityStarted> started(StepId step) {
        return Optional.ofNullable(started.get(requireNonNull(step, "No step provided")));
    }

    /**
     * @return true when any attempt of any step was claimed, i.e. the instance may own activity lease rows
     */
    public boolean hasClaimedAttempts() {
        return !started.isEmpty();
    }

    /**
     * @return the timestamp of the transition that started the instance; empty before it started
     */
    public Optional<Instant> startedAt() {
        return Optional.ofNullable(startedAt);
    }

    /**
     * @return the business key recorded by {@code WorkflowStarted}; empty when none was given or the instance is not started
     */
    public Optional<String> businessKey() {
        return Optional.ofNullable(businessKey);
    }

    /**
     * @return the timestamp of the newest history entry; empty for an empty history
     */
    public Optional<Instant> lastTransitionAt() {
        return Optional.ofNullable(lastAt);
    }

    /**
     * The status the instances view and {@code status(...)} report, derived here so both agree: a stopped or
     * {@code CANCELLING} instance reports {@link #status()}; a running one reports {@code RUNNING} while a step is open,
     * else {@code WAITING_TIMER} while a timer is pending, else {@code WAITING_SIGNAL} (nothing it waits for is
     * scheduled by the engine, so only a signal, a cancel or a termination moves it on).
     * {@link WorkflowInstanceStatus#VERSION_MISSING} is never derived from the history.
     *
     * @return the instance's reported status
     */
    public WorkflowInstanceStatus reportedStatus() {
        if (status != WorkflowInstanceStatus.RUNNING) {
            return status;
        }
        if (scheduled.keySet().stream().anyMatch(step -> !closedSteps.contains(step))) {
            return WorkflowInstanceStatus.RUNNING;
        }
        return pendingTimers.isEmpty() ? WorkflowInstanceStatus.WAITING_SIGNAL : WorkflowInstanceStatus.WAITING_TIMER;
    }

    /**
     * @return the earliest due instant of the pending timers; empty when none is pending
     */
    public Optional<Instant> nextTimer() {
        return pendingTimers.values().stream().min(Comparator.naturalOrder());
    }

    /**
     * @return the newest error recorded: a failed attempt or step ({@code <exceptionType>: <message>}), or the reason of
     * a {@code Fail} or a divergence; empty when none was recorded. A later success does not clear it
     */
    public Optional<String> lastError() {
        return Optional.ofNullable(lastError);
    }

    /**
     * The one derivation of a {@link WorkflowStatus} from a history, shared by {@code status(...)} and the instances
     * view: the current step is the first open step in scheduling order, its attempt {@link #currentAttempt(StepId)}.
     *
     * @return the status of generation {@code generation} of instance {@code id}; empty before the instance is started
     */
    public Optional<WorkflowStatus> toStatus(WorkflowId id, int generation) {
        requireNonNull(id, "No id provided");
        if (type == null) {
            return Optional.empty();
        }
        var current = openSteps().stream().findFirst().map(ActivityScheduled::step).orElse(null);
        return Optional.of(new WorkflowStatus(type, id, generation, reportedStatus(), current,
                                              current == null ? 0 : currentAttempt(current),
                                              lastError, nextTimer().orElse(null), startedAt, lastAt, businessKey));
    }

    private static String describe(Failure failure) {
        if (failure == null) {
            return null;
        }
        var parts = new ArrayList<String>();
        if (failure.timedOut()) {
            parts.add("timed out");
        }
        if (failure.exceptionType() != null) {
            parts.add(failure.exceptionType());
        }
        if (failure.message() != null) {
            parts.add(failure.message());
        }
        return String.join(": ", parts);
    }

    /**
     * @return the number of history entries this view was built from
     */
    public int size() {
        return size;
    }
}
