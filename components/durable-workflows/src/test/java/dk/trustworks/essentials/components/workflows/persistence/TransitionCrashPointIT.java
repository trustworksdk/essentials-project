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

import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.AcknowledgeMessageAsHandled;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.shared.interceptor.InterceptorChain;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static dk.trustworks.essentials.components.workflows.persistence.TestFlow.NAME;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * The decisive test of phase 3: a transition killed between any two of its statements leaves the history, the queue
 * and a transactional activity's write all committed or none of them. A kill is an exception thrown from a
 * {@link TransitionSeams} point (or from the queue acknowledgement, the last statement before the commit), which is what
 * a crash amounts to for one database transaction: it never commits.
 * <p>
 * Queue-driven: the {@code RunActivity} of step {@code a} is killed once; until the queue redelivers it nothing of it
 * is visible (no {@code a} row, no {@code ActivityCompleted}, no {@code RunActivity} for {@code b}, the message still
 * queued). After the redelivery the instance completes with each step's write, history entry and message exactly once.
 * <p>
 * Inline: a signal killed in the caller's unit of work leaves nothing behind, even when the caller catches the
 * exception and commits its own work.
 */
class TransitionCrashPointIT extends AbstractWorkflowIT {
    /** The redelivery delay is the window in which the test looks at the killed transition's leftovers */
    static final Duration REDELIVERY = Duration.ofSeconds(2);

    enum KillPoint {
        HEAD_LOCKED, HISTORY_LOADED, ACTIVITY_EXECUTED, HISTORY_APPENDED, MESSAGES_ENQUEUED, ACKNOWLEDGED
    }

    static final class Killed extends RuntimeException {
        Killed(Object point) {
            super("killed at " + point);
        }
    }

    @ParameterizedTest
    @EnumSource(KillPoint.class)
    void a_queued_transition_killed_at_any_point_commits_nothing_and_is_redelivered(KillPoint point) {
        var testThread = Thread.currentThread();
        var armed = new AtomicBoolean(true);
        var killed = new CountDownLatch(1);
        Runnable killOnce = () -> {
            if (Thread.currentThread() != testThread && armed.compareAndSet(true, false)) {
                killed.countDown();
                throw new Killed(point);
            }
        };
        if (point == KillPoint.ACKNOWLEDGED) {
            durableQueues.addInterceptor(new DurableQueuesInterceptor() {
                @Override
                public void setDurableQueues(DurableQueues durableQueues) {
                }

                @Override
                public boolean intercept(AcknowledgeMessageAsHandled operation, InterceptorChain<AcknowledgeMessageAsHandled, Boolean, DurableQueuesInterceptor> chain) {
                    killOnce.run();
                    return chain.proceed();
                }
            });
        }
        var workflows = startWorkflows(TestFlow.registry(), b -> b.setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(REDELIVERY, 5)));
        if (point != KillPoint.ACKNOWLEDGED) {
            var seamPoint = TransitionSeams.Point.valueOf(point.name());
            workflows.seams(reached -> {
                if (reached == seamPoint) {
                    killOnce.run();
                }
            });
        }
        var id = WorkflowId.of("crash-" + point + "-" + UUID.randomUUID());
        workflows.start(TestFlow.class, id, TestFlow.Input.steps(id.toString()));

        await().atMost(Duration.ofSeconds(10)).until(() -> killed.getCount() == 0);
        await().atMost(Duration.ofSeconds(10)).until(() -> queuedMessages().stream().anyMatch(m -> m.getRedeliveryAttempts() >= 1 && !m.isBeingDelivered()));
        // the killed RunActivity(a): none of its effects is visible, and it is still queued
        assertThat(effects(id)).isEmpty();
        assertThat(history(NAME, id)).hasSize(2).last().isInstanceOf(HistoryEvent.ActivityScheduled.class);
        assertThat(queuedMessages()).singleElement().satisfies(m -> assertThat(m.getPayload()).isEqualTo(new RunActivity(id, 0, StepId.of("a"), 1)));

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(effects(id)).containsExactly("a", "b");
        var history = history(NAME, id);
        assertThat(history).filteredOn(e -> e instanceof HistoryEvent.ActivityCompleted).hasSize(2);
        assertThat(history).filteredOn(e -> e instanceof HistoryEvent.ActivityScheduled).hasSize(2);
        assertThat(history).hasSize(6);
        await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD_LOCKED", "HISTORY_LOADED", "HISTORY_APPENDED", "MESSAGES_ENQUEUED"})
    void an_inline_transition_killed_at_any_point_leaves_nothing_even_when_the_caller_commits(String point) {
        var workflows = startWorkflows(TestFlow.registry());
        var id = WorkflowId.of("inline-" + point + "-" + UUID.randomUUID());
        workflows.start(TestFlow.class, id, new TestFlow.Input(id.toString(), 0, 3, false, true, null));
        var seamPoint = TransitionSeams.Point.valueOf(point);
        workflows.seams(reached -> {
            if (reached == seamPoint) {
                throw new Killed(point);
            }
        });

        // the caller's own unit of work rolls back
        assertThatThrownBy(() -> unitOfWorkFactory.usingUnitOfWork(uow -> workflows.signal(NAME, id, new TestFlow.Go("caller"))))
                .hasRootCauseInstanceOf(Killed.class);
        assertThat(history(NAME, id)).hasSize(1);
        assertThat(queued(NAME)).isZero();

        // the caller catches the failure and commits its own write: the transition's savepoint already undid it
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            assertThatThrownBy(() -> workflows.signal(NAME, id, new TestFlow.Go("caller"))).isInstanceOf(Killed.class);
            uow.handle().execute("INSERT INTO effects (workflow_id, step, detail) VALUES (?, 'caller', 'committed')", id.toString());
        });
        assertThat(effects(id)).containsExactly("caller");
        assertThat(history(NAME, id)).hasSize(1);
        assertThat(queued(NAME)).isZero();

        workflows.seams(TransitionSeams.NONE);
        workflows.signal(NAME, id, new TestFlow.Go("caller"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(effects(id)).containsExactly("a", "b", "caller");
    }

    private List<QueuedMessage> queuedMessages() {
        return durableQueues.getQueuedMessages(EventLogDurableWorkflows.queueName(NAME), DurableQueues.QueueingSortOrder.ASC, 0, 20);
    }
}
