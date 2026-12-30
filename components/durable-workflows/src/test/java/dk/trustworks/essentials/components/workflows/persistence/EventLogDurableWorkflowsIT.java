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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.persistence.TestFlow.NAME;
import static org.assertj.core.api.Assertions.*;

/**
 * Start, signal, cancel, terminate, status, retries and causation of the persistent engine.
 */
class EventLogDurableWorkflowsIT extends AbstractWorkflowIT {

    private static WorkflowId newId() {
        return WorkflowId.of("wf-" + UUID.randomUUID());
    }

    @Test
    void runs_both_steps_and_completes() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        assertThat(workflows.start(TestFlow.class, id, TestFlow.Input.steps(id.toString()))).isEqualTo(new TestFlow().type());

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(effects(id)).containsExactly("a", "b");
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("done");
        var status = workflows.status(TestFlow.class, id).orElseThrow();
        assertThat(status.type()).isEqualTo(new TestFlow().type());
        assertThat(status.generation()).isZero();
        assertThat(status.startedAt()).isNotNull();
        assertThat(status.updatedAt()).isAfterOrEqualTo(status.startedAt());
        assertThat(workflows.status(NAME, newId())).isEmpty();
    }

    @Test
    void a_per_type_parallel_consumers_override_reaches_that_types_queue_and_an_unregistered_type_is_refused() {
        var consumed = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
        var real = durableQueues;
        var recording = (dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues.class}, (proxy, method, args) -> {
                    if (method.getName().equals("consumeFromQueue") && args.length == 1 &&
                        args[0] instanceof dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue operation) {
                        consumed.put(operation.queueName.toString(), operation.getParallelConsumers());
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var registry = TestFlow.registry().register(new ExternalFlow()).registerActivity(new ExternalFlow.ExternalActivity());
        var workflows = startWorkflows(registry, b -> b.setDurableQueues(recording).setParallelConsumers(3).setParallelConsumers(ExternalFlow.NAME, 7));
        assertThat(consumed).containsEntry(EventLogDurableWorkflows.queueName(ExternalFlow.NAME).toString(), 7)
                            .containsEntry(EventLogDurableWorkflows.queueName(NAME).toString(), 3);
        assertThat(workflows.parallelConsumersFor(ExternalFlow.NAME)).isEqualTo(7);
        workflows.stop();

        var refused = EventLogDurableWorkflows.builder()
                                              .setRegistry(TestFlow.registry())
                                              .setEventStore(eventStore)
                                              .setDurableQueues(durableQueues)
                                              .setParallelConsumers(WorkflowName.of("NotRegistered"), 2)
                                              .setShutdownGracePeriod(Duration.ofSeconds(1))
                                              .build();
        assertThatThrownBy(refused::start).isInstanceOf(IllegalArgumentException.class)
                                          .hasMessageContaining("NotRegistered")
                                          .hasMessageContaining(NAME.toString());
    }

    @Test
    void start_is_idempotent_by_id_and_input() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        var input = new TestFlow.Input(id.toString(), 0, 3, false, true, null);
        workflows.start(TestFlow.class, id, input);
        assertThat(workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, true, null))).isEqualTo(new TestFlow().type());
        assertThat(history(NAME, id)).hasSize(1);

        var other = new TestFlow.Input(id.toString(), 1, 3, false, true, null);
        assertThatThrownBy(() -> workflows.start(TestFlow.class, id, other))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already started with a different input")
                .hasMessageContaining(TestFlow.Input.class.getName())
                .hasMessageNotContaining(input.toString())
                .hasMessageNotContaining(other.toString());
        assertThat(history(NAME, id)).hasSize(1);
    }

    @Test
    void start_commits_or_rolls_back_with_the_callers_unit_of_work() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.start(TestFlow.class, id, TestFlow.Input.steps(id.toString()));
            throw new RuntimeException("the caller's command failed");
        })).hasRootCauseMessage("the caller's command failed");

        assertThat(workflows.status(NAME, id)).isEmpty();
        assertThat(history(NAME, id)).isEmpty();
        assertThat(queued(NAME)).isZero();
        assertThat(effects(id)).isEmpty();
    }

    @Test
    void a_signal_moves_a_waiting_instance_and_is_refused_for_an_unknown_or_stopped_one() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, true, null));
        assertThatThrownBy(() -> workflows.signal(NAME, newId(), new TestFlow.Go("x"))).isInstanceOf(IllegalStateException.class).hasMessageContaining("does not exist");

        workflows.signal(TestFlow.class, id, new TestFlow.Go("test"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(history(NAME, id)).filteredOn(e -> e instanceof HistoryEvent.SignalReceived).singleElement()
                                     .isEqualTo(new HistoryEvent.SignalReceived(new TestFlow.Go("test"), history(NAME, id).get(1).at()));
        assertThatThrownBy(() -> workflows.signal(NAME, id, new TestFlow.Go("late"))).isInstanceOf(IllegalStateException.class).hasMessageContaining("COMPLETED");
    }

    @Test
    void a_signal_redelivered_with_its_id_is_recorded_as_ignored_and_not_refused_after_the_instance_completed() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, true, null));
        workflows.signal(TestFlow.class, id, new TestFlow.Go("test"), "event-1");
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        workflows.signal(NAME, id, new TestFlow.Go("test"), "event-1");

        assertThat(history(NAME, id)).last().isInstanceOfSatisfying(HistoryEvent.FactIgnored.class, ignored -> assertThat(ignored.reason()).contains("event-1"));
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.COMPLETED);
        assertThatThrownBy(() -> workflows.signal(NAME, id, new TestFlow.Go("test"), "event-2")).isInstanceOf(IllegalStateException.class)
                                                                                               .hasMessageContaining("COMPLETED");
    }

    @Test
    void cancel_fails_the_instance_through_its_definition() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, true, null));
        workflows.cancel(TestFlow.class, id, "customer cancelled");
        var view = HistoryView.of(history(NAME, id));
        assertThat(view.status()).isEqualTo(WorkflowInstanceStatus.FAILED);
        assertThat(view.stopReason()).contains("cancelled: customer cancelled");
    }

    @Test
    void terminate_stops_at_once_and_a_due_timer_is_ignored() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, false, Duration.ofSeconds(1)));
        workflows.terminate(NAME, id, "operator");

        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.TERMINATED);
        assertThat(HistoryView.of(history(NAME, id)).pendingTimers()).isEmpty();
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(history(NAME, id)).hasSize(3).last().isInstanceOf(WorkflowTerminated.class);
        assertThat(deadLetters(NAME)).isZero();
        assertThatThrownBy(() -> workflows.terminate(NAME, id, "again")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_timer_fires_after_its_delay() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, false, Duration.ofMillis(500)));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        var view = HistoryView.of(history(NAME, id));
        assertThat(view.result()).contains("timer");
        var started = (TimerStarted) history(NAME, id).get(1);
        var fired = history(NAME, id).get(2);
        assertThat(fired).isInstanceOf(HistoryEvent.TimerFired.class);
        assertThat(fired.at()).isAfterOrEqualTo(started.dueAt());
    }

    @Test
    void a_failed_attempt_rolls_its_write_back_and_is_retried_with_backoff() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 2, 5, false, false, null));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        var history = history(NAME, id);
        assertThat(history).filteredOn(e -> e instanceof ActivityAttemptFailed).extracting(e -> ((ActivityAttemptFailed) e).attempt()).containsExactly(1, 2);
        assertThat(effects(id)).containsExactly("a", "b");
        String detail = jdbi.withHandle(h -> h.createQuery("SELECT detail FROM effects WHERE workflow_id = :id AND step = 'a'").bind("id", id.toString())
                                              .mapTo(String.class).one());
        assertThat(detail).isEqualTo("attempt 3");
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void the_last_failed_attempt_fails_the_step_and_a_non_retryable_failure_stops_at_once() {
        var workflows = startWorkflows(TestFlow.registry());
        var exhausted = newId();
        workflows.start(TestFlow.class, exhausted, new TestFlow.Input(exhausted.toString(), 9, 2, false, false, null));
        var nonRetryable = newId();
        workflows.start(TestFlow.class, nonRetryable, new TestFlow.Input(nonRetryable.toString(), 9, 5, true, false, null));

        awaitStatus(NAME, exhausted, WorkflowInstanceStatus.FAILED);
        awaitStatus(NAME, nonRetryable, WorkflowInstanceStatus.FAILED);
        assertThat(history(NAME, exhausted)).filteredOn(e -> e instanceof ActivityAttemptFailed).hasSize(1);
        assertThat(history(NAME, nonRetryable)).filteredOn(e -> e instanceof ActivityAttemptFailed).isEmpty();
        assertThat(history(NAME, exhausted)).filteredOn(e -> e instanceof HistoryEvent.ActivityFailed).singleElement()
                                            .satisfies(e -> assertThat(((HistoryEvent.ActivityFailed) e).failure().exceptionType()).isEqualTo(IllegalStateException.class.getName()));
        assertThat(effects(exhausted)).isEmpty();
        assertThat(effects(nonRetryable)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void causation_context_is_bound_to_the_entry_that_caused_a_queued_transition() {
        var workflows = startWorkflows(TestFlow.registry());
        var id = newId();
        workflows.start(TestFlow.class, id, TestFlow.Input.steps(id.toString()));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        var events = persistedEvents(NAME, id);
        var scheduledA = events.stream().filter(e -> HistoryEventSerializer.deserialize(e.event()) instanceof ActivityScheduled s && s.step().is("a")).findFirst().orElseThrow();
        var completedA = events.stream().filter(e -> HistoryEventSerializer.deserialize(e.event()) instanceof HistoryEvent.ActivityCompleted c && c.step().is("a")).findFirst().orElseThrow();
        assertThat(completedA.causedByEventId()).contains(scheduledA.eventId());
    }

    @Test
    void the_aggregate_type_name_is_validated() {
        assertThat(EventLogHistoryStore.aggregateType(NAME).toString()).isEqualTo("wf_TestFlow");
        assertThatThrownBy(() -> EventLogHistoryStore.aggregateType(WorkflowName.of("x; DROP TABLE y")))
                .isInstanceOf(dk.trustworks.essentials.components.foundation.postgresql.InvalidTableOrColumnNameException.class);
    }
}
