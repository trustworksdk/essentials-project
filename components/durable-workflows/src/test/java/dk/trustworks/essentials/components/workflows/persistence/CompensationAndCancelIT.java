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
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;

import static dk.trustworks.essentials.components.workflows.persistence.PhaseFiveFlow.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase 5 on PostgreSQL: compensation after {@code failAndCompensate} and after an exhausted step (G10), and cancel
 * with compensation (G46, G47); compensations run one at a time (G53).
 */
class CompensationAndCancelIT extends AbstractWorkflowIT {
    private final List<String> keys = new ArrayList<>();

    @BeforeEach
    void startEngine() {
        startWorkflows(PhaseFiveFlow.registry());
    }

    @AfterEach
    void releaseLatches() {
        keys.forEach(key -> RELEASE.computeIfAbsent(key, k -> new CountDownLatch(1)).countDown());
    }

    private WorkflowId start(String scenario) {
        var key = scenario + "-" + UUID.randomUUID();
        keys.add(key);
        var id = WorkflowId.of(key);
        workflows.start(PhaseFiveFlow.class, id, new Input(key, scenario));
        return id;
    }

    /** The steps in the order their {@code ActivityCompleted} was recorded */
    private List<String> completedSteps(WorkflowId id) {
        return history(NAME, id).stream().filter(ActivityCompleted.class::isInstance).map(e -> ((ActivityCompleted) e).step().toString()).toList();
    }

    /** The steps in the order their {@code ActivityScheduled} was recorded */
    private List<String> scheduledSteps(WorkflowId id) {
        return history(NAME, id).stream().filter(ActivityScheduled.class::isInstance).map(e -> ((ActivityScheduled) e).step().toString()).toList();
    }

    private String stopReason(WorkflowId id) {
        return HistoryView.of(history(NAME, id)).stopReason().orElse(null);
    }

    private static long count(List<HistoryEvent> history, Class<? extends HistoryEvent> type) {
        return history.stream().filter(type::isInstance).count();
    }

    @Test
    void fail_and_compensate_compensates_the_completed_steps_in_reverse_order_and_fails_with_the_reason() {
        var id = start("failAndCompensate");

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        // one at a time, in reverse completion order (G53): a#compensate is scheduled only once b#compensate completed
        assertThat(scheduledSteps(id)).containsExactly("a", "b", "b#compensate", "a#compensate");
        assertThat(completedSteps(id)).containsExactly("a", "b", "b#compensate", "a#compensate");
        assertThat(effects(id)).containsExactlyInAnyOrder("a", "b", "a#compensate", "b#compensate");
        assertThat(stopReason(id)).isEqualTo("out of stock");
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void an_exhausted_step_compensates_the_earlier_steps_and_fails_naming_the_step() {
        var id = start("exhausted");

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        var history = history(NAME, id);
        // two attempts (RetrySchedule.maxAttempts 2), then the step failed
        assertThat(history).filteredOn(ActivityFailed.class::isInstance).singleElement()
                           .satisfies(e -> {
                               assertThat(((ActivityFailed) e).step().toString()).isEqualTo("pay");
                               assertThat(((ActivityFailed) e).failure().message()).isEqualTo("boom on attempt 2");
                           });
        assertThat(completedSteps(id)).containsExactly("a", "a#compensate");
        // the failed attempts' effect rows rolled back with their savepoints
        assertThat(effects(id)).containsExactlyInAnyOrder("a", "a#compensate");
        assertThat(stopReason(id)).contains("pay").contains("boom on attempt 2");
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_cancel_with_a_step_running_compensates_at_once_and_fails_only_after_the_running_step_completes_and_is_compensated() throws Exception {
        var id = start("cancelOpen");
        var key = id.toString();
        if (!RUNNING.computeIfAbsent(key, k -> new CountDownLatch(1)).await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
            throw new AssertionError("step 'wait' did not start");
        }

        workflows.cancel(NAME, id, "customer");

        awaitStatus(NAME, id, WorkflowInstanceStatus.CANCELLING);
        await().atMost(WAIT).until(() -> completedSteps(id).contains("a#compensate"));
        assertThat(history(NAME, id)).noneMatch(e -> e instanceof WorkflowFailed);
        assertThat(HistoryView.of(history(NAME, id)).isOpen(StepId.of("wait"))).isTrue();

        RELEASE.computeIfAbsent(key, k -> new CountDownLatch(1)).countDown();

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);
        assertThat(completedSteps(id)).containsExactly("a", "a#compensate", "wait", "wait#compensate");
        assertThat(completedSteps(id)).doesNotContain("after");
        assertThat(effects(id)).containsExactlyInAnyOrder("a", "a#compensate", "wait#compensate");
        assertThat(stopReason(id)).isEqualTo("cancelled: customer");
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_cancel_while_waiting_for_a_signal_with_nothing_to_compensate_fails_at_once() {
        var id = start("cancelWaiting");
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);

        workflows.cancel(NAME, id, "not needed");

        // the cancel's own transition records the Fail
        assertThat(workflows.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
        assertThat(stopReason(id)).isEqualTo("cancelled: not needed");
        assertThat(count(history(NAME, id), ActivityScheduled.class)).isZero();
        assertThat(effects(id)).isEmpty();
    }
}
