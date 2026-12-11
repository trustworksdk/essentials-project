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

import dk.trustworks.essentials.components.foundation.messaging.queue.Message;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.dsl.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Phase 8 (B): {@code continueAsNew} on PostgreSQL. Each generation is its own stream ({@code <id>~<n>}), the head row
 * names the current one, and everything addressed by id reaches it.
 */
class ContinueAsNewIT extends AbstractWorkflowIT {
    static final WorkflowName NAME = WorkflowName.of("PollFlow");

    public record Round(int round, int rounds, boolean waitForSignal) {
    }

    public record Poll(int round) {
    }

    public record Go(String by) {
    }

    /** Polls once per generation (optionally after a signal) and continues as new until the last round */
    public static final class PollFlow extends StepWorkflow<Round, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(NAME.toString(), 1);
        }

        @Override
        protected String run(Round input, StepContext ctx) {
            if (input.waitForSignal()) {
                ctx.awaitSignal("go", Go.class);
            }
            var polled = ctx.step("poll", new Poll(input.round()), Integer.class);
            if (input.round() < input.rounds()) {
                throw ctx.continueAsNew(new Round(input.round() + 1, input.rounds(), input.waitForSignal()));
            }
            return "polled " + polled;
        }
    }

    @WorkflowActivity(value = "Poll.Poll", transactional = true)
    public static final class PollActivity implements Activity<Poll, Integer> {
        @Override
        public Integer execute(Poll request, ActivityContext ctx) {
            return request.round();
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new PollFlow()).registerActivity(new PollActivity());
    }

    List<HistoryEvent> history(WorkflowId id, int generation) {
        return unitOfWorkFactory.withUnitOfWork(uow -> workflows.historyStore().generation(generation).load(NAME, id));
    }

    int headGeneration(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT generation FROM " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                          " WHERE type_name = :type AND workflow_id = :id")
                                     .bind("type", NAME.toString()).bind("id", id.toString()).mapTo(Integer.class).one());
    }

    List<String> instanceRows(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT generation || ':' || status FROM " + DurableWorkflowsSchemaContributor.INSTANCES_TABLE +
                                                          " WHERE type_name = :type AND workflow_id = :id")
                                     .bind("type", NAME.toString()).bind("id", id.toString()).mapTo(String.class).list());
    }

    @Test
    void a_polling_workflow_continues_as_new_five_times_and_completes_and_the_view_shows_the_last_generation() {
        startWorkflows(registry());
        var id = WorkflowId.of("poll-5");
        workflows.start(PollFlow.class, id, new Round(0, 5, false), StartOptions.withBusinessKey("order-5"));

        await().atMost(Duration.ofSeconds(30)).until(() -> headGeneration(id) == 5 &&
                workflows.status(NAME, id).map(WorkflowStatus::status).orElse(null) == WorkflowInstanceStatus.COMPLETED);

        var status = workflows.status(NAME, id).orElseThrow();
        assertThat(status.generation()).isEqualTo(5);
        assertThat(status.businessKey()).isEqualTo("order-5");
        for (int generation = 0; generation < 5; generation++) {
            var history = history(id, generation);
            assertThat(history.getFirst()).isInstanceOf(HistoryEvent.WorkflowStarted.class);
            assertThat(((HistoryEvent.WorkflowStarted) history.getFirst()).input()).isEqualTo(new Round(generation, 5, false));
            assertThat(history.getLast()).isEqualTo(new HistoryEvent.WorkflowContinuedAsNew(new Round(generation + 1, 5, false), generation + 1, history.getLast().at()));
        }
        var last = history(id, 5);
        assertThat(last.getLast()).isInstanceOf(HistoryEvent.WorkflowCompleted.class);
        assertThat(((HistoryEvent.WorkflowCompleted) last.getLast()).result()).isEqualTo("polled 5");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(instanceRows(id)).containsExactly("5:COMPLETED"));

        // start with the same id is idempotent against the current generation's input only
        assertThat(workflows.start(PollFlow.class, id, new Round(5, 5, false))).isEqualTo(WorkflowType.of(NAME.toString(), 1));
        assertThatThrownBy(() -> workflows.start(PollFlow.class, id, new Round(0, 5, false)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("generation 5");
        await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_signal_after_a_continue_reaches_the_new_generation_and_a_late_message_for_the_old_one_is_ignored() {
        startWorkflows(registry());
        var id = WorkflowId.of("poll-signal");
        workflows.start(PollFlow.class, id, new Round(0, 1, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);

        workflows.signal(PollFlow.class, id, new Go("first"));
        await().atMost(Duration.ofSeconds(20)).until(() -> headGeneration(id) == 1 &&
                workflows.status(NAME, id).map(WorkflowStatus::status).orElse(null) == WorkflowInstanceStatus.WAITING_SIGNAL);
        var closed = history(id, 0).size();

        // a late queue message for generation 0's step is acknowledged and ignored
        durableQueues.queueMessage(EventLogDurableWorkflows.queueName(NAME), Message.of(new RunActivity(id, 0, StepId.of("poll"), 1)));
        await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
        assertThat(history(id, 0)).hasSize(closed);
        assertThat(history(id, 1)).noneMatch(e -> e instanceof HistoryEvent.ActivityScheduled);

        workflows.signal(PollFlow.class, id, new Go("second"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(((HistoryEvent.SignalReceived) history(id, 1).get(1)).signal()).isEqualTo(new Go("second"));
        assertThat(workflows.status(NAME, id).orElseThrow().generation()).isEqualTo(1);
    }

    @Test
    void a_continue_killed_before_its_commit_leaves_nothing_and_succeeds_on_redelivery() {
        var engine = startWorkflows(registry());
        var id = WorkflowId.of("poll-crash");
        workflows.start(PollFlow.class, id, new Round(0, 1, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        var beforeContinue = history(id, 0).size();

        // the poll's transition is the one that continues: kill it, on the queue's thread, after everything was written
        var testThread = Thread.currentThread();
        var killing = new java.util.concurrent.atomic.AtomicBoolean(true);
        var kills = new java.util.concurrent.atomic.AtomicInteger();
        engine.seams(reached -> {
            if (reached == TransitionSeams.Point.MESSAGES_ENQUEUED && Thread.currentThread() != testThread && killing.get()) {
                kills.incrementAndGet();
                throw new IllegalStateException("killed at " + reached);
            }
        });
        workflows.signal(PollFlow.class, id, new Go("first"));
        await().atMost(Duration.ofSeconds(20)).until(() -> kills.get() >= 1);

        assertThat(headGeneration(id)).isZero();
        assertThat(history(id, 0)).hasSize(beforeContinue + 2); // the signal and the poll's ActivityScheduled
        assertThat(history(id, 0).getLast()).isInstanceOf(HistoryEvent.ActivityScheduled.class);
        assertThat(history(id, 1)).isEmpty();

        killing.set(false);
        await().atMost(Duration.ofSeconds(30)).until(() -> headGeneration(id) == 1);
        assertThat(history(id, 0).getLast()).isInstanceOf(HistoryEvent.WorkflowContinuedAsNew.class);
        assertThat(history(id, 1).getFirst()).isInstanceOf(HistoryEvent.WorkflowStarted.class);
        assertThat(history(id, 0)).filteredOn(e -> e instanceof HistoryEvent.ActivityCompleted).hasSize(1);
    }
}
