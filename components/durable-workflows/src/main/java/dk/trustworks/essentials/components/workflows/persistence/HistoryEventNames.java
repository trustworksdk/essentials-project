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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventName;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The stable event name of every {@link HistoryEvent} record (decision G32): the event type a record is persisted under
 * in its {@code wf_<name>} stream, {@code wf.<RecordName>}, stored as an event-store {@link EventName} rather than the
 * record's class name. The engine may move or rename its record classes; the names below must never change, as they are
 * what every stored history refers to. The application objects inside a record keep their class names (decision G28).
 * <p>
 * The table is the only place a name is spelled out; {@code HistoryEventNamesTest} checks that every record has exactly
 * one name and that no two records share one.
 */
public final class HistoryEventNames {
    /** Prefix of every history record's event name */
    public static final String PREFIX = "wf.";

    private static final Map<Class<? extends HistoryEvent>, EventName> NAMES = table(Map.entry(WorkflowStarted.class, "wf.WorkflowStarted"),
                                                                                     Map.entry(ActivityCompleted.class, "wf.ActivityCompleted"),
                                                                                     Map.entry(ActivityFailed.class, "wf.ActivityFailed"),
                                                                                     Map.entry(TimerFired.class, "wf.TimerFired"),
                                                                                     Map.entry(SignalReceived.class, "wf.SignalReceived"),
                                                                                     Map.entry(CancelRequested.class, "wf.CancelRequested"),
                                                                                     Map.entry(ActivityScheduled.class, "wf.ActivityScheduled"),
                                                                                     Map.entry(TimerStarted.class, "wf.TimerStarted"),
                                                                                     Map.entry(TimerCancelled.class, "wf.TimerCancelled"),
                                                                                     Map.entry(WorkflowCompleted.class, "wf.WorkflowCompleted"),
                                                                                     Map.entry(WorkflowFailed.class, "wf.WorkflowFailed"),
                                                                                     Map.entry(ActivityStarted.class, "wf.ActivityStarted"),
                                                                                     Map.entry(ActivityAttemptFailed.class, "wf.ActivityAttemptFailed"),
                                                                                     Map.entry(WorkflowTerminated.class, "wf.WorkflowTerminated"),
                                                                                     Map.entry(WorkflowContinuedAsNew.class, "wf.WorkflowContinuedAsNew"),
                                                                                     Map.entry(WorkflowDiverged.class, "wf.WorkflowDiverged"),
                                                                                     Map.entry(FactIgnored.class, "wf.FactIgnored"),
                                                                                     Map.entry(WorkflowUpgraded.class, "wf.WorkflowUpgraded"),
                                                                                     Map.entry(WorkflowResumed.class, "wf.WorkflowResumed"),
                                                                                     Map.entry(UpgradeAnnounced.class, "wf.UpgradeAnnounced"));

    private static final Map<EventName, Class<? extends HistoryEvent>> TYPES = reverse(NAMES);

    private HistoryEventNames() {
    }

    /**
     * @return the event name {@code record} is persisted under
     * @throws IllegalArgumentException when the record's class has no name (a record added without a table entry)
     */
    public static EventName nameOf(HistoryEvent record) {
        requireNonNull(record, "No record provided");
        return nameOf(record.getClass());
    }

    /**
     * @return the event name records of {@code type} are persisted under
     * @throws IllegalArgumentException when {@code type} has no name
     */
    public static EventName nameOf(Class<?> type) {
        var name = NAMES.get(requireNonNull(type, "No type provided"));
        if (name == null) {
            throw new IllegalArgumentException("History record " + type.getName() + " has no stable event name in " + HistoryEventNames.class.getSimpleName());
        }
        return name;
    }

    /**
     * @return the history record class persisted under {@code name}
     * @throws IllegalArgumentException when {@code name} is not a history record's event name
     */
    public static Class<? extends HistoryEvent> typeOf(EventName name) {
        var type = TYPES.get(requireNonNull(name, "No name provided"));
        if (type == null) {
            throw new IllegalArgumentException("'" + name + "' is not the event name of a workflow history record");
        }
        return type;
    }

    /**
     * @return every record class with its event name, in table order
     */
    public static Map<Class<? extends HistoryEvent>, EventName> all() {
        return NAMES;
    }

    @SafeVarargs
    private static Map<Class<? extends HistoryEvent>, EventName> table(Map.Entry<Class<? extends HistoryEvent>, String>... entries) {
        var table = new LinkedHashMap<Class<? extends HistoryEvent>, EventName>();
        for (var entry : entries) {
            if (!entry.getValue().startsWith(PREFIX)) {
                throw new IllegalStateException("Event name '" + entry.getValue() + "' does not start with " + PREFIX);
            }
            if (table.put(entry.getKey(), EventName.of(entry.getValue())) != null) {
                throw new IllegalStateException(entry.getKey().getName() + " has more than one event name");
            }
        }
        return Collections.unmodifiableMap(table);
    }

    private static Map<EventName, Class<? extends HistoryEvent>> reverse(Map<Class<? extends HistoryEvent>, EventName> names) {
        var types = new HashMap<EventName, Class<? extends HistoryEvent>>();
        names.forEach((type, name) -> {
            if (types.put(name, type) != null) {
                throw new IllegalStateException("Event name '" + name + "' is used by more than one history record");
            }
        });
        return Map.copyOf(types);
    }
}
