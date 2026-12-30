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
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Reads a history across its upgrades (phase 7, design *Versioning* point 3). The history itself is never rewritten:
 * every event recorded before a {@link WorkflowUpgraded} is read through that upgrade's {@link StepIdMap}, and through
 * every later upgrade's map in turn. An event of a dropped step or timer is left out of the mapped history, so its
 * result is discarded and a pending timer of it is gone. A payload an upgrade converted (its recorded
 * {@link ConvertedPayload}s, design *Versioning* point 3b) is read as the converted value.
 * <p>
 * A history without upgrades is returned as it is (the same list), so the mapping costs one scan on every other
 * instance. An event the maps do not change is kept as the same object.
 */
public final class UpgradedHistory {
    private UpgradedHistory() {
    }

    /** @return true when the history records at least one {@link WorkflowUpgraded} */
    public static boolean hasUpgrades(List<HistoryEvent> history) {
        requireNonNull(history, "No history provided");
        if (history instanceof SnapshottedHistory snapshotted && snapshotted.usable()) {
            return !snapshotted.snapshot().upgrades().isEmpty();
        }
        for (var event : history) {
            if (event instanceof WorkflowUpgraded) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the history as the instance's current version reads it: each event before an upgrade mapped through that
     * upgrade's map and every later one, events of dropped steps and timers left out
     */
    public static List<HistoryEvent> map(List<HistoryEvent> history) {
        if (!hasUpgrades(history)) {
            return history;
        }
        return mapWithOrders(history).events();
    }

    /**
     * The mapped history ({@link #map}) with, for each of its entries, the position in {@code history} of the stored
     * entry it was read from
     */
    record Mapped(List<HistoryEvent> events, int[] orders) {
    }

    /**
     * {@link #map}, also naming each mapped entry's stored position; used by the upgrade to record its conversions
     * against stored positions
     */
    static Mapped mapWithOrders(List<HistoryEvent> history) {
        requireNonNull(history, "No history provided");
        var upgradeIndexes = new ArrayList<Integer>(2);
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i) instanceof WorkflowUpgraded) {
                upgradeIndexes.add(i);
            }
        }
        var mapped = new ArrayList<HistoryEvent>(history.size());
        var orders = new int[history.size()];
        var firstLater = 0;
        for (int i = 0; i < history.size(); i++) {
            while (firstLater < upgradeIndexes.size() && upgradeIndexes.get(firstLater) <= i) {
                firstLater++;
            }
            var event = history.get(i);
            for (int u = firstLater; u < upgradeIndexes.size() && event != null; u++) {
                var upgraded = (WorkflowUpgraded) history.get(upgradeIndexes.get(u));
                event = map(event, upgraded.stepIds());
                if (event != null && !upgraded.payloads().isEmpty()) {
                    event = convert(event, i, upgraded.payloads());
                }
            }
            if (event != null) {
                orders[mapped.size()] = i;
                mapped.add(event);
            }
        }
        return new Mapped(mapped, Arrays.copyOf(orders, mapped.size()));
    }

    /**
     * @return {@code event} with the payload a recorded conversion replaced at position {@code order} (G143); the same
     * object when none did
     */
    private static HistoryEvent convert(HistoryEvent event, int order, List<ConvertedPayload> payloads) {
        for (var payload : payloads) {
            if (payload.order() != order) {
                continue;
            }
            var value = payload.value();
            event = switch (payload.field()) {
                case INPUT -> event instanceof WorkflowStarted e ? new WorkflowStarted(e.type(), value, e.at(), e.businessKey(), e.previousSignalIds()) : event;
                case REQUEST -> event instanceof ActivityScheduled e ? new ActivityScheduled(e.step(), payload.activityType(), value, e.options(), e.at()) : event;
                case RESULT -> event instanceof HistoryEvent.ActivityCompleted e ? new HistoryEvent.ActivityCompleted(e.step(), value, e.at()) : event;
                case SIGNAL -> event instanceof HistoryEvent.SignalReceived e ? new HistoryEvent.SignalReceived(value, e.at(), e.signalId()) : event;
            };
        }
        return event;
    }

    /**
     * Maps the step id of a queue message through the upgrades recorded at or after {@code fromOrder}, the history
     * position the message was queued at (its {@code historyOrder} metadata).
     *
     * @param fromOrder the size of the history when the message was queued; 0 when unknown (every upgrade applies)
     * @return the step's current id; empty when an upgrade dropped it
     */
    public static Optional<StepId> mapStep(List<HistoryEvent> history, long fromOrder, StepId step) {
        requireNonNull(step, "No step provided");
        Optional<StepId> current = Optional.of(step);
        for (var upgrade : upgradesFrom(history, fromOrder)) {
            current = current.flatMap(s -> upgrade.stepIds().map(s));
        }
        return current;
    }

    /** {@link #mapStep} for a timer id, by the same names (G71) */
    public static Optional<TimerId> mapTimer(List<HistoryEvent> history, long fromOrder, TimerId timer) {
        requireNonNull(timer, "No timer provided");
        Optional<TimerId> current = Optional.of(timer);
        for (var upgrade : upgradesFrom(history, fromOrder)) {
            current = current.flatMap(t -> upgrade.stepIds().map(t));
        }
        return current;
    }

    /**
     * The position of the stored {@link ActivityScheduled} that the mapped history reads as the latest scheduling of
     * {@code step}: the record keeps the id the step was scheduled under, which an upgrade may since have renamed.
     *
     * @param step the step's current id, as the instance's current version names it
     * @return the index in {@code history}; empty when the step was never scheduled (or an upgrade dropped it)
     */
    public static OptionalInt scheduledIndex(List<HistoryEvent> history, StepId step) {
        requireNonNull(history, "No history provided");
        requireNonNull(step, "No step provided");
        var upgrades = hasUpgrades(history);
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i) instanceof ActivityScheduled scheduled) {
                var current = upgrades ? mapStep(history, i + 1, scheduled.step()) : Optional.of(scheduled.step());
                if (current.isPresent() && current.get().equals(step)) {
                    return OptionalInt.of(i);
                }
            }
        }
        return OptionalInt.empty();
    }

    /**
     * The step's original id: the id its latest scheduling was recorded under, before any upgrade renamed it. The
     * activity's idempotency key is built from it, so an external system sees the same key on every attempt of the
     * step, also on a retry after an upgrade renamed the step. Two steps can share an original id, when an upgrade
     * renamed the first and the newer version scheduled another under its old id; {@link HistoryView#openStepScheduling}
     * tells them apart.
     *
     * @param step the step's current id
     * @return the id the stored {@link ActivityScheduled} carries; {@code step} itself when the step was never renamed
     * or never scheduled
     */
    public static StepId originalStep(List<HistoryEvent> history, StepId step) {
        if (!hasUpgrades(history)) {
            // no upgrade renamed anything: the step was scheduled under the id it has
            return requireNonNull(step, "No step provided");
        }
        var index = scheduledIndex(history, step);
        return index.isPresent() ? ((ActivityScheduled) history.get(index.getAsInt())).step() : step;
    }

    private static List<WorkflowUpgraded> upgradesFrom(List<HistoryEvent> history, long fromOrder) {
        requireNonNull(history, "No history provided");
        if (history instanceof SnapshottedHistory snapshotted && snapshotted.usable()) {
            // the snapshot records the upgrades of the prefix it covers; a usable snapshot's tail has none
            return snapshotted.snapshot().upgrades().stream().filter(u -> u.order() >= fromOrder).map(HistorySnapshot.UpgradeAt::upgraded).toList();
        }
        var upgrades = new ArrayList<WorkflowUpgraded>(1);
        for (int i = (int) Math.max(0, Math.min(fromOrder, history.size())); i < history.size(); i++) {
            if (history.get(i) instanceof WorkflowUpgraded upgraded) {
                upgrades.add(upgraded);
            }
        }
        return upgrades;
    }

    /**
     * @return {@code event} with its step or timer id mapped; the same object when nothing changes; null when the
     * event belongs to a dropped step or timer
     */
    static HistoryEvent map(HistoryEvent event, StepIdMap map) {
        if (map.isIdentity()) {
            return event;
        }
        return switch (event) {
            case HistoryEvent.ActivityCompleted e -> step(e.step(), map, e, s -> new HistoryEvent.ActivityCompleted(s, e.result(), e.at()));
            case HistoryEvent.ActivityFailed e -> step(e.step(), map, e, s -> new HistoryEvent.ActivityFailed(s, e.failure(), e.at()));
            case ActivityScheduled e -> step(e.step(), map, e, s -> new ActivityScheduled(s, e.activityType(), e.request(), e.options(), e.at()));
            case ActivityStarted e -> step(e.step(), map, e, s -> new ActivityStarted(s, e.attempt(), e.worker(), e.leaseUntil(), e.at()));
            case ActivityAttemptFailed e -> step(e.step(), map, e, s -> new ActivityAttemptFailed(s, e.attempt(), e.failure(), e.nextAttempt(), e.at()));
            case HistoryEvent.TimerFired e -> timer(e.timer(), map, e, t -> new HistoryEvent.TimerFired(t, e.at()));
            case TimerStarted e -> timer(e.timer(), map, e, t -> new TimerStarted(t, e.dueAt(), e.at()));
            case TimerCancelled e -> timer(e.timer(), map, e, t -> new TimerCancelled(t, e.at()));
            default -> event;
        };
    }

    private static HistoryEvent step(StepId step, StepIdMap map, HistoryEvent event, java.util.function.Function<StepId, HistoryEvent> rebuild) {
        var mapped = map.map(step);
        if (mapped.isEmpty()) {
            return null;
        }
        return mapped.get().equals(step) ? event : rebuild.apply(mapped.get());
    }

    private static HistoryEvent timer(TimerId timer, StepIdMap map, HistoryEvent event, java.util.function.Function<TimerId, HistoryEvent> rebuild) {
        var mapped = map.map(timer);
        if (mapped.isEmpty()) {
            return null;
        }
        return mapped.get().equals(timer) ? event : rebuild.apply(mapped.get());
    }
}
