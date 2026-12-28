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
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Phase 8 (B): {@code continueAsNew} on PostgreSQL. Each generation is its own stream ({@code <id>~<n>}), the head row
 * names the current one, and everything addressed by id reaches it.
 */
class ContinueAsNewIT extends AbstractWorkflowIT {
    static final WorkflowName NAME = WorkflowName.of("PollFlow");
    /** The idempotency keys the attempts of both poll activities were given */
    static final Set<String>  IDEMPOTENCY_KEYS = ConcurrentHashMap.newKeySet();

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
            IDEMPOTENCY_KEYS.add(ctx.idempotencyKey());
            return request.round();
        }
    }

    static final WorkflowName                       ASYNC_NAME = WorkflowName.of("AsyncPollFlow");
    static final LinkedBlockingQueue<ActivityToken> TOKENS     = new LinkedBlockingQueue<>();

    public record AsyncPoll(int round) {
    }

    /** Like {@link PollFlow}, with an asynchronous poll: every generation schedules step 'poll' again from attempt 1 */
    public static final class AsyncPollFlow extends StepWorkflow<Round, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(ASYNC_NAME.toString(), 1);
        }

        @Override
        protected String run(Round input, StepContext ctx) {
            var polled = ctx.step("poll", new AsyncPoll(input.round()), String.class);
            if (input.round() < input.rounds()) {
                throw ctx.continueAsNew(new Round(input.round() + 1, input.rounds(), false));
            }
            return "polled " + polled;
        }
    }

    /** Hands the attempt's token to the test, as a webhook's callback URL would carry it */
    @WorkflowActivity("Poll.AsyncPoll")
    public static final class AsyncPollActivity implements AsyncActivity<AsyncPoll> {
        @Override
        public void begin(AsyncPoll request, ActivityContext ctx) {
            IDEMPOTENCY_KEYS.add(ctx.idempotencyKey());
            TOKENS.add(ctx.token());
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new PollFlow()).register(new AsyncPollFlow())
                                     .registerActivity(new PollActivity()).registerActivity(new AsyncPollActivity());
    }

    List<HistoryEvent> history(WorkflowId id, int generation) {
        return history(NAME, id, generation);
    }

    List<HistoryEvent> history(WorkflowName name, WorkflowId id, int generation) {
        return unitOfWorkFactory.withUnitOfWork(uow -> workflows.historyStore().generation(generation).load(name, id));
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
        assertThat(IDEMPOTENCY_KEYS).as("every generation's poll has a key of its own")
                                    .contains("PollFlow:poll-5:poll", "PollFlow:poll-5~1:poll", "PollFlow:poll-5~2:poll",
                                              "PollFlow:poll-5~3:poll", "PollFlow:poll-5~4:poll", "PollFlow:poll-5~5:poll");
        var last = history(id, 5);
        assertThat(last.getLast()).isInstanceOf(HistoryEvent.WorkflowCompleted.class);
        assertThat(((HistoryEvent.WorkflowCompleted) last.getLast()).result()).isEqualTo("polled 5");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(instanceRows(id)).containsExactly("5:COMPLETED"));

        // G101: start with the same id is idempotent against the current generation's input and the original one
        var size = history(id, 5).size();
        assertThat(workflows.start(PollFlow.class, id, new Round(5, 5, false))).isEqualTo(WorkflowType.of(NAME.toString(), 1));
        assertThat(workflows.start(PollFlow.class, id, new Round(0, 5, false), StartOptions.withBusinessKey("order-5")))
                .as("the original input, as a caller retrying its first start sends it").isEqualTo(WorkflowType.of(NAME.toString(), 1));
        assertThatThrownBy(() -> workflows.start(PollFlow.class, id, new Round(2, 5, false)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("generation 5");
        assertThat(headGeneration(id)).isEqualTo(5);
        assertThat(history(id, 5)).hasSize(size);
        assertThat(history(id, 0).getLast()).isInstanceOf(HistoryEvent.WorkflowContinuedAsNew.class);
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
    void a_second_signal_sent_while_a_generation_waits_for_one_is_carried_over_to_the_next_generation() {
        startWorkflows(registry());
        var id = WorkflowId.of("poll-buffered-signal");
        workflows.start(PollFlow.class, id, new Round(0, 1, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);

        // one unit of work: both signals are in generation 0 before its poll can run
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.signal(PollFlow.class, id, new Go("first"));
            workflows.signal(PollFlow.class, id, new Go("second"));
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(workflows.status(NAME, id).orElseThrow().generation()).isEqualTo(1);
        assertThat(headGeneration(id)).isEqualTo(1);
        assertThat(history(id, 0)).filteredOn(HistoryEvent.SignalReceived.class::isInstance).hasSize(2);
        var continuedAt = history(id, 0).getLast().at();
        assertThat(history(id, 1)).startsWith(new HistoryEvent.WorkflowStarted(WorkflowType.of(NAME.toString(), 1), new Round(1, 1, true), continuedAt, null),
                                              new HistoryEvent.SignalReceived(new Go("second"), continuedAt));
        assertThat(history(id, 1).getLast()).isInstanceOf(HistoryEvent.WorkflowCompleted.class);
        await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_carried_signal_keeps_its_id_and_redeliveries_of_both_signals_are_ignored_after_the_continue() {
        startWorkflows(registry());
        var id = WorkflowId.of("poll-carried-signal-id");
        workflows.start(PollFlow.class, id, new Round(0, 1, true));
        // equal payloads: only the ids tell the two signals apart
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.signal(PollFlow.class, id, new Go("go"), "event-1");
            workflows.signal(PollFlow.class, id, new Go("go"), "event-2");
        });
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        workflows.signal(PollFlow.class, id, new Go("go"), "event-1");
        workflows.signal(PollFlow.class, id, new Go("go"), "event-2");

        var newest = history(id, 1);
        assertThat(((HistoryEvent.WorkflowStarted) newest.getFirst()).previousSignalIds()).containsExactly("event-1", "event-2");
        assertThat(newest.get(1)).isEqualTo(new HistoryEvent.SignalReceived(new Go("go"), newest.getFirst().at(), "event-2"));
        assertThat(newest.subList(newest.size() - 2, newest.size())).allMatch(HistoryEvent.FactIgnored.class::isInstance);
        assertThatThrownBy(() -> workflows.signal(PollFlow.class, id, new Go("go"), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> workflows.signal(PollFlow.class, id, new Go("go"), " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> workflows.signal(PollFlow.class, id, new Go("go"), "e".repeat(257))).isInstanceOf(IllegalArgumentException.class)
                                                                                                   .hasMessageContaining("at most 256 characters");
        assertThat(history(id, 1)).as("a refused id records nothing").isEqualTo(newest);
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

    /**
     * G105: a late answer of generation 0 (a webhook delivered twice) arrives after the continue. Generation 1 has
     * scheduled step 'poll' again at attempt 1, yet the late answer is recorded as ignored in generation 0's history,
     * and generation 1 takes only its own token's answer.
     */
    @Test
    void a_late_async_completion_of_an_older_generation_is_ignored_and_the_new_generations_own_is_applied() throws Exception {
        TOKENS.clear();
        startWorkflows(registry());
        var id = WorkflowId.of("async-poll-" + UUID.randomUUID());
        workflows.start(AsyncPollFlow.class, id, new Round(0, 1, false));

        var token0 = TOKENS.poll(30, TimeUnit.SECONDS);
        assertThat(token0).isEqualTo(new ActivityToken(ASYNC_NAME, id, 0, StepId.of("poll"), 1));
        workflows.completeActivity(ActivityToken.parse(token0.toString()), "generation 0");
        var token1 = TOKENS.poll(30, TimeUnit.SECONDS);
        assertThat(token1).isEqualTo(new ActivityToken(ASYNC_NAME, id, 1, StepId.of("poll"), 1));
        assertThat(IDEMPOTENCY_KEYS).contains("AsyncPollFlow:" + id + ":poll", "AsyncPollFlow:" + id + "~1:poll");
        var closed = history(ASYNC_NAME, id, 0).size();
        var open = history(ASYNC_NAME, id, 1).size();

        workflows.completeActivity(ActivityToken.parse(token0.toString()), "late");
        assertThat(history(ASYNC_NAME, id, 0)).hasSize(closed + 1).last()
                                              .isInstanceOfSatisfying(HistoryEvent.FactIgnored.class, f -> assertThat(f.reason()).contains("generation 0 continued as new"));
        for (int i = 0; i < 5; i++) {
            workflows.completeActivity(ActivityToken.parse(token0.toString()), "late again " + i);
        }
        assertThat(history(ASYNC_NAME, id, 0)).as("one ignored answer per step and attempt").hasSize(closed + 1);
        assertThat(history(ASYNC_NAME, id, 1)).hasSize(open).noneMatch(HistoryEvent.ActivityCompleted.class::isInstance);
        assertThat(workflows.status(ASYNC_NAME, id).orElseThrow().status()).isNotEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThatThrownBy(() -> workflows.completeActivity(new ActivityToken(ASYNC_NAME, id, 2, StepId.of("poll"), 1), "from the future"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("generation 2");

        workflows.completeActivity(ActivityToken.parse(token1.toString()), "generation 1");
        var status = workflows.status(ASYNC_NAME, id).orElseThrow();
        assertThat(status.status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThat(status.generation()).isEqualTo(1);
        assertThat(((HistoryEvent.WorkflowCompleted) history(ASYNC_NAME, id, 1).getLast()).result()).isEqualTo("polled generation 1");
        assertThat(deadLetters(ASYNC_NAME)).isZero();
    }

    /** G154: what a late answer does to an instance whose rows were purged */
    @Test
    void a_late_async_completion_brings_a_purged_row_back_and_only_the_current_generations_is_purged_again() throws Exception {
        TOKENS.clear();
        startWorkflows(registry());
        var id = WorkflowId.of("async-purged-" + UUID.randomUUID());
        workflows.start(AsyncPollFlow.class, id, new Round(0, 1, false));
        var token0 = TOKENS.poll(30, TimeUnit.SECONDS);
        workflows.completeActivity(token0, "generation 0");
        var token1 = TOKENS.poll(30, TimeUnit.SECONDS);
        workflows.completeActivity(token1, "generation 1");
        awaitCompletedRow(id, 1);
        assertThat(workflows.purgeStopped(ASYNC_NAME, Duration.ZERO, 10)).isEqualTo(1);

        workflows.completeActivity(token1, "late");
        awaitCompletedRow(id, 1);
        assertThat(workflows.purgeStopped(ASYNC_NAME, Duration.ZERO, 10)).isEqualTo(1);

        workflows.completeActivity(token0, "later still");
        awaitCompletedRow(id, 0);
        assertThat(workflows.purgeStopped(ASYNC_NAME, Duration.ZERO, 10)).isZero();
    }

    private void awaitCompletedRow(WorkflowId id, int generation) {
        await().atMost(Duration.ofSeconds(20))
               .until(() -> workflows.queries().find(ASYNC_NAME, id)
                                     .filter(row -> row.generation() == generation && row.status() == WorkflowInstanceStatus.COMPLETED).isPresent());
    }
}
