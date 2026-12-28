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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EventJSON;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventName;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The JSON contract of the persisted engine records (plan ground rule: every persisted engine record gets a golden
 * document when it is introduced). A history record's document is what the event store persists for it: its stable
 * event name ({@link HistoryEventNames}, decision G32) and its payload, written by {@link WorkflowJson#eventSerializer()}.
 * A queue message's document is its JSON from the queue's Essentials mapper. What is written must equal the document,
 * and the document must read back to the record.
 * <p>
 * <b>Never regenerate a golden document.</b> A missing one is written once when the test runs with
 * {@code -Dworkflow.golden.write=true}; an existing one is never overwritten. A failing comparison means the persisted
 * shape changed, which breaks every stored history: change the code, not the document.
 * <p>
 * The one exception so far: on 2026-12-11 the history documents were regenerated once, when the records moved from
 * class-name event types to stable {@code wf.*} event names (decision QP-5951667853, G32). That was allowed only because
 * the module had never been released, so no stored history existed. It is not a precedent.
 */
class HistoryJsonGoldenTest {
    static final Path    GOLDEN = Paths.get("src/test/resources/workflow-golden");
    static final Instant AT     = Instant.parse("2026-12-14T09:00:00.123456Z");

    static final StepId  STEP  = StepId.of("reserve");
    static final TimerId TIMER = TimerId.of("day-close");

    static Map<String, Object> historyRecords() {
        var records = new LinkedHashMap<String, Object>();
        records.put("WorkflowStarted", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 2),
                                                           new GoldenPayloads.PlaceOrder("o-1", new BigDecimal("10.50"), 100), AT, "order-o-1"));
        // without a business key (written before phase 6, or started without one): the field is absent, not null
        records.put("WorkflowStarted-string-input", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 1), "o-1", AT));
        records.put("WorkflowStarted-null-input", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 1), null, AT));
        records.put("WorkflowStarted-previous-signal-ids", new WorkflowStarted(WorkflowType.of("OrderLifecycle", 1), "o-1", AT, null, List.of("e-1", "e-2")));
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
        records.put("SignalReceived-signal-id", new HistoryEvent.SignalReceived(new GoldenPayloads.Fill("f-1", 60), AT, "e-1"));
        records.put("CancelRequested", new HistoryEvent.CancelRequested("customer cancelled", AT));
        records.put("WorkflowCompleted", new WorkflowCompleted(GoldenPayloads.Outcome.SETTLED, AT));
        records.put("WorkflowFailed", new WorkflowFailed("step reserve failed: boom", AT));
        records.put("WorkflowTerminated", new WorkflowTerminated("operator stopped it", AT));
        records.put("WorkflowContinuedAsNew", new WorkflowContinuedAsNew(new GoldenPayloads.PlaceOrder("o-1", new BigDecimal("10.50"), 40), 1, AT));
        records.put("WorkflowDiverged", new WorkflowDiverged("step 'reserve' is in the history with another request", AT));
        records.put("WorkflowUpgraded", new HistoryEvent.WorkflowUpgraded(WorkflowType.of("OrderLifecycle", 1), WorkflowType.of("OrderLifecycle", 2),
                                                                          dk.trustworks.essentials.components.workflows.upgrade.StepIdMap.builder()
                                                                                  .rename("reserve-stock", "reserve").drop("fraud-check").build(), AT));
        records.put("WorkflowUpgraded-converted", new HistoryEvent.WorkflowUpgraded(WorkflowType.of("OrderLifecycle", 1), WorkflowType.of("OrderLifecycle", 2),
                                                                                    dk.trustworks.essentials.components.workflows.upgrade.StepIdMap.identity(), AT,
                                                                                    List.of(new dk.trustworks.essentials.components.workflows.upgrade.ConvertedPayload(
                                                                                            2, dk.trustworks.essentials.components.workflows.upgrade.ConvertedPayload.Field.RESULT,
                                                                                            new GoldenPayloads.Reserved("r-1")))));
        records.put("UpgradeAnnounced", new HistoryEvent.UpgradeAnnounced(WorkflowType.of("OrderLifecycle", 1), WorkflowType.of("OrderLifecycle", 2), AT));
        records.put("WorkflowResumed", new HistoryEvent.WorkflowResumed("resumed", AT));
        records.put("FactIgnored-Started", new FactIgnored(new Fact.Started(new GoldenPayloads.PlaceOrder("o-1", BigDecimal.ONE, 1)), "instance is COMPLETED", AT));
        records.put("FactIgnored-ActivityCompleted", new FactIgnored(new Fact.ActivityCompleted(STEP, new GoldenPayloads.Reserved("r-1")), "step 'reserve' has already completed or failed", AT));
        records.put("FactIgnored-ActivityCompleted-attempt", new FactIgnored(new Fact.ActivityCompleted(STEP, new GoldenPayloads.Reserved("r-1")),
                                                                             "step 'reserve' has already completed or failed", AT, 2));
        records.put("FactIgnored-ActivityFailed", new FactIgnored(new Fact.ActivityFailed(STEP, new Failure("java.lang.IllegalStateException", "boom", false)), "instance is FAILED", AT));
        records.put("FactIgnored-TimerFired", new FactIgnored(new Fact.TimerFired(TIMER), "timer 'day-close' is not pending", AT));
        records.put("FactIgnored-SignalReceived", new FactIgnored(new Fact.SignalReceived(new GoldenPayloads.Fill("f-2", 1)), "instance is COMPLETED", AT));
        records.put("FactIgnored-CancelRequested", new FactIgnored(new Fact.CancelRequested("too late"), "instance is COMPLETED", AT));
        records.put("FactIgnored-Upgraded", new FactIgnored(new Fact.Upgraded(WorkflowType.of("OrderLifecycle", 1), WorkflowType.of("OrderLifecycle", 2)),
                                                            "instance is COMPLETED", AT));
        return records;
    }

    static Map<String, Object> queueMessages() {
        var records = new LinkedHashMap<String, Object>();
        records.put("queue-RunActivity", new RunActivity(WorkflowId.of("o-1"), 0, STEP, 3));
        records.put("queue-FireTimer", new FireTimer(WorkflowId.of("o-1"), 0, TIMER, AT.plus(Duration.ofHours(8))));
        records.put("queue-Resume", new Resume(WorkflowId.of("o-1"), 0));
        records.put("queue-ActivityDeadline", new ActivityDeadline(WorkflowId.of("o-1"), 0, STEP, 2));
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
        var serializer = WorkflowJson.eventSerializer();
        var mapper     = WorkflowJson.mapper();
        return historyRecords().entrySet().stream().map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
            var record    = (HistoryEvent) entry.getValue();
            var persisted = serializer.serializeEvent(record);
            assertThat(persisted.getEventType()).as("a history record is never persisted under its class name").isEmpty();
            var written = mapper.createObjectNode()
                                .put("eventName", persisted.getEventTypeOrNamePersistenceValue())
                                .set("payload", mapper.readTree(persisted.getJson()));
            var golden = golden(entry.getKey(), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(written), record);
            var document = mapper.readTree(golden);
            assertThat((Object) written).as("persisted event of %s", entry.getKey()).isEqualTo(document);
            // how the event store hands it back: raw JSON under its event name
            var stored = new EventJSON(serializer, EventName.of(document.get("eventName").asString()), mapper.writeValueAsString(document.get("payload")));
            assertThat(HistoryEventSerializer.deserialize(stored)).isEqualTo(record);
        })).toList();
    }

    @TestFactory
    List<DynamicTest> queue_messages_match_their_golden_documents() {
        var mapper = EssentialsObjectMappers.createJackson3ObjectMapper();
        return queueMessages().entrySet().stream().map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
            var golden = golden(entry.getKey(), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(entry.getValue()), entry.getValue());
            assertThat(mapper.readTree(mapper.writeValueAsString(entry.getValue()))).as("JSON of %s", entry.getKey()).isEqualTo(mapper.readTree(golden));
            assertThat(mapper.readValue(golden, entry.getValue().getClass())).isEqualTo(entry.getValue());
        })).toList();
    }

    /**
     * Decision G42: the queues persist a message's payload type as its class name (no stable-name seam in the queue
     * modules yet), so moving or renaming a queue message breaks every message still queued. This document pins each
     * one's class name.
     */
    @Test
    void queue_message_payload_types_match_their_golden_document() throws IOException {
        var mapper = EssentialsObjectMappers.createJackson3ObjectMapper();
        var types = mapper.createObjectNode();
        queueMessages().values().stream().map(Object::getClass).distinct().forEach(c -> types.put(c.getSimpleName(), c.getName()));
        var golden = golden("queue-payload-types", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(types), types);
        assertThat((Object) types).isEqualTo(mapper.readTree(golden));
    }

    /**
     * @return the golden document {@code name}; a missing one is written from {@code written} when
     * {@code -Dworkflow.golden.write=true}, and the test fails either way
     */
    private static String golden(String name, String written, Object record) throws IOException {
        var file = GOLDEN.resolve(name + ".json");
        if (!Files.exists(file)) {
            if (Boolean.getBoolean("workflow.golden.write")) {
                write(file, written);
            }
            throw new AssertionError("No golden document " + file + " for " + record + " (written now: " + Boolean.getBoolean("workflow.golden.write") + ")");
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static void write(Path file, String json) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, json + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }
}
