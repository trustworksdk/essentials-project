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
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;

/**
 * Every {@link HistoryEvent} record has exactly one stable event name (decision G32), and the names are pinned: a
 * stored history refers to them, so they never change, whatever the record classes are called.
 */
class HistoryEventNamesTest {

    static List<Class<?>> records() {
        return Arrays.stream(HistoryEvent.class.getPermittedSubclasses())
                     .flatMap(HistoryEventNamesTest::recordsOf)
                     .toList();
    }

    private static Stream<Class<?>> recordsOf(Class<?> type) {
        return type.isInterface() ? Arrays.stream(type.getPermittedSubclasses()).flatMap(HistoryEventNamesTest::recordsOf) : Stream.of(type);
    }

    @Test
    void every_history_record_has_exactly_one_name() {
        assertThat(records()).allMatch(Class::isRecord);
        assertThat(HistoryEventNames.all().keySet()).containsExactlyInAnyOrderElementsOf(records().stream().map(c -> c.asSubclass(HistoryEvent.class)).toList());
        assertThat(new HashSet<>(HistoryEventNames.all().values())).hasSameSizeAs(HistoryEventNames.all().values());
        for (var type : records()) {
            var name = HistoryEventNames.nameOf(type);
            assertThat(name.toString()).startsWith(HistoryEventNames.PREFIX);
            assertThat(HistoryEventNames.typeOf(name)).isEqualTo(type);
        }
    }

    @Test
    void names_are_pinned() {
        var names = new TreeMap<String, String>();
        HistoryEventNames.all().forEach((type, name) -> names.put(name.toString(), type.getSimpleName()));
        assertThat(names.keySet()).containsExactly("wf.ActivityAttemptFailed",
                                                   "wf.ActivityCompleted",
                                                   "wf.ActivityFailed",
                                                   "wf.ActivityScheduled",
                                                   "wf.ActivityStarted",
                                                   "wf.CancelRequested",
                                                   "wf.FactIgnored",
                                                   "wf.SignalReceived",
                                                   "wf.TimerCancelled",
                                                   "wf.TimerFired",
                                                   "wf.TimerStarted",
                                                   "wf.UpgradeAnnounced",
                                                   "wf.WorkflowCompleted",
                                                   "wf.WorkflowContinuedAsNew",
                                                   "wf.WorkflowDiverged",
                                                   "wf.WorkflowFailed",
                                                   "wf.WorkflowResumed",
                                                   "wf.WorkflowStarted",
                                                   "wf.WorkflowTerminated",
                                                   "wf.WorkflowUpgraded");
    }

    @Test
    void an_unknown_name_or_class_is_refused() {
        assertThatThrownBy(() -> HistoryEventNames.typeOf(EventName.of("wf.NoSuchRecord"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HistoryEventNames.nameOf(String.class)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void the_serializer_refuses_anything_but_a_history_record() {
        assertThatThrownBy(() -> WorkflowJson.eventSerializer().serializeEvent("not a record")).isInstanceOf(IllegalArgumentException.class);
    }
}
