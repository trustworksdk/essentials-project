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

import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.activity.ActivityToken;
import dk.trustworks.essentials.components.workflows.api.DefaultDurableWorkflowsApi;
import dk.trustworks.essentials.components.workflows.engine.HistoryView;
import dk.trustworks.essentials.shared.security.EssentialsSecurityProvider;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static dk.trustworks.essentials.components.workflows.persistence.PhaseFiveFlow.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Phase 5 on PostgreSQL: the transition limits (G49). A breach in a caller's transition throws to the caller with
 * nothing recorded; a breach in a queued transition is dead-lettered on its first delivery; an oversized activity result
 * fails the step without a retry; an oversized asynchronous completion is thrown to the completer.
 * {@link WorkflowLimitsOnShardOwnedQueuesIT} runs the same tests on the shard-owned queues, which dead-letter the
 * breach on its first delivery too.
 */
class WorkflowLimitsIT extends AbstractWorkflowIT {

    private static WorkflowId newId(String scenario) {
        return WorkflowId.of(scenario + "-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private WorkflowId start(String scenario) {
        var id = newId(scenario);
        workflows.start(PhaseFiveFlow.class, id, new Input(id.toString(), scenario));
        return id;
    }

    private List<QueuedMessage> deadLetterMessages() {
        return durableQueues.getDeadLetterMessages(EventLogDurableWorkflows.queueName(NAME), DurableQueues.QueueingSortOrder.ASC, 0, 50);
    }

    @Test
    void a_start_scheduling_more_than_max_scheduled_per_transition_throws_and_records_nothing() {
        startWorkflows(PhaseFiveFlow.registry(), b -> b.setMaxScheduledPerTransition(2));
        var id = newId("fanOutOnStart");

        assertThatThrownBy(() -> workflows.start(PhaseFiveFlow.class, id, new Input(id.toString(), "fanOutOnStart")))
                .isInstanceOfSatisfying(WorkflowLimitExceededException.class, e -> assertThat(e.limit()).isEqualTo("maxScheduledPerTransition"));

        assertThat(history(NAME, id)).isEmpty();
        assertThat(workflows.status(NAME, id)).isEmpty();
        assertThat(queued(NAME)).isZero();
    }

    @Test
    void a_queued_transition_scheduling_more_than_max_scheduled_per_transition_is_dead_lettered() {
        startWorkflows(PhaseFiveFlow.registry(), b -> b.setMaxScheduledPerTransition(2));
        var id = start("fanOutAfterStep");

        await().atMost(WAIT).until(() -> deadLetters(NAME) == 1);

        assertThat(deadLetterMessages()).singleElement().satisfies(m -> {
            assertRedeliveriesBeforeTheDeadLetter(m);
            assertThat(m.getLastDeliveryError()).contains(WorkflowLimitExceededException.class.getSimpleName()).contains("maxScheduledPerTransition");
        });
        var history = history(NAME, id);
        assertThat(history).filteredOn(ActivityScheduled.class::isInstance).hasSize(1);       // step a only
        assertThat(HistoryView.of(history).status()).isEqualTo(WorkflowInstanceStatus.RUNNING);
        // the breaching transition rolled back as a whole, step a's effect row with it
        assertThat(effects(id)).isEmpty();
        // the history shows nothing of it, so the admin API reports the instance's dead letters beside its status (G155)
        durableQueues.queueMessageAsDeadLetterMessage(EventLogDurableWorkflows.queueName(NAME), Message.of(new Resume(id, 1)), new IllegalStateException("another generation"));
        var api = new DefaultDurableWorkflowsApi(new EssentialsSecurityProvider.AllAccessSecurityProvider(), workflows, workflows.queries(), PhaseFiveFlow.registry());
        var detail = api.getInstance("admin", NAME, id, null, 100).orElseThrow();
        assertThat(detail.instance().status()).isEqualTo("RUNNING");
        assertThat(detail.deadLetters().count()).isEqualTo(1);
        assertThat(detail.deadLetters().lastErrorType()).isEqualTo(WorkflowLimitExceededException.class.getName());
        assertThat(detail.deadLetters().lastError()).contains("maxScheduledPerTransition");
        assertThat(detail.deadLetters().truncated()).isFalse();
        assertThat(workflows.deadLetters(NAME, WorkflowId.of("nobody"))).isEqualTo(new WorkflowDeadLetters(0, null, false));
    }

    /**
     * Both queue engines dead-letter an {@code IllegalArgumentException} on its first delivery (the built-in
     * permanent-error list)
     */
    protected void assertRedeliveriesBeforeTheDeadLetter(QueuedMessage deadLetter) {
        assertThat(deadLetter.getRedeliveryAttempts()).as("dead-lettered without a redelivery").isZero();
    }

    @Test
    void a_start_with_an_input_above_max_payload_bytes_throws_and_records_nothing() {
        startWorkflows(PhaseFiveFlow.registry(), b -> b.setMaxPayloadBytes(100));
        var id = newId("dryRun");

        assertThatThrownBy(() -> workflows.start(PhaseFiveFlow.class, id, new Input("k".repeat(200), "dryRun")))
                .isInstanceOfSatisfying(WorkflowLimitExceededException.class, e -> assertThat(e.limit()).isEqualTo("maxPayloadBytes"));

        assertThat(history(NAME, id)).isEmpty();
        assertThat(queued(NAME)).isZero();
    }

    @Test
    void a_transactional_activity_result_above_max_payload_bytes_fails_the_step_after_one_attempt_and_rolls_its_writes_back() {
        startWorkflows(PhaseFiveFlow.registry(), b -> b.setMaxPayloadBytes(100));
        var id = start("bigResult");

        awaitStatus(NAME, id, WorkflowInstanceStatus.FAILED);

        var history = history(NAME, id);
        assertThat(history).filteredOn(ActivityAttemptFailed.class::isInstance).isEmpty();
        assertThat(history).filteredOn(ActivityFailed.class::isInstance).singleElement().satisfies(e -> {
            var failed = (ActivityFailed) e;
            assertThat(failed.step().toString()).isEqualTo("big");
            assertThat(failed.failure().exceptionType()).isEqualTo(WorkflowLimitExceededException.class.getName());
        });
        assertThat(effects(id)).isEmpty();
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void an_asynchronous_completion_above_max_payload_bytes_is_thrown_to_the_caller_and_a_smaller_one_is_accepted() throws Exception {
        startWorkflows(PhaseFiveFlow.registry(), b -> b.setMaxPayloadBytes(100));
        var id = start("asyncCompletion");
        if (!BEGUN.computeIfAbsent(id.toString(), k -> new CountDownLatch(1)).await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
            throw new AssertionError("step 'later' did not begin");
        }
        var step = StepId.of("later");
        await().atMost(WAIT).until(() -> HistoryView.of(history(NAME, id)).started(step).isPresent());

        assertThatThrownBy(() -> workflows.completeActivity(new ActivityToken(NAME, id, 0, step, 1), "x".repeat(500)))
                .isInstanceOfSatisfying(WorkflowLimitExceededException.class, e -> assertThat(e.limit()).isEqualTo("maxPayloadBytes"));
        assertThat(HistoryView.of(history(NAME, id)).isOpen(step)).isTrue();

        workflows.completeActivity(new ActivityToken(NAME, id, 0, step, 1), "small");

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("small");
    }
}
