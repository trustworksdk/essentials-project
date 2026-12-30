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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.bus.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.dsl.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A transactional activity that throws is rolled back to its savepoint, so an event it appended is not in the database.
 * The event bus must then not publish that event: neither at {@code BeforeCommit} nor at {@code AfterCommit} of the
 * transition, which itself commits (it records the failed attempt). The same holds for what a repository would append
 * at commit for the failed activity, and for a transition that is rolled back to its own savepoint and tried again.
 */
class TransactionalActivityRollbackIT extends AbstractWorkflowIT {
    static final WorkflowName  NAME   = WorkflowName.of("AppendingFlow");
    static final AggregateType LEDGER = AggregateType.of("Ledger");
    static final WorkflowName  NESTED = WorkflowName.of("NestedFlow");

    static volatile EventStore EVENT_STORE;
    static final AtomicInteger EXECUTIONS = new AtomicInteger();

    /** How the activity writes: {@link #DIRECT} appends at once, {@link #AT_COMMIT} as a repository does */
    public enum Write {DIRECT, AT_COMMIT}

    public record Input(Write write, boolean fail) {
    }

    public record Book(Write write, boolean fail) {
    }

    public record Booked(String workflowId) {
    }

    /** One step, tried once */
    public static final class AppendingFlow extends StepWorkflow<Input, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(NAME.toString(), 1);
        }

        @Override
        protected String run(Input input, StepContext ctx) {
            var once = new RetrySchedule(Duration.ofMillis(10), 1.0, Duration.ofMillis(10), 1, Set.of());
            return ctx.step("book", new Book(input.write(), input.fail()), String.class, ActivityOptions.defaults().withRetry(once));
        }
    }

    /**
     * Appends at {@code beforeCommit} what was registered with the unit of work, the way an aggregate repository
     * appends the uncommitted changes of the aggregates loaded or saved in it
     */
    static final class AppendAtCommit implements UnitOfWorkLifecycleCallback<String> {
        private final Set<String> appended = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override
        public BeforeCommitProcessingStatus beforeCommit(UnitOfWork unitOfWork, List<String> workflowIds) {
            // commit() calls again until a round reports COMPLETED: append once per workflow
            var pending = workflowIds.stream().filter(appended::add).toList();
            pending.forEach(id -> EVENT_STORE.appendToStream(LEDGER, id, new Booked(id)));
            return pending.isEmpty() ? BeforeCommitProcessingStatus.COMPLETED : BeforeCommitProcessingStatus.REQUIRED;
        }

        @Override
        public void afterCommit(UnitOfWork unitOfWork, List<String> workflowIds) {
        }

        @Override
        public void beforeRollback(UnitOfWork unitOfWork, List<String> workflowIds, Throwable causeOfTheRollback) {
        }

        @Override
        public void afterRollback(UnitOfWork unitOfWork, List<String> workflowIds, Throwable causeOfTheRollback) {
        }
    }

    static final AppendAtCommit APPEND_AT_COMMIT = new AppendAtCommit();

    /** Writes a {@link Booked} event to the workflow's ledger stream, then throws when asked to */
    @WorkflowActivity(value = "Appending.Book", transactional = true)
    public static final class BookActivity implements Activity<Book, String> {
        @Override
        public String execute(Book request, ActivityContext ctx) {
            var id = ctx.workflowId().toString();
            EXECUTIONS.incrementAndGet();
            if (request.write() == Write.DIRECT) {
                EVENT_STORE.appendToStream(LEDGER, id, new Booked(id));
            } else {
                current().registerLifecycleCallbackForResource(id, APPEND_AT_COMMIT);
            }
            if (request.fail()) {
                throw new IllegalStateException("failed after the append " + "x".repeat(20_000));
            }
            return "booked";
        }
    }

    /** How the first execution of {@link NestedActivity} ends once its nested unit of work has failed */
    public enum AfterNestedFailure {THROW, SWALLOW}

    public record Nested(AfterNestedFailure afterNestedFailure) {
    }

    /** One step, tried twice */
    public static final class NestedFlow extends StepWorkflow<Nested, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of(NESTED.toString(), 1);
        }

        @Override
        protected String run(Nested input, StepContext ctx) {
            var twice = new RetrySchedule(Duration.ofMillis(10), 1.0, Duration.ofMillis(10), 2, Set.of());
            return ctx.step("nested", input, String.class, ActivityOptions.defaults().withRetry(twice));
        }
    }

    /**
     * Its first execution writes, then fails in a nested {@code usingUnitOfWork}, as a command sent through the command
     * bus does: that marks the queue handler's unit of work, which it joined, rollback-only
     */
    @WorkflowActivity(value = "Nested.Run", transactional = true)
    public static final class NestedActivity implements Activity<Nested, String> {
        @Override
        public String execute(Nested request, ActivityContext ctx) {
            var execution = EXECUTIONS.incrementAndGet();
            writeEffect(ctx, "execution " + execution);
            if (execution == 1) {
                try {
                    CURRENT_FACTORY.usingUnitOfWork(() -> {
                        throw new IllegalArgumentException("the nested call failed");
                    });
                } catch (UnitOfWorkException e) {
                    if (request.afterNestedFailure() == AfterNestedFailure.THROW) {
                        throw e;
                    }
                }
            }
            return "done";
        }
    }

    /** The ledger events the bus published, per commit stage */
    private final List<String> published = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startEngine() {
        EVENT_STORE = eventStore;
        EXECUTIONS.set(0);
        eventStore.addAggregateEventStreamConfiguration(LEDGER, String.class);
        eventStore.localEventBus().addSyncSubscriber(event -> {
            if (event instanceof PersistedEvents persisted) {
                persisted.events.stream()
                                .filter(e -> e.aggregateType().equals(LEDGER))
                                .forEach(e -> published.add(persisted.commitStage + " " + e.aggregateId()));
            }
        });
        startWorkflows(new WorkflowRegistry().register(new AppendingFlow()).registerActivity(new BookActivity())
                                             .register(new NestedFlow()).registerActivity(new NestedActivity()));
    }

    private WorkflowId startNested(AfterNestedFailure afterNestedFailure) {
        var id = WorkflowId.of("nested-" + UUID.randomUUID());
        workflows.start(NestedFlow.class, id, new Nested(afterNestedFailure));
        return id;
    }

    private WorkflowId start(Write write, boolean fail) {
        var id = WorkflowId.of("ledger-" + UUID.randomUUID());
        workflows.start(AppendingFlow.class, id, new Input(write, fail));
        return id;
    }

    private boolean ledgerStreamExists(WorkflowId id) {
        return unitOfWorkFactory.withUnitOfWork(uow -> eventStore.fetchStream(LEDGER, id.toString()).isPresent());
    }

    @Test
    void an_event_appended_by_an_activity_that_completes_is_published() {
        var id = start(Write.DIRECT, false);

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(ledgerStreamExists(id)).isTrue();
        assertThat(published).containsExactly(CommitStage.BeforeCommit + " " + id, CommitStage.AfterCommit + " " + id);
    }

    @Test
    void an_event_appended_by_an_activity_that_fails_is_rolled_back_and_never_published() {
        var id = start(Write.DIRECT, true);

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        assertThat(ledgerStreamExists(id)).as("the append rolled back with the activity's savepoint").isFalse();
        assertThat(published).as("events of a rolled back savepoint published by the event bus").isEmpty();
    }

    @Test
    void the_oversized_message_of_an_activity_that_fails_is_recorded_cut() {
        var id = start(Write.DIRECT, true);

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        assertThat(history(NAME, id)).filteredOn(HistoryEvent.ActivityFailed.class::isInstance).singleElement()
                                     .satisfies(e -> assertThat(((HistoryEvent.ActivityFailed) e).failure().message())
                                             .hasSize(TransitionLimits.MAX_FAILURE_MESSAGE_LENGTH)
                                             .startsWith("failed after the append x").endsWith("[cut from 20024 characters]"));
    }

    @Test
    void what_a_repository_would_append_at_commit_for_an_activity_that_fails_is_not_appended() {
        var id = start(Write.AT_COMMIT, true);

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        assertThat(ledgerStreamExists(id)).as("the failed activity's change appended at commit").isFalse();
        assertThat(published).as("events of a failed activity published by the event bus").isEmpty();
    }

    @Test
    void an_activity_that_fails_through_a_nested_unit_of_work_records_a_failed_attempt_and_is_retried() {
        var id = startNested(AfterNestedFailure.THROW);

        awaitStatus(NESTED, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(EXECUTIONS).hasValue(2);
        assertThat(history(NESTED, id)).as("the failed attempt committed").filteredOn(HistoryEvent.ActivityAttemptFailed.class::isInstance).hasSize(1);
        assertThat(effects(id)).as("the failed attempt's write rolled back, the retry's committed").containsExactly("nested");
    }

    @Test
    void a_message_whose_activity_swallowed_a_nested_failure_is_redelivered_instead_of_lost() {
        var id = startNested(AfterNestedFailure.SWALLOW);

        awaitStatus(NESTED, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(EXECUTIONS).hasValue(2);
        assertThat(history(NESTED, id)).as("the attempt was rolled back whole, not failed").noneMatch(HistoryEvent.ActivityAttemptFailed.class::isInstance);
        assertThat(effects(id)).as("the lost delivery's write rolled back, the redelivery's committed").containsExactly("nested");
        assertThat(deadLetters(NESTED)).isZero();
    }

    @Test
    void an_event_appended_in_a_transition_that_is_rolled_back_and_tried_again_is_published_once() {
        var lost = new AtomicInteger();
        workflows.seams(reached -> {
            // as if the history append that follows had lost its optimistic check: the transition rolls back and retries
            if (reached == TransitionSeams.Point.ACTIVITY_EXECUTED && lost.getAndIncrement() == 0) {
                throw new ConcurrentHistoryAppendException("lost, for the test");
            }
        });
        var id = start(Write.DIRECT, false);

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(EXECUTIONS).as("the activity ran in the lost try and in the retry").hasValue(2);
        assertThat(ledgerStreamExists(id)).isTrue();
        assertThat(published).containsExactly(CommitStage.BeforeCommit + " " + id, CommitStage.AfterCommit + " " + id);
    }
}
