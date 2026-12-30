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

import com.fasterxml.jackson.annotation.JsonTypeInfo;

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
    private final Set<String>                        signalIds         = new LinkedHashSet<>();
    private final Set<String>                        previousSignalIds = new LinkedHashSet<>();
    /** Where each open step's {@code ActivityScheduled} is stored, in scheduling order */
    private final Map<StepId, StepOrder>             openStepOrders     = new LinkedHashMap<>();
    /**
     * How many {@code ActivityScheduled} the stored history holds before its last upgrade, by the step id each was
     * recorded under, those of dropped steps included; empty without an upgrade. An id can be recorded again only after
     * an upgrade that dropped or renamed its step, so these are all the earlier schedulings a new one can have
     */
    private final Map<StepId, Integer>               schedulingsBeforeUpgrade = new LinkedHashMap<>();
    /** The stored position of each pending timer's {@code TimerStarted} */
    private final Map<TimerId, Integer>              pendingTimerOrders = new HashMap<>();
    /** The attempts with an ignored answer from outside, in the order recorded */
    private final Set<IgnoredAnswer>                 ignoredAnswers     = new LinkedHashSet<>();

    private HistoryView() {
    }

    /**
     * @return the view after every entry of {@code history}
     */
    public static HistoryView of(List<HistoryEvent> history) {
        requireNonNull(history, "No history provided");
        if (history instanceof SnapshottedHistory snapshotted && snapshotted.usable()) {
            // the snapshot's view, then the tail; the tail has no upgrade, so its entries are read as stored (phase 8)
            var view = restore(snapshotted.snapshot().view());
            snapshotted.tail().forEach(view::apply);
            return view;
        }
        var view = new HistoryView();
        // events before an upgrade are read through its step id map (phase 7); size() stays the stored history's size
        if (UpgradedHistory.hasUpgrades(history)) {
            var mapped = UpgradedHistory.mapWithOrders(history);
            var schedulings = new LinkedHashMap<StepId, Integer>();
            int next = 0;
            for (int order = 0; order < history.size(); order++) {
                int scheduling = 0;
                // counted from the stored entries: the mapped history leaves out a dropped step's
                if (history.get(order) instanceof ActivityScheduled stored) {
                    scheduling = schedulings.merge(stored.step(), 1, Integer::sum);
                } else if (history.get(order) instanceof WorkflowUpgraded) {
                    view.schedulingsBeforeUpgrade.putAll(schedulings);
                }
                if (next < mapped.events().size() && mapped.orders()[next] == order) {
                    view.applyAt(mapped.events().get(next), order, scheduling);
                    next++;
                }
            }
        } else {
            history.forEach(view::apply);
        }
        view.size = history.size();
        return view;
    }

    /**
     * The view's bookkeeping as plain data, for a snapshot (phase 8). {@link #restore(Memento)} gives back a view
     * that behaves exactly as this one.
     *
     * @param type            the version the instance runs, null before {@code WorkflowStarted}
     * @param scheduled       every scheduled step's {@code ActivityScheduled}, in scheduling order, step ids as mapped
     *                        through the upgrades the snapshot covers
     * @param closedSteps     the steps that completed or failed
     * @param pendingTimers   the pending timers and their due times, in start order
     * @param status          the engine status
     * @param result          the result of a completed instance
     * @param stopReason      why the instance stopped
     * @param size            the history size the view covers
     * @param failedAttempts  failed attempts per step
     * @param started         the last {@code ActivityStarted} per step
     * @param startedAt       when the instance started
     * @param businessKey     the instance's business key
     * @param lastAt          when the last entry was recorded
     * @param lastError       the last error
     * @param cancelRequested whether a cancel was recorded
     * @param signalIds       the ids of the signals received, in the order they arrived
     * @param previousSignalIds the signal ids this generation was started with ({@link WorkflowStarted#previousSignalIds()})
     * @param openStepOrders  per open step, the position in the stored history of its {@code ActivityScheduled}, and which
     *                        scheduling under its recorded id that is
     * @param ignoredAnswers  the attempts with an ignored answer from outside ({@link #hasIgnoredAnswer})
     * @param schedulingsBeforeUpgrade how often each step id was scheduled before the last upgrade, by the id recorded then,
     *                        dropped steps included; empty without an upgrade
     */
    public record Memento(WorkflowType type,
                          List<ActivityScheduled> scheduled,
                          List<StepId> closedSteps,
                          List<PendingTimer> pendingTimers,
                          WorkflowInstanceStatus status,
                          @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT) Object result,
                          String stopReason,
                          int size,
                          List<StepAttempts> failedAttempts,
                          List<ActivityStarted> started,
                          Instant startedAt,
                          String businessKey,
                          Instant lastAt,
                          String lastError,
                          boolean cancelRequested,
                          List<String> signalIds,
                          List<String> previousSignalIds,
                          List<StepOrder> openStepOrders,
                          List<IgnoredAnswer> ignoredAnswers,
                          List<StepSchedulings> schedulingsBeforeUpgrade) {
        public Memento {
            scheduled = List.copyOf(requireNonNull(scheduled, "No scheduled provided"));
            closedSteps = List.copyOf(requireNonNull(closedSteps, "No closedSteps provided"));
            pendingTimers = List.copyOf(requireNonNull(pendingTimers, "No pendingTimers provided"));
            requireNonNull(status, "No status provided");
            failedAttempts = List.copyOf(requireNonNull(failedAttempts, "No failedAttempts provided"));
            started = List.copyOf(requireNonNull(started, "No started provided"));
            signalIds = List.copyOf(requireNonNull(signalIds, "No signalIds provided"));
            previousSignalIds = List.copyOf(requireNonNull(previousSignalIds, "No previousSignalIds provided"));
            openStepOrders = List.copyOf(requireNonNull(openStepOrders, "No openStepOrders provided"));
            ignoredAnswers = List.copyOf(requireNonNull(ignoredAnswers, "No ignoredAnswers provided"));
            schedulingsBeforeUpgrade = List.copyOf(requireNonNull(schedulingsBeforeUpgrade, "No schedulingsBeforeUpgrade provided"));
        }
    }

    /**
     * An attempt with an ignored answer from outside, in a {@link Memento}
     *
     * @param step the step id the answer's token names, also when an upgrade has renamed the step since
     */
    public record IgnoredAnswer(StepId step, int attempt) {
    }

    /**
     * A pending timer in a {@link Memento}
     *
     * @param order the position in the stored history of its {@code TimerStarted}
     */
    public record PendingTimer(TimerId timer, Instant dueAt, int order) {
    }

    /**
     * An open step in a {@link Memento}
     *
     * @param order      the position in the stored history of its {@code ActivityScheduled}
     * @param scheduling which scheduling under the step id that entry carries it is ({@link #openStepScheduling})
     */
    public record StepOrder(StepId step, int order, int scheduling) {
    }

    /**
     * How often a step id was scheduled before the last upgrade, in a {@link Memento}
     *
     * @param step the id the {@code ActivityScheduled} entries carry
     */
    public record StepSchedulings(StepId step, int count) {
    }

    /** A step's failed attempts in a {@link Memento} */
    public record StepAttempts(StepId step, int failed) {
    }

    /**
     * @return this view's bookkeeping as plain data
     */
    public Memento memento() {
        return new Memento(type,
                           List.copyOf(scheduled.values()),
                           closedSteps.stream().sorted(Comparator.comparing(StepId::toString)).toList(),
                           pendingTimers.entrySet().stream().map(e -> new PendingTimer(e.getKey(), e.getValue(), pendingTimerOrders.get(e.getKey()))).toList(),
                           status,
                           result,
                           stopReason,
                           size,
                           failedAttempts.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(StepId::toString)))
                                         .map(e -> new StepAttempts(e.getKey(), e.getValue())).toList(),
                           started.values().stream().sorted(Comparator.comparing(s -> s.step().toString())).toList(),
                           startedAt,
                           businessKey,
                           lastAt,
                           lastError,
                           cancelRequested,
                           List.copyOf(signalIds),
                           List.copyOf(previousSignalIds),
                           List.copyOf(openStepOrders.values()),
                           List.copyOf(ignoredAnswers),
                           schedulingsBeforeUpgrade.entrySet().stream().map(e -> new StepSchedulings(e.getKey(), e.getValue())).toList());
    }

    /**
     * @return a view equal to the one {@code memento} was taken from
     */
    public static HistoryView restore(Memento memento) {
        requireNonNull(memento, "No memento provided");
        var view = new HistoryView();
        view.type = memento.type();
        memento.scheduled().forEach(s -> view.scheduled.put(s.step(), s));
        view.closedSteps.addAll(memento.closedSteps());
        memento.pendingTimers().forEach(t -> {
            view.pendingTimers.put(t.timer(), t.dueAt());
            view.pendingTimerOrders.put(t.timer(), t.order());
        });
        memento.openStepOrders().forEach(s -> view.openStepOrders.put(s.step(), s));
        memento.schedulingsBeforeUpgrade().forEach(s -> view.schedulingsBeforeUpgrade.put(s.step(), s.count()));
        view.status = memento.status();
        view.result = memento.result();
        view.stopReason = memento.stopReason();
        view.size = memento.size();
        memento.failedAttempts().forEach(a -> view.failedAttempts.put(a.step(), a.failed()));
        memento.started().forEach(s -> view.started.put(s.step(), s));
        view.startedAt = memento.startedAt();
        view.businessKey = memento.businessKey();
        view.lastAt = memento.lastAt();
        view.lastError = memento.lastError();
        view.cancelRequested = memento.cancelRequested();
        view.signalIds.addAll(memento.signalIds());
        view.previousSignalIds.addAll(memento.previousSignalIds());
        view.ignoredAnswers.addAll(memento.ignoredAnswers());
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
        copy.signalIds.addAll(signalIds);
        copy.previousSignalIds.addAll(previousSignalIds);
        copy.openStepOrders.putAll(openStepOrders);
        copy.schedulingsBeforeUpgrade.putAll(schedulingsBeforeUpgrade);
        copy.pendingTimerOrders.putAll(pendingTimerOrders);
        copy.ignoredAnswers.addAll(ignoredAnswers);
        return copy;
    }

    /**
     * This view without its requests, options and result, its closed steps, claims and step positions, the scheduling
     * counts before an upgrade, the signal ids and the ignored answers: {@link #toStatus}, {@link #isStopped()} and
     * {@link #size()} need none of them. The stop reason and the pending timers' positions are kept, although those three
     * do not read them either ({@link #memento()} reads the positions). Only {@link StatusView} holds such a view, because
     * the accessors of what is left out would answer as if it was never recorded.
     *
     * @return a new view that shares no collection with this one
     */
    HistoryView statusOnly() {
        var view = new HistoryView();
        view.type = type;
        view.status = status;
        view.stopReason = stopReason;
        view.size = size;
        view.startedAt = startedAt;
        view.businessKey = businessKey;
        view.lastAt = lastAt;
        view.lastError = lastError;
        view.cancelRequested = cancelRequested;
        view.pendingTimers.putAll(pendingTimers);
        view.pendingTimerOrders.putAll(pendingTimerOrders);
        for (var open : openSteps()) {
            var step = open.step();
            view.scheduled.put(step, withoutPayload(open));
            var failed = failedAttempts.get(step);
            if (failed != null) {
                view.failedAttempts.put(step, failed);
            }
        }
        return view;
    }

    /**
     * {@link #apply} for a view made by {@link #statusOnly()}, which keeps it one. A closed step is forgotten, its id
     * included: the engine schedules no step id its view already holds, so a later entry under the id can only follow an
     * upgrade that freed it, and an upgrade is never applied here.
     */
    void applyStatusOnly(HistoryEvent event) {
        apply(switch (event) {
            case WorkflowStarted e -> new WorkflowStarted(e.type(), null, e.at(), e.businessKey());
            case ActivityScheduled e -> withoutPayload(e);
            case HistoryEvent.SignalReceived e -> new HistoryEvent.SignalReceived(null, e.at());
            case WorkflowCompleted e -> new WorkflowCompleted(null, e.at());
            case FactIgnored e -> new FactIgnored(e.fact(), e.reason(), e.at());
            default -> event;
        });
        switch (event) {
            case ActivityScheduled e -> openStepOrders.remove(e.step());
            case HistoryEvent.ActivityCompleted e -> forget(e.step());
            case HistoryEvent.ActivityFailed e -> forget(e.step());
            case ActivityStarted e -> started.remove(e.step());
            default -> {
                // the other entries leave no payload, closed step or claim in the view
            }
        }
    }

    private static ActivityScheduled withoutPayload(ActivityScheduled scheduled) {
        return new ActivityScheduled(scheduled.step(), scheduled.activityType(), null, null, scheduled.at());
    }

    private void forget(StepId closed) {
        scheduled.remove(closed);
        closedSteps.remove(closed);
        failedAttempts.remove(closed);
    }

    /** Applies the entry that directly follows the {@link #size()} entries this view covers */
    void apply(HistoryEvent event) {
        // no upgrade follows the entry, so it carries the step id it was recorded under
        applyAt(event, size, event instanceof ActivityScheduled s ? 1 + schedulingsBeforeUpgrade.getOrDefault(s.step(), 0) : 0);
    }

    /**
     * @param order      the position of {@code event} in the stored history
     * @param scheduling for an {@code ActivityScheduled}, which one under its recorded step id it is, from 1; else not read
     */
    private void applyAt(HistoryEvent event, int order, int scheduling) {
        size++;
        lastAt = event.at();
        switch (event) {
            case WorkflowStarted started -> {
                type = started.type();
                startedAt = started.at();
                businessKey = started.businessKey();
                previousSignalIds.addAll(started.previousSignalIds());
            }
            case HistoryEvent.ActivityCompleted completed -> close(completed.step());
            case HistoryEvent.ActivityFailed failed -> {
                close(failed.step());
                lastError = describe(failed.failure());
            }
            case HistoryEvent.TimerFired fired -> removeTimer(fired.timer());
            case HistoryEvent.SignalReceived signal -> {
                if (signal.signalId() != null) {
                    signalIds.add(signal.signalId());
                }
            }
            case HistoryEvent.UpgradeAnnounced ignored -> {
                // a fact for the newer version; the type moved with the WorkflowUpgraded before it
            }
            case HistoryEvent.CancelRequested ignored -> {
                cancelRequested = true;
                if (status == WorkflowInstanceStatus.RUNNING) {
                    status = WorkflowInstanceStatus.CANCELLING;
                }
            }
            case ActivityScheduled s -> {
                scheduled.put(s.step(), s);
                if (isOpen(s.step())) {
                    openStepOrders.put(s.step(), new StepOrder(s.step(), order, scheduling));
                }
            }
            case TimerStarted s -> {
                pendingTimers.put(s.timer(), s.dueAt());
                pendingTimerOrders.put(s.timer(), order);
            }
            case TimerCancelled c -> removeTimer(c.timer());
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
                pendingTimerOrders.clear();
            }
            case WorkflowContinuedAsNew ignored -> status = WorkflowInstanceStatus.COMPLETED;
            case FactIgnored ignored -> {
                if (ignored.attempt() != null) {
                    switch (ignored.fact()) {
                        case Fact.ActivityCompleted completed -> ignoredAnswers.add(new IgnoredAnswer(completed.step(), ignored.attempt()));
                        case Fact.ActivityFailed failed -> ignoredAnswers.add(new IgnoredAnswer(failed.step(), ignored.attempt()));
                        default -> {
                        }
                    }
                }
            }
            case WorkflowUpgraded upgraded -> {
                type = upgraded.to();
                runAgainIfDiverged();
            }
            case WorkflowResumed ignored -> runAgainIfDiverged();
        }
    }

    private void close(StepId step) {
        closedSteps.add(step);
        openStepOrders.remove(step);
    }

    private void removeTimer(TimerId timer) {
        pendingTimers.remove(timer);
        pendingTimerOrders.remove(timer);
    }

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

    /**
     * @return the type and version the instance runs: the one recorded at the start, or by the last upgrade; empty
     * before the instance is started
     */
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

    /** @return every step id the history scheduled, in scheduling order */
    public List<StepId> scheduledSteps() {
        return List.copyOf(scheduled.keySet());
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
     * The position in the stored history (0-based) of the {@code ActivityScheduled} of an open step, which holds the id
     * the step was scheduled under when an upgrade has renamed it since. It is known without reading the history, also
     * when a snapshot covers the entry.
     *
     * @param step the step's current id
     * @return empty when the step is not {@linkplain #isOpen open}
     */
    public OptionalInt openStepOrder(StepId step) {
        var open = openStepOrders.get(requireNonNull(step, "No step provided"));
        return open == null ? OptionalInt.empty() : OptionalInt.of(open.order());
    }

    /**
     * Which scheduling under its recorded id an open step is, in this generation's stored history: 1, unless an earlier
     * step was scheduled under the same id and an upgrade dropped or renamed that one. Like {@link #openStepOrder} it is
     * known without reading the history, and a later upgrade that renames the step does not change it.
     *
     * @param step the step's current id
     * @return empty when the step is not {@linkplain #isOpen open}
     */
    public OptionalInt openStepScheduling(StepId step) {
        var open = openStepOrders.get(requireNonNull(step, "No step provided"));
        return open == null ? OptionalInt.empty() : OptionalInt.of(open.scheduling());
    }

    /**
     * {@link #openStepOrder} for the {@code TimerStarted} of a pending timer
     *
     * @param timer the timer's current id
     * @return empty when the timer is not pending
     */
    public OptionalInt pendingTimerOrder(TimerId timer) {
        var order = pendingTimerOrders.get(requireNonNull(timer, "No timer provided"));
        return order == null ? OptionalInt.empty() : OptionalInt.of(order);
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
     * @return the ids of the signals this generation received, in the order they arrived; signals without an id, and
     * signals recorded as {@link FactIgnored}, are not among them
     */
    public List<String> signalIds() {
        return List.copyOf(signalIds);
    }

    /**
     * @param signalId a signal's id, or {@code null} for a signal without one
     * @return true when this generation received a signal with this id, or was started with it among its
     * {@link WorkflowStarted#previousSignalIds()}; false for {@code null}
     */
    public boolean hasReceivedSignal(String signalId) {
        return signalId != null && (signalIds.contains(signalId) || previousSignalIds.contains(signalId));
    }

    /**
     * @param step    the step id the answer's token names
     * @param attempt the attempt the answer's token names
     * @return true when this generation's history holds a {@link FactIgnored} for an answer from outside
     * ({@code completeActivity} or {@code failActivity}) to that attempt, so a further ignored one is not recorded
     */
    public boolean hasIgnoredAnswer(StepId step, int attempt) {
        return ignoredAnswers.contains(new IgnoredAnswer(requireNonNull(step, "No step provided"), attempt));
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
