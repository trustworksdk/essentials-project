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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.operations.FetchStream;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.dsl.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase 8: a long DSL workflow on PostgreSQL writes history snapshots in its transitions, and an instance whose
 * snapshot row is corrupted finishes from the full history.
 */
class HistorySnapshotsIT extends AbstractWorkflowIT {
    static final WorkflowName NAME = WorkflowName.of("SnapshotFlow");

    public record Input(int before, int after) {
    }

    public record Add(int i) {
    }

    public record Go(String by) {
    }

    public static final class SnapshotFlow extends StepWorkflow<Input, Integer> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(NAME.toString(), 1);
        }

        @Override
        protected Integer run(Input input, StepContext ctx) {
            int sum = 0;
            for (int i = 0; i < input.before(); i++) {
                sum += ctx.step("a" + i, new Add(i), Integer.class);
            }
            ctx.awaitSignal("go", Go.class);
            for (int i = 0; i < input.after(); i++) {
                sum += ctx.step("b" + i, new Add(i), Integer.class);
            }
            return sum;
        }
    }

    @WorkflowActivity(value = "Snapshot.Add", transactional = true)
    public static final class AddActivity implements Activity<Add, Integer> {
        @Override
        public Integer execute(Add request, ActivityContext ctx) {
            return request.i();
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new SnapshotFlow()).registerActivity(new AddActivity());
    }

    record SnapshotRow(int format, int size) {
    }

    Optional<SnapshotRow> snapshotRow(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT format, history_size FROM " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                                         " WHERE type_name = :type AND workflow_id = :id AND generation = 0")
                                     .bind("type", NAME.toString()).bind("id", id.toString())
                                     .map((rs, ctx) -> new SnapshotRow(rs.getInt("format"), rs.getInt("history_size"))).findOne());
    }

    int expected(Input input) {
        return input.before() * (input.before() - 1) / 2 + input.after() * (input.after() - 1) / 2;
    }

    @Test
    void a_long_workflow_writes_snapshots_and_survives_a_corrupt_snapshot_row() {
        startWorkflows(registry(), b -> b.setSnapshotEvery(10));
        var input = new Input(30, 30);
        var intact = WorkflowId.of("snap-intact");
        var corrupt = WorkflowId.of("snap-corrupt");
        workflows.start(SnapshotFlow.class, intact, input);
        workflows.start(SnapshotFlow.class, corrupt, input);
        await().atMost(Duration.ofSeconds(60)).until(() -> workflows.status(NAME, intact).map(WorkflowStatus::status).orElse(null) == WorkflowInstanceStatus.WAITING_SIGNAL &&
                                                          workflows.status(NAME, corrupt).map(WorkflowStatus::status).orElse(null) == WorkflowInstanceStatus.WAITING_SIGNAL);
        var waiting = snapshotRow(intact).orElseThrow();
        assertThat(waiting.format()).isEqualTo(WorkflowSnapshots.FORMAT);
        assertThat(waiting.size()).as("snapshotted in the run up to the wait").isGreaterThanOrEqualTo(history(NAME, intact).size() - 10);

        jdbi.useHandle(h -> h.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.SNAPSHOTS_TABLE +
                                                   " SET state = '{\"state\": {\"com.acme.Gone\": {}}}'::jsonb WHERE workflow_id = :id")
                             .bind("id", corrupt.toString()).execute());
        workflows.signal(SnapshotFlow.class, intact, new Go("ops"));
        workflows.signal(SnapshotFlow.class, corrupt, new Go("ops"));

        for (var id : List.of(intact, corrupt)) {
            awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
            assertThat(HistoryViewResult.of(history(NAME, id))).as(id.toString()).isEqualTo(expected(input));
            var row = snapshotRow(id).orElseThrow();
            assertThat(row.size()).as("snapshotted after the wait too").isGreaterThan(waiting.size());
        }
    }

    /**
     * Phase 11 (Q2.1): the head row's lock reads the snapshot in the same statement; a long history still gets its
     * snapshot from it, a snapshot row of another generation is never handed out, and a short history has none.
     */
    @Test
    void the_head_lock_reads_the_snapshot_of_the_current_generation_only() {
        startWorkflows(registry(), b -> b.setSnapshotEvery(10));
        var longId = WorkflowId.of("snap-long");
        var shortId = WorkflowId.of("snap-short");
        workflows.start(SnapshotFlow.class, longId, new Input(30, 0));
        workflows.start(SnapshotFlow.class, shortId, new Input(1, 0));
        awaitStatus(NAME, longId, WorkflowInstanceStatus.WAITING_SIGNAL);
        awaitStatus(NAME, shortId, WorkflowInstanceStatus.WAITING_SIGNAL);
        var written = snapshotRow(longId).orElseThrow();

        var locked = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, longId)).orElseThrow();
        assertThat(locked.generation()).isZero();
        var row = locked.snapshot().orElseThrow();
        assertThat(row.size()).isEqualTo(written.size());
        assertThat(WorkflowSnapshots.decode(row.format(), row.size(), row.view(), row.state())).as("the long history's snapshot reads back").isPresent();

        var shortLocked = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, shortId)).orElseThrow();
        assertThat(shortLocked.snapshot()).as("a history shorter than snapshotEvery has no snapshot").isEmpty();
        Optional<WorkflowSnapshots.LockedHead> none = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, WorkflowId.of("snap-none")));
        assertThat(none).isEmpty();

        // A snapshot row of a generation the head row has moved past is not the current generation's
        jdbi.useHandle(h -> h.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                   " SET generation = 1 WHERE type_name = :type AND workflow_id = :id")
                             .bind("type", NAME.toString()).bind("id", longId.toString()).execute());
        var moved = jdbi.inTransaction(h -> WorkflowSnapshots.lockHeadWithSnapshot(h, NAME, longId)).orElseThrow();
        assertThat(moved.generation()).isEqualTo(1);
        assertThat(moved.snapshot()).isEmpty();
        jdbi.useHandle(h -> h.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                   " SET generation = 0 WHERE type_name = :type AND workflow_id = :id")
                             .bind("type", NAME.toString()).bind("id", longId.toString()).execute());

        // and the engine finishes the long instance from it
        workflows.signal(SnapshotFlow.class, longId, new Go("ops"));
        awaitStatus(NAME, longId, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryViewResult.of(history(NAME, longId))).isEqualTo(expected(new Input(30, 0)));
    }

    static final WorkflowName FAN_OUT = WorkflowName.of("FanOutFlow");

    public record Chunk(long i) {
    }

    /** {@code n} external steps scheduled in one transition, then a timer */
    public static final class FanOutFlow extends StepWorkflow<Integer, Integer> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(FAN_OUT.toString(), 1);
        }

        @Override
        protected Integer run(Integer n, StepContext ctx) {
            var results = ctx.forEachChunk("chunk", n, 1, n, Chunk::new, Integer.class);
            ctx.sleep("nap", Duration.ofMillis(100));
            return results.size();
        }
    }

    @WorkflowActivity("Snapshot.Chunk")
    public static final class ChunkActivity implements Activity<Chunk, Integer> {
        @Override
        public Integer execute(Chunk request, ActivityContext ctx) {
            return 1;
        }
    }

    /** Records the streams read whole, from the first entry with no upper bound, as a transition's full load reads them */
    static final class FullLoads implements EventStoreInterceptor {
        final List<String> streams = new CopyOnWriteArrayList<>();

        @Override
        public <ID> Optional<AggregateEventStream<ID>> intercept(FetchStream<ID> operation,
                                                                 EventStoreInterceptorChain<FetchStream<ID>, Optional<AggregateEventStream<ID>>> chain) {
            var stream = chain.proceed();
            var range = operation.getEventOrderRange();
            if (range.fromInclusive == 0 && range.isOpenRange() && stream.isPresent()) {
                streams.add(operation.getAggregateId().toString());
            }
            return stream;
        }
    }

    /** Waits on the instances view, which reads no history with an open range, so the wait is not counted by {@link FullLoads} */
    private void awaitCompletedInView(WorkflowName type, WorkflowId id) {
        await().atMost(Duration.ofSeconds(20))
               .until(() -> workflows.queries().find(type, id).map(s -> s.status() == WorkflowInstanceStatus.COMPLETED).orElse(false));
    }

    /** Every entry that has a cause as {@code <entry> <- <causing entry>}, each named by its record and its step or timer */
    private List<String> causes(WorkflowName type, WorkflowId id) {
        var events = persistedEvents(type, id);
        var names = new HashMap<Object, String>();
        events.forEach(e -> names.put(e.eventId(), name(HistoryEventSerializer.deserialize(e.event()))));
        return events.stream().filter(e -> e.causedByEventId().isPresent())
                     .map(e -> names.get(e.eventId()) + " <- " + names.get(e.causedByEventId().get())).sorted().toList();
    }

    private static String name(HistoryEvent event) {
        return event.getClass().getSimpleName() + switch (event) {
            case HistoryEvent.ActivityScheduled e -> " " + e.step();
            case HistoryEvent.ActivityStarted e -> " " + e.step();
            case HistoryEvent.ActivityCompleted e -> " " + e.step();
            case HistoryEvent.TimerStarted e -> " " + e.timer();
            case HistoryEvent.TimerFired e -> " " + e.timer();
            default -> "";
        };
    }

    @Test
    void steps_and_timers_started_before_the_snapshot_run_without_loading_the_full_history_and_keep_their_causes() {
        var fullLoads = new FullLoads();
        eventStore.addEventStoreInterceptor(fullLoads);
        var registry = new WorkflowRegistry().register(new FanOutFlow()).registerActivity(new ChunkActivity());
        var steps = 6;
        // a snapshot in every transition: each step's ActivityScheduled and the TimerStarted are always covered by it
        startWorkflows(registry, b -> b.setSnapshotEvery(1));
        var snapshotted = WorkflowId.of("fan-snapshotted");
        workflows.start(FanOutFlow.class, snapshotted, steps);
        awaitCompletedInView(FAN_OUT, snapshotted);
        assertThat(fullLoads.streams).as("no claim, completion or timer read the whole history").isEmpty();
        workflows.stop();

        startWorkflows(registry, b -> b.setSnapshotEvery(0));
        var plain = WorkflowId.of("fan-plain");
        workflows.start(FanOutFlow.class, plain, steps);
        awaitCompletedInView(FAN_OUT, plain);
        assertThat(fullLoads.streams).as("without snapshots every transition reads it").contains(plain.toString());

        // the chunk that completes last starts the timer, and which one that is differs between the runs
        Predicate<String> startsTimer = cause -> cause.startsWith("TimerStarted nap <- ");
        var snapshottedCauses = causes(FAN_OUT, snapshotted);
        var plainCauses = causes(FAN_OUT, plain);
        assertThat(snapshottedCauses.stream().filter(startsTimer)).singleElement().asString()
                                                                  .startsWith("TimerStarted nap <- ActivityScheduled chunk#chunk-");
        assertThat(snapshottedCauses.stream().filter(startsTimer.negate()))
                .containsExactlyElementsOf(plainCauses.stream().filter(startsTimer.negate()).toList())
                .contains("ActivityStarted chunk#chunk-0003 <- ActivityScheduled chunk#chunk-0003",
                          "ActivityCompleted chunk#chunk-0003 <- ActivityScheduled chunk#chunk-0003",
                          "TimerFired nap <- TimerStarted nap");
    }

    /** {@link UpgradeFlow#V1} and {@link UpgradeFlow#V2} with their state snapshotted */
    static final UpgradeFlow SNAPSHOTTED_V1 = new UpgradeFlow(1, "reserve-stock", "deadline", "reserve:", false, false, false) {
        @Override
        public boolean snapshotState() {
            return true;
        }
    };
    static final UpgradeFlow SNAPSHOTTED_V2 = new UpgradeFlow(2, "reserve", "deadline-v2", "reserve:", false, false, false) {
        @Override
        public boolean snapshotState() {
            return true;
        }
    };

    @Test
    void a_step_and_a_timer_an_upgrade_renamed_before_the_snapshot_keep_key_and_cause_without_loading_the_full_history() {
        var fullLoads = new FullLoads();
        eventStore.addEventStoreInterceptor(fullLoads);
        startWorkflows(UpgradeFlow.registry(SNAPSHOTTED_V1, SNAPSHOTTED_V2), b -> b.setSnapshotEvery(1));
        var id = WorkflowId.of("up-snapshotted");
        // the step's and the timer's messages commit together with the upgrade, so both are handled after it
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            // the timer is due well after the reserve step has run: a timer that fires first completes the instance without it
            workflows.start(SNAPSHOTTED_V1.type(), id, new UpgradeFlow.Input(id.toString(), false, true, Duration.ofSeconds(2)));
            workflows.upgrade(UpgradeFlow.NAME, id, 2);
            // the upgrade itself reads the whole history
            fullLoads.streams.clear();
        });
        awaitCompletedInView(UpgradeFlow.NAME, id);

        assertThat(fullLoads.streams).isEmpty();
        List<String> keys = jdbi.withHandle(h -> h.createQuery("SELECT detail FROM effects WHERE workflow_id = :id AND step = 'reserve'")
                                                  .bind("id", id.toString()).mapTo(String.class).list());
        assertThat(keys).containsExactly("UpgradeFlow:" + id + ":reserve-stock");
        assertThat(causes(UpgradeFlow.NAME, id)).contains("ActivityCompleted reserve <- ActivityScheduled reserve-stock",
                                                          "TimerFired deadline-v2 <- TimerStarted deadline");
    }

    /** Version 2, which after a {@code Go} schedules a new step under the id its upgrade renamed {@code reserve} from */
    static final UpgradeFlow REUSES_RENAMED_ID_V2 = new UpgradeFlow(2, "reserve", "deadline-v2", "reserve:", false, false, false) {
        @Override
        public boolean snapshotState() {
            return true;
        }

        @Override
        public List<Effect> decide(Input input, Fact fact, Instant at) {
            return switch (fact) {
                case Fact.SignalReceived _ -> List.of(Effects.schedule("reserve-stock", new Reserve(input.name(), "more:")));
                case Fact.ActivityCompleted completed when completed.step().is("reserve-stock") -> List.of(Effects.complete("done"));
                default -> super.decide(input, fact, at);
            };
        }
    };

    @Test
    void a_new_step_under_the_id_an_upgrade_renamed_gets_an_idempotency_key_of_its_own_without_loading_the_full_history() {
        var fullLoads = new FullLoads();
        eventStore.addEventStoreInterceptor(fullLoads);
        startWorkflows(UpgradeFlow.registry(SNAPSHOTTED_V1, REUSES_RENAMED_ID_V2), b -> b.setSnapshotEvery(1));
        var id = WorkflowId.of("up-reused-id");
        workflows.start(SNAPSHOTTED_V1.type(), id, new UpgradeFlow.Input(id.toString(), false, true, null));
        awaitStatus(UpgradeFlow.NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        workflows.upgrade(UpgradeFlow.NAME, id, 2);
        // the wait and the upgrade read the whole history
        fullLoads.streams.clear();

        workflows.signal(UpgradeFlow.NAME, id, new UpgradeFlow.Go("ops"));
        awaitCompletedInView(UpgradeFlow.NAME, id);

        assertThat(fullLoads.streams).isEmpty();
        List<String> keys = jdbi.withHandle(h -> h.createQuery("SELECT detail FROM effects WHERE workflow_id = :id ORDER BY detail")
                                                  .bind("id", id.toString()).mapTo(String.class).list());
        assertThat(keys).containsExactly("UpgradeFlow:" + id + ":reserve-stock", "UpgradeFlow:" + id + ":reserve-stock:2");
    }

    static final class HistoryViewResult {
        static Object of(List<dk.trustworks.essentials.components.workflows.engine.HistoryEvent> history) {
            return dk.trustworks.essentials.components.workflows.engine.HistoryView.of(history).result().orElse(null);
        }
    }
}
