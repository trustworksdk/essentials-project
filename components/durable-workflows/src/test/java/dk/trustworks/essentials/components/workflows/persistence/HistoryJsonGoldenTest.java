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

import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The JSON contract of the persisted engine records (plan ground rule: every persisted engine record gets a golden
 * document when it is introduced). Each record is written by {@link WorkflowJson#mapper()} (history) or the queue's
 * Essentials mapper (queue messages) and must equal its document in {@code src/test/resources/workflow-golden}, and the
 * document must read back to the record.
 * <p>
 * <b>Never regenerate a golden document.</b> A missing one is written once when the test runs with
 * {@code -Dworkflow.golden.write=true}; an existing one is never overwritten. A failing comparison means the persisted
 * shape changed, which breaks every stored history: change the code, not the document.
 */
class HistoryJsonGoldenTest {
    static final Path    GOLDEN = Paths.get("src/test/resources/workflow-golden");
    static final Instant AT     = Instant.parse("2026-12-14T09:00:00.123456Z");

    static final StepId  STEP  = StepId.of("reserve");
    static final TimerId TIMER = TimerId.of("day-close");

    static Map<String, Object> historyRecords() {
        var records = new LinkedHashMap<String, Object>();
        records.put("WorkflowStarted", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 2),
                                                           new GoldenPayloads.PlaceOrder("o-1", new BigDecimal("10.50"), 100), AT));
        records.put("WorkflowStarted-string-input", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 1), "o-1", AT));
        records.put("WorkflowStarted-null-input", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 1), null, AT));
        records.put("ActivityScheduled", new ActivityScheduled(STEP, "Accounts.Reserve", new GoldenPayloads.Reserve("a-1", 100),
                                                               new ActivityOptions(new RetrySchedule(Duration.ofSeconds(1), 2.0, Duration.ofMinutes(5), 10,
                                                                                                     Set.of(IllegalStateException.class)),
                                                                                   Duration.ofMinutes(10), Duration.ofMinutes(1)),
                                                               AT));
        records.put("ActivityStarted", new ActivityStarted(STEP, 2, "node-1", AT.plusSeconds(60), AT));
        records.put("ActivityAttemptFailed", new ActivityAttemptFailed(STEP, 1, new Failure("java.lang.IllegalStateException", "boom", false),
                                                                       AT.plusSeconds(1), AT));
        records.put("ActivityCompleted", new HistoryEvent.ActivityCompleted(STEP, new GoldenPayloads.Reserved("r-1"), AT));
        records.put("ActivityCompleted-enum-result", new HistoryEvent.ActivityCompleted(STEP, GoldenPayloads.Outcome.SETTLED, AT));
        records.put("ActivityFailed", new HistoryEvent.ActivityFailed(STEP, Failure.timeout("lease ran out"), AT));
        records.put("TimerStarted", new TimerStarted(TIMER, AT.plus(Duration.ofHours(8)), AT));
        records.put("TimerFired", new HistoryEvent.TimerFired(TIMER, AT));
        records.put("TimerCancelled", new TimerCancelled(TIMER, AT));
        records.put("SignalReceived", new HistoryEvent.SignalReceived(new GoldenPayloads.Fill("f-1", 60), AT));
        records.put("CancelRequested", new HistoryEvent.CancelRequested("customer cancelled", AT));
        records.put("WorkflowCompleted", new WorkflowCompleted(GoldenPayloads.Outcome.SETTLED, AT));
        records.put("WorkflowFailed", new WorkflowFailed("step reserve failed: boom", AT));
        records.put("WorkflowTerminated", new WorkflowTerminated("operator stopped it", AT));
        records.put("WorkflowContinuedAsNew", new WorkflowContinuedAsNew(new GoldenPayloads.PlaceOrder("o-1", new BigDecimal("10.50"), 40), 1, AT));
        records.put("WorkflowDiverged", new WorkflowDiverged("step 'reserve' is in the history with another request", AT));
        records.put("FactIgnored-Started", new FactIgnored(new Fact.Started(new GoldenPayloads.PlaceOrder("o-1", BigDecimal.ONE, 1)), "instance is COMPLETED", AT));
        records.put("FactIgnored-ActivityCompleted", new FactIgnored(new Fact.ActivityCompleted(STEP, new GoldenPayloads.Reserved("r-1")), "step 'reserve' has already completed or failed", AT));
        records.put("FactIgnored-ActivityFailed", new FactIgnored(new Fact.ActivityFailed(STEP, new Failure("java.lang.IllegalStateException", "boom", false)), "instance is FAILED", AT));
        records.put("FactIgnored-TimerFired", new FactIgnored(new Fact.TimerFired(TIMER), "timer 'day-close' is not pending", AT));
        records.put("FactIgnored-SignalReceived", new FactIgnored(new Fact.SignalReceived(new GoldenPayloads.Fill("f-2", 1)), "instance is COMPLETED", AT));
        records.put("FactIgnored-CancelRequested", new FactIgnored(new Fact.CancelRequested("too late"), "instance is COMPLETED", AT));
        return records;
    }

    static Map<String, Object> queueMessages() {
        var records = new LinkedHashMap<String, Object>();
        records.put("queue-RunActivity", new RunActivity(WorkflowId.of("o-1"), 0, STEP, 3));
        records.put("queue-FireTimer", new FireTimer(WorkflowId.of("o-1"), 0, TIMER, AT.plus(Duration.ofHours(8))));
        records.put("queue-Resume", new Resume(WorkflowId.of("o-1"), 0));
        return records;
    }

    @Test
    void every_history_record_kind_has_a_golden_document() {
        Set<Class<?>> covered = historyRecords().values().stream().<Class<?>>map(Object::getClass).collect(java.util.stream.Collectors.toSet());
        List<Class<?>> kinds = Arrays.stream(HistoryEvent.class.getPermittedSubclasses())
                                     .<Class<?>>flatMap(c -> c.isInterface() ? Arrays.stream(c.getPermittedSubclasses()) : java.util.stream.Stream.of(c))
                                     .toList();
        assertThat(covered).containsAll(kinds);
        List<Class<?>> facts = historyRecords().values().stream().filter(r -> r instanceof FactIgnored).<Class<?>>map(r -> ((FactIgnored) r).fact().getClass()).toList();
        assertThat(facts).containsAll(Arrays.<Class<?>>asList(Fact.class.getPermittedSubclasses()));
    }

    @TestFactory
    List<DynamicTest> history_records_match_their_golden_documents() {
        return compare(historyRecords(), WorkflowJson.mapper(), HistoryEvent.class);
    }

    @TestFactory
    List<DynamicTest> queue_messages_match_their_golden_documents() {
        return compare(queueMessages(), EssentialsObjectMappers.createJackson3ObjectMapper(), null);
    }

    private static List<DynamicTest> compare(Map<String, Object> records, ObjectMapper mapper, Class<?> readAs) {
        return records.entrySet().stream().map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
            var file = GOLDEN.resolve(entry.getKey() + ".json");
            var written = mapper.writeValueAsString(entry.getValue());
            if (!Files.exists(file)) {
                if (Boolean.getBoolean("workflow.golden.write")) {
                    write(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(entry.getValue()));
                }
                throw new AssertionError("No golden document " + file + " for " + entry.getValue() + " (written now: " + Boolean.getBoolean("workflow.golden.write") + ")");
            }
            var golden = Files.readString(file, StandardCharsets.UTF_8);
            assertThat(mapper.readTree(written)).as("JSON of %s", entry.getKey()).isEqualTo(mapper.readTree(golden));
            assertThat(mapper.readValue(golden, entry.getValue().getClass())).isEqualTo(entry.getValue());
            if (readAs != null) {
                // how the event store reads it: by the persisted event type, the record's class name
                assertThat(mapper.readValue(golden, Class.forName(entry.getValue().getClass().getName()))).isEqualTo(entry.getValue());
            }
        })).toList();
    }

    private static void write(Path file, String json) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, json + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    /**
     * The event store persists each record's class name as its event type, so these names are part of the contract too.
     */
    @Test
    void persisted_event_type_names_are_stable() {
        assertThat(historyRecords().values().stream().map(r -> r.getClass().getName()).distinct().sorted().toList())
                .containsExactly("dk.trustworks.essentials.components.workflows.engine.HistoryEvent$ActivityAttemptFailed",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$ActivityCompleted",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$ActivityFailed",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$ActivityScheduled",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$ActivityStarted",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$CancelRequested",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$FactIgnored",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$SignalReceived",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$TimerCancelled",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$TimerFired",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$TimerStarted",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$WorkflowCompleted",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$WorkflowContinuedAsNew",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$WorkflowDiverged",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$WorkflowFailed",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$WorkflowStarted",
                                 "dk.trustworks.essentials.components.workflows.engine.HistoryEvent$WorkflowTerminated");
    }
}
