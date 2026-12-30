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

package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.boot.autoconfigure.workflows.WorkflowDefinitionRegistrar;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgrade;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.springframework.context.support.GenericApplicationContext;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * The phase 7 fault gate, second half (C2): E1 on two instances through a version change, an upgrade, a duplicate
 * upload and volume.
 * <ul>
 *     <li>a new version is deployed mid-run, one node at a time: the running instance stays on version 1, a new start
 *     gets version 2, a node that still registers only version 1 is refused at startup while a version 2 instance
 *     runs (and starts when allowed to), and a version 2 message that such a node takes waits for a version 2 node</li>
 *     <li>the rolling-deploy path forced: with the version 2 node down, the version 1-only node takes the version 2
 *     instance's messages, appends nothing and re-queues them to wait; the version 2 node completes the instance</li>
 *     <li>an instance waiting for approval (step 6) is upgraded to version 2 across two renamed step ids</li>
 *     <li>the same file is uploaded on both nodes at once: one workflow, nothing applied twice</li>
 *     <li>1 000 000 lines on a fixed pool with {@code maxConcurrent} 4: completes, and the peak active connections
 *     stay under the pool size on both nodes</li>
 * </ul>
 * Every test ends with {@link #assertImportedExactlyOnce(ReconciliationApp, WorkflowId...)}.
 */
class ReconciliationUpgradeGateIT extends AbstractTwoNodeReconciliationIT {
    /** More than {@link ReconciliationImport#MAX_BREAKS} breaks in a {@link #LINES}-line file, so the import waits for approval */
    static final double BREAK_RATIO      = 0.002;
    static final int    MILLION          = 1_000_000;
    static final int    MILLION_POOL     = 12;
    /**
     * How long node A still registers only version 1 after version 2 instances get transitions. A version 2 message
     * that A takes is acknowledged and queued again as an identical copy, delayed by the redelivery policy's schedule
     * ({@code RedeliveryPolicy.fixedBackoff(100 ms, 50)}): the wait is not a failed delivery, so it never uses up the
     * policy's redeliveries and never dead-letters, however long the overlap lasts (design G153). Before G153 each
     * hand-back was a failed delivery, and an overlap longer than the policy's budget dead-lettered the message.
     */
    static final Duration V1_ONLY_OVERLAP = Duration.ofSeconds(2);

    /** Version 2 and its upgrade registered next to version 1, as beans: a deployment shipping a new version */
    static final Consumer<GenericApplicationContext> WITH_V2 = context -> {
        context.registerBean("reconciliationImportV2", WorkflowDefinitionRegistrar.class,
                             () -> definitions -> definitions.register(new ReconciliationImportV2(PARSE_LEASE)));
        context.registerBean("reconciliationImportUpgradeToV2", WorkflowUpgrade.class, () -> ReconciliationImportV2.UPGRADE);
    };

    @Test
    void a_version_deployed_mid_run_keeps_the_running_instance_on_version_1_and_starts_new_ones_on_version_2() throws Exception {
        long started = System.nanoTime();
        var v1Id = nodes.getFirst().importFile(file(2026, 0.0));
        awaitStepCompleted(nodes.getFirst(), v1Id, "match");

        // roll node B onto versions 1 and 2 while the version 1 instance runs
        var nodeB = restart(1, POOL_SIZE, WITH_V2, e -> {});
        var v2Id = nodeB.importFile(file(2027, BREAK_RATIO));
        awaitInstanceView(nodeB, v2Id, 2);
        awaitWaitingForApproval(nodeB, v2Id);
        assertThat(nodeB.status(v2Id).orElseThrow().type()).isEqualTo(ReconciliationImportV2.VERSION_2);

        // the missing-version startup check: a node with only version 1 is refused while a version 2 instance runs...
        assertThatThrownBy(() -> node("recon-node-c")).isInstanceOf(IllegalStateException.class)
                                                      .hasMessageContaining("refuse to start")
                                                      .hasMessageContaining("ReconciliationImport version 2: 1 running instance");
        // ...and starts when it is allowed to; it then takes version 1 messages and leaves version 2 ones waiting for a version 2 node
        var nodeC = node("recon-node-c", POOL_SIZE, r -> {}, e -> e.setAllowMissingVersions(true));
        closeOutsideApplyCommits(nodeC);

        // approve on B, while A still registers only version 1 and takes some of the version 2 instance's messages
        nodeB.approve(v2Id, "ops");
        Thread.sleep(V1_ONLY_OVERLAP.toMillis());
        long rolled = System.nanoTime();
        restart(0, POOL_SIZE, WITH_V2, e -> {});

        awaitCompleted(nodeB, v1Id);
        awaitCompleted(nodeB, v2Id);
        long completed = System.nanoTime();
        assertThat(nodeB.status(v1Id).orElseThrow().type()).as("the running instance stays on version 1").isEqualTo(ReconciliationImportV2.VERSION_1);
        assertThat(nodeB.status(v2Id).orElseThrow().type()).isEqualTo(ReconciliationImportV2.VERSION_2);
        assertThat(history(nodeB, v1Id)).noneMatch(e -> e instanceof HistoryEvent.WorkflowUpgraded);
        assertThat(stepIds(nodeB, v2Id)).contains(ReconciliationImportV2.MATCH).doesNotContain("match");
        assertThat(stepIds(nodeB, v1Id)).contains("match").doesNotContain(ReconciliationImportV2.MATCH);
        awaitInstanceView(nodeB, v1Id, 1);
        var summary = assertImportedExactlyOnce(nodeB, v1Id, v2Id);
        System.out.printf("Upgrade gate [version mid-run]: node A rolled at %d ms, both completed at %d ms; %s%n",
                          millis(rolled - started), millis(completed - started), summary);
    }

    /**
     * The rolling-deploy path forced: while the version 2 node is down, the version 1-only node is the only consumer
     * of {@code wf:ReconciliationImport}, takes the version 2 instance's messages, appends nothing and re-queues each to wait
     * (G153); once the version 1-only node is stopped and the version 2 node is back, the instance completes.
     * <p>
     * No {@code DurableQueues} API pauses one consumer and resumes it ({@code DurableQueueConsumer.stop()} shuts its
     * worker pool down for good), so the version 2 node's consumer is "paused" by closing that node and "resumed" by
     * starting it again under the same name - the restart a rolling deploy does anyway. No test seam is needed.
     */
    @Test
    void a_version_1_only_node_hands_a_version_2_message_back_for_redelivery_and_the_version_2_node_completes_it() throws Exception {
        long started = System.nanoTime();
        var nodeA = nodes.getFirst();
        var nodeB = restart(1, POOL_SIZE, WITH_V2, e -> {});
        var v2Id  = nodeB.importFile(file(2028, BREAK_RATIO));
        awaitInstanceView(nodeB, v2Id, 2);
        awaitWaitingForApproval(nodeB, v2Id);

        // pause the version 2 node: approve (the transition and every one after it are version 2 messages), then close
        // B, so A - registering only version 1 - is the only consumer of the workflow queue
        nodeB.approve(v2Id, "ops");
        closeOutsideApplyCommits(nodeB);
        long paused = System.nanoTime();
        int historyAtPause = history(nodeA, v2Id).size();

        // A takes the version 2 messages: each one waits, re-queued as an identical copy whose metadata counts the waits
        // (G153). Hold the pause until one message has waited more often than the policy's 50 redeliveries allow, so a
        // wait is observed never to use them up: no failed delivery is recorded and nothing is dead-lettered.
        var waitingOnA = "FROM durable_queues WHERE queue_name = 'wf:ReconciliationImport' AND NOT is_dead_letter_message " +
                         "AND meta_data->>'workflowId' = '" + v2Id + "' AND meta_data->>'versionMissingWaits' IS NOT NULL";
        await().atMost(Duration.ofSeconds(60))
               .pollInterval(Duration.ofMillis(50))
               .until(() -> count(nodeA, "SELECT coalesce(max((meta_data->>'versionMissingWaits')::int), 0) " + waitingOnA), n -> n > 51);
        long mostWaits = count(nodeA, "SELECT coalesce(max((meta_data->>'versionMissingWaits')::int), 0) " + waitingOnA);
        assertThat(count(nodeA, "SELECT coalesce(max(redelivery_attempts), 0) " + waitingOnA)).as("redeliveries used up by waiting messages").isZero();
        assertThat(count(nodeA, "SELECT count(*) FROM durable_queues WHERE queue_name = 'wf:ReconciliationImport' AND is_dead_letter_message"))
                .as("dead letters of the workflow queue").isZero();
        assertThat(history(nodeA, v2Id)).as("history of the version 2 instance while only the version 1-only node consumes").hasSize(historyAtPause);

        // stop the version 1-only node, then resume the version 2 node: the rolling deploy's next step
        closeOutsideApplyCommits(nodeA);
        nodeB = node(nodeB.nodeName(), POOL_SIZE, WITH_V2, e -> {});
        nodes.set(1, nodeB);
        long resumed = System.nanoTime();

        awaitCompleted(nodeB, v2Id);
        assertThat(nodeB.status(v2Id).orElseThrow().type()).isEqualTo(ReconciliationImportV2.VERSION_2);
        assertThat(stepIds(nodeB, v2Id)).contains(ReconciliationImportV2.MATCH).doesNotContain("match");
        var summary = assertImportedExactlyOnce(nodeB, v2Id);
        System.out.printf("Upgrade gate [v1-only node takes v2 messages]: at most %d waits of one message on node A over %d ms, resumed on B at %d ms; %s%n",
                          mostWaits, millis(resumed - paused), millis(resumed - started), summary);
    }

    @Test
    void an_instance_waiting_for_approval_is_upgraded_to_version_2_across_renamed_steps() throws Exception {
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file(2026, BREAK_RATIO));
        awaitWaitingForApproval(nodes.getFirst(), id);

        // roll both nodes onto versions 1 and 2, then move the waiting instance onto version 2
        restart(0, POOL_SIZE, WITH_V2, e -> {});
        var nodeB = restart(1, POOL_SIZE, WITH_V2, e -> {});
        var upgradedTo = nodeB.workflows().upgrade(ReconciliationImportV2.VERSION_1.name(), id, 2);
        assertThat(upgradedTo).isEqualTo(ReconciliationImportV2.VERSION_2);
        long upgraded = System.nanoTime();

        nodes.getFirst().approve(id, "ops");
        awaitCompleted(nodeB, id);
        long completed = System.nanoTime();
        assertThat(nodeB.status(id).orElseThrow().type()).isEqualTo(ReconciliationImportV2.VERSION_2);
        assertThat(history(nodeB, id)).filteredOn(e -> e instanceof HistoryEvent.WorkflowUpgraded).hasSize(1)
                                      .first().satisfies(e -> {
                                          var u = (HistoryEvent.WorkflowUpgraded) e;
                                          assertThat(u.from()).isEqualTo(ReconciliationImportV2.VERSION_1);
                                          assertThat(u.to()).isEqualTo(ReconciliationImportV2.VERSION_2);
                                      });
        assertThat(history(nodeB, id)).noneMatch(e -> e instanceof HistoryEvent.WorkflowDiverged);
        awaitInstanceView(nodeB, id, 2);
        var summary = assertImportedExactlyOnce(nodeB, id);
        System.out.printf("Upgrade gate [waiting instance]: upgraded at %d ms, completed at %d ms; %s%n",
                          millis(upgraded - started), millis(completed - started), summary);
    }

    @Test
    void the_same_file_uploaded_on_both_nodes_at_once_starts_one_workflow() throws Exception {
        var content = file(2026, 0.0);
        var ready   = new CyclicBarrier(2);
        long started = System.nanoTime();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var uploads = nodes.stream().map(n -> executor.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return n.importFile(content);
            })).toList();
            var ids = new HashSet<WorkflowId>();
            for (var upload : uploads) ids.add(upload.get(30, TimeUnit.SECONDS));
            assertThat(ids).as("both uploads name the same workflow").hasSize(1);
            var id = ids.iterator().next();

            awaitCompleted(nodes.getLast(), id);
            long completed = System.nanoTime();
            assertThat(count(nodes.getFirst(), "SELECT count(*) FROM recon_files")).as("stored files").isEqualTo(1);
            assertThat(history(nodes.getFirst(), id)).filteredOn(e -> e instanceof HistoryEvent.WorkflowStarted).hasSize(1);
            var summary = assertImportedExactlyOnce(nodes.getFirst(), id);
            System.out.printf("Upgrade gate [duplicate upload]: completed at %d ms; %s%n", millis(completed - started), summary);
        }
    }

    @Test
    @DisabledIfSystemProperty(named = "loadtest.skip", matches = "true")
    void a_million_lines_complete_on_two_nodes_within_a_fixed_pool() throws Exception {
        openAccounts(nodes.getFirst(), MILLION / 10);
        restart(0, MILLION_POOL, r -> {}, e -> {});
        restart(1, MILLION_POOL, r -> {}, e -> {});
        var peaks   = nodes.stream().map(n -> new AtomicInteger()).toList();
        var sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> {
            for (int i = 0; i < nodes.size(); i++) {
                var bean = nodes.get(i).pool().getHikariPoolMXBean();
                if (bean != null) peaks.get(i).accumulateAndGet(bean.getActiveConnections(), Math::max);
            }
        }, 0, 5, TimeUnit.MILLISECONDS);
        try {
            var content = file(2026, MILLION, 0.0);
            long started = System.nanoTime();
            var id = nodes.getFirst().importFile(content);
            awaitCompleted(nodes.getLast(), id, Duration.ofMinutes(20));
            long completed = System.nanoTime();
            sampler.shutdownNow();
            var summary = assertImportedExactlyOnce(nodes.getFirst(), id);
            for (int i = 0; i < nodes.size(); i++) {
                assertThat(peaks.get(i).get()).as("peak active connections of " + nodes.get(i).nodeName()).isLessThan(MILLION_POOL);
            }
            System.out.printf("Upgrade gate [1 000 000 lines]: completed in %d ms, peak pool %s/%d; %s%n",
                              millis(completed - started), peaks, MILLION_POOL, summary);
        } finally {
            sampler.shutdownNow();
        }
    }

    // ------------------------------------------------------------------------------------------------------------

    private static void awaitStepCompleted(ReconciliationApp node, WorkflowId id, String step) {
        await().atMost(Duration.ofMinutes(2))
               .pollInterval(Duration.ofMillis(100))
               .until(() -> history(node, id).stream().anyMatch(e -> e instanceof HistoryEvent.ActivityCompleted c && c.step().toString().equals(step)));
    }

    /** Step 6: the approval timer has started (a version 1 or 2 instance; only the approval wait starts a timer) */
    private static void awaitWaitingForApproval(ReconciliationApp node, WorkflowId id) {
        await().atMost(Duration.ofMinutes(2))
               .pollInterval(Duration.ofMillis(100))
               .until(() -> history(node, id).stream().anyMatch(e -> e instanceof HistoryEvent.TimerStarted));
        assertThat(node.status(id).orElseThrow().status()).isNotIn(WorkflowInstanceStatus.COMPLETED, WorkflowInstanceStatus.FAILED);
    }

    /** The instances view (what the missing-version startup check reads) has the instance on {@code version} */
    private static void awaitInstanceView(ReconciliationApp node, WorkflowId id, int version) {
        await().atMost(Duration.ofSeconds(30))
               .pollInterval(Duration.ofMillis(100))
               .until(() -> count(node, "SELECT count(*) FROM wf_instances WHERE workflow_id = '" + id + "' AND version = " + version), n -> n == 1);
    }

    private static List<String> stepIds(ReconciliationApp node, WorkflowId id) {
        return history(node, id).stream()
                                .filter(e -> e instanceof HistoryEvent.ActivityScheduled)
                                .map(e -> ((HistoryEvent.ActivityScheduled) e).step().toString())
                                .toList();
    }

    private static long millis(long nanos) {
        return Duration.ofNanos(nanos).toMillis();
    }
}
