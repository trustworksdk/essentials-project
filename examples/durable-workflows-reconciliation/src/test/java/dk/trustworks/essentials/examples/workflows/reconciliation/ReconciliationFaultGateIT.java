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

import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import org.junit.jupiter.api.*;

import java.math.BigDecimal;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The phase 7 fault gate, first half (C1): E1 on two instances sharing one database, each with its own pool, event
 * log, queues and engine, with one fault per test placed inside a step through {@link ReconciliationFaults}.
 * <ul>
 *     <li>a node crashes in step 2 (parse) after a heartbeat checkpoint: the other node takes the attempt over when its
 *     lease runs out and resumes at the checkpoint, not at line 0</li>
 *     <li>a node crashes in step 4 (preview) inside a rollback-only chunk: the chunk is previewed again</li>
 *     <li>a node crashes in step 7 (apply) inside the transactional apply, before it commits: the chunk is applied once</li>
 *     <li>the database "restarts" in step 7: every session is ended and new connections are refused for a while</li>
 * </ul>
 * A crash is {@link #simulateCrash(ReconciliationApp)}: the node's connection requests fail from then on, its server
 * sessions are ended with {@code pg_terminate_backend}, then its pool is closed and its components are stopped only to
 * end their threads. A thread parked at the fault point stays parked until the test ends.
 * <p>
 * Every fault checks the same things: the workflow completes; no chunk is applied twice (account events = opening
 * events + applied commands); a chunk applies whole or not at all and the report lists the applied chunks; every
 * balance in the caught-up view is opening + applied file delta; and the {@code Accounts} event table has no
 * {@code global_order} hole (all in {@link AbstractTwoNodeReconciliationIT#assertImportedExactlyOnce}).
 */
class ReconciliationFaultGateIT extends AbstractTwoNodeReconciliationIT {
    static final Duration   OUTAGE        = Duration.ofSeconds(2);

    final FaultPlan          plan  = new FaultPlan();
    final Map<String, AtomicBoolean> crashed = new ConcurrentHashMap<>();

    @Override
    protected ReconciliationApp.Builder customize(String name, ReconciliationApp.Builder builder) {
        return builder.faults(plan.at(name))
                      .dataSources(ds -> new CrashableDataSource(ds, crashed.computeIfAbsent(name, n -> new AtomicBoolean())));
    }

    @Override
    protected boolean mayFailToClose(ReconciliationApp node) {
        return crashed.getOrDefault(node.nodeName(), new AtomicBoolean()).get();
    }

    @AfterEach
    void releaseParkedThreads() {
        // runs before the base class closes the nodes
        plan.released.countDown();
    }

    @Test
    void a_node_crashing_in_the_parse_step_is_taken_over_from_its_checkpoint() throws Exception {
        plan.arm(Point.PARSE_CHECKPOINT, 2L * ParseFileActivity.BATCH_SIZE);
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file(2026, 0.0));

        var victim = crashAtTheFaultPoint();
        var survivor = survivor(victim);
        // the checkpoint the crashed attempt left in its lease row
        long checkpoint = survivor.jdbi().withHandle(h -> h.createQuery("SELECT (checkpoint->>'lineOffset')::bigint FROM wf_activity_leases " +
                                                                        "WHERE workflow_id = :wf AND step_id = 'parse'")
                                                           .bind("wf", id.toString()).mapTo(Long.class).one());
        long crashed = System.nanoTime();

        awaitCompleted(survivor, id);
        long completed = System.nanoTime();
        assertThat(checkpoint).as("checkpoint of the crashed attempt").isPositive().isLessThanOrEqualTo(plan.reachedAt.get());
        assertThat(plan.parseStarts).as("parse attempts (node, from line)")
                                    .containsExactly(new ParseStart(victim.nodeName(), 0), new ParseStart(survivor.nodeName(), checkpoint));
        plan.summary = assertImportedExactlyOnce(survivor, id);
        report("parse", victim, started, crashed, completed, "checkpoint " + checkpoint + ", taken over at line " + List.copyOf(plan.parseStarts).getLast().fromLine());
    }

    @Test
    void a_node_crashing_inside_a_rollback_only_preview_has_the_chunk_previewed_again() throws Exception {
        plan.arm(Point.PREVIEW, 0);
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file(2026, 0.0));

        var victim = crashAtTheFaultPoint();
        var survivor = survivor(victim);
        long crashed = System.nanoTime();

        awaitCompleted(survivor, id);
        long completed = System.nanoTime();
        long chunk = plan.reachedAt.get();
        assertThat(plan.hits(survivor.nodeName(), Point.PREVIEW)).as("chunks the survivor previewed").contains(chunk);
        // each chunk's preview completed once: the crashed dry run recorded nothing
        var previews = history(survivor, id).stream()
                                            .filter(e -> e instanceof HistoryEvent.ActivityCompleted c && c.step().toString().startsWith("preview") &&
                                                         !c.step().toString().contains("drift"))
                                            .map(e -> ((HistoryEvent.ActivityCompleted) e).step().toString()).toList();
        assertThat(previews).isNotEmpty().doesNotHaveDuplicates();
        plan.summary = assertImportedExactlyOnce(survivor, id);
        report("preview", victim, started, crashed, completed, "chunk " + chunk);
    }

    @Test
    void a_node_crashing_inside_a_transactional_apply_before_it_commits_applies_the_chunk_once() throws Exception {
        plan.arm(Point.APPLY, 0);
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file(2026, 0.0));

        var victim = crashAtTheFaultPoint();
        var survivor = survivor(victim);
        long crashed = System.nanoTime();

        awaitCompleted(survivor, id);
        long completed = System.nanoTime();
        long chunk = plan.reachedAt.get();
        assertThat(plan.hits(survivor.nodeName(), Point.APPLY)).as("chunks the survivor applied").contains(chunk);
        plan.summary = assertImportedExactlyOnce(survivor, id);
        report("apply", victim, started, crashed, completed, "chunk " + chunk);
    }

    @Test
    void a_database_restart_inside_a_transactional_apply_loses_nothing_and_applies_nothing_twice() throws Exception {
        plan.arm(Point.APPLY, 0);
        plan.crash = false;
        long started = System.nanoTime();
        var id = nodes.getFirst().importFile(file(2026, 0.0));

        assertThat(plan.reached.await(2, TimeUnit.MINUTES)).as("the fault point was reached").isTrue();
        // every thread of both nodes is parked at a fault point or idle: no apply is inside its commit
        awaitNoApplyCommitting(null);
        // A restart as the clients see it: every session ends (open transactions roll back) and no new session is
        // accepted until the server is back
        var database = postgres.getDatabaseName();
        // from the maintenance database: a database cannot refuse connections to itself
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl().replace("/" + database, "/postgres"), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE \"" + database + "\" WITH ALLOW_CONNECTIONS false");
            try (var rs = statement.executeQuery("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity " +
                                                 "WHERE datname = '" + database + "'")) {
                rs.next();
                plan.note = rs.getLong(1) + " sessions ended";
            }
            // the outage's length is the fault itself, not a wait for a result
            Thread.sleep(OUTAGE.toMillis());
            statement.execute("ALTER DATABASE \"" + database + "\" WITH ALLOW_CONNECTIONS true");
        }
        long restarted = System.nanoTime();
        // the parked apply goes on, on a connection that is gone
        plan.released.countDown();

        var node = nodes.getFirst();
        awaitCompleted(node, id);
        long completed = System.nanoTime();
        plan.summary = assertImportedExactlyOnce(node, id);
        System.out.printf("Fault gate [database restart in apply]: chunk %d parked on %s, %s, outage %d ms; restart at %d ms, completed at %d ms; %s%n",
                          plan.reachedAt.get(), plan.victim.get(), plan.note, OUTAGE.toMillis(),
                          Duration.ofNanos(restarted - started).toMillis(), Duration.ofNanos(completed - started).toMillis(), plan.summary);
    }

    // ------------------------------------------------------------------------------------------------------------

    private ReconciliationApp crashAtTheFaultPoint() throws InterruptedException {
        assertThat(plan.reached.await(2, TimeUnit.MINUTES)).as("the fault point was reached").isTrue();
        var victim = nodes.stream().filter(n -> n.nodeName().equals(plan.victim.get())).findFirst().orElseThrow();
        // no thread of the victim is inside an apply's commit, where ending its session could roll back drawn global_orders
        awaitNoApplyCommitting(victim.nodeName());
        simulateCrash(victim);
        return victim;
    }

    private void awaitNoApplyCommitting(String node) {
        await().atMost(Duration.ofSeconds(30))
               .pollInterval(Duration.ofMillis(10))
               .until(() -> plan.committing(node), n -> n == 0);
    }

    /**
     * A process crash, as close as one JVM gets to it (G82): the node's connection requests fail from now on, its
     * server sessions (by {@code application_name}) are ended with {@code pg_terminate_backend}, so open transactions
     * roll back and their locks go; then its pool is closed and its components stopped only to end their threads.
     * Whatever they try to write fails. A thread parked at a fault point stays parked until the test ends.
     */
    private void simulateCrash(ReconciliationApp victim) {
        crashed.get(victim.nodeName()).set(true);
        try (var connection = adminConnection();
             var statement = connection.prepareStatement("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = ? AND pid <> pg_backend_pid()")) {
            statement.setString(1, victim.nodeName());
            statement.executeQuery().close();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not end the sessions of " + victim.nodeName(), e);
        }
        victim.pool().close();
        try {
            victim.close();
        } catch (RuntimeException expected) {
            // the components' stops fail on the connections they no longer get
        }
    }

    private ReconciliationApp survivor(ReconciliationApp victim) {
        return nodes.stream().filter(n -> n != victim).findFirst().orElseThrow();
    }

    private void report(String fault, ReconciliationApp victim, long started, long crashed, long completed, String detail) {
        System.out.printf("Fault gate [crash in %s]: %s crashed at %d ms (%s), survivor completed at %d ms (%d ms after the crash); %s%n",
                          fault, victim.nodeName(), Duration.ofNanos(crashed - started).toMillis(), detail,
                          Duration.ofNanos(completed - started).toMillis(), Duration.ofNanos(completed - crashed).toMillis(), plan.summary);
    }

    enum Point {PARSE_CHECKPOINT, PREVIEW, APPLY}

    record ParseStart(String node, long fromLine) {}

    record Hit(String node, Point point, long at) {}

    /**
     * One armed fault point. The first thread of either node to reach it (at or past {@code from}) makes its node the
     * victim and parks; from then on every thread of the victim that reaches any fault point parks too, as a dead
     * process runs nothing. Parked threads are released when the test ends (or, for the database restart, after the
     * outage, where they go on).
     */
    static final class FaultPlan {
        final AtomicReference<String>          victim      = new AtomicReference<>();
        final AtomicLong                       reachedAt   = new AtomicLong(-1);
        final CountDownLatch                   reached     = new CountDownLatch(1);
        final CountDownLatch                   released    = new CountDownLatch(1);
        final ConcurrentLinkedQueue<ParseStart> parseStarts = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Hit>        hits        = new ConcurrentLinkedQueue<>();
        volatile Point                         armed;
        volatile long                          from;
        volatile boolean                       crash       = true;
        volatile String                        note        = "";
        volatile String                        summary     = "";
        /** Applies past their fault point and not yet committed or rolled back, per node */
        final Map<String, Integer>             committing  = new HashMap<>();

        void arm(Point point, long from) {
            this.from = from;
            this.armed = point;
        }

        List<Long> hits(String node, Point point) {
            return hits.stream().filter(h -> h.node().equals(node) && h.point() == point).map(Hit::at).toList();
        }

        ReconciliationFaults at(String node) {
            return new ReconciliationFaults() {
                @Override
                public void parseStarted(WorkflowId workflowId, long fromLine) {
                    if (crash && node.equals(victim.get())) park();
                    parseStarts.add(new ParseStart(node, fromLine));
                }

                @Override
                public void parseCheckpointed(WorkflowId workflowId, long nextLine) {
                    hit(node, Point.PARSE_CHECKPOINT, nextLine);
                }

                @Override
                public void previewed(WorkflowId workflowId, long chunk) {
                    hit(node, Point.PREVIEW, chunk);
                }

                @Override
                public void applied(WorkflowId workflowId, long chunk, UnitOfWork unitOfWork) {
                    hit(node, Point.APPLY, chunk, unitOfWork);
                }
            };
        }

        private void hit(String node, Point point, long at) {
            hit(node, point, at, null);
        }

        /**
         * Decides under the plan's lock whether the thread parks or goes on. An apply that goes on is counted as
         * committing until its unit of work commits or rolls back, so a crash or a restart, which first waits for that
         * count to reach 0, never lands inside a commit: every thread of the node is then parked at a fault point (before
         * anything is appended) or idle. A crash parks the victim's threads only; a restart parks every node's.
         */
        private void hit(String node, Point point, long at, UnitOfWork unitOfWork) {
            boolean park;
            synchronized (this) {
                var stopped = victim.get();
                if (stopped != null && released.getCount() > 0 && (!crash || node.equals(stopped))) {
                    park = true;
                } else if (point == armed && at >= from && victim.compareAndSet(null, node)) {
                    reachedAt.set(at);
                    reached.countDown();
                    park = true;
                } else {
                    park = false;
                    if (unitOfWork != null) {
                        committing.merge(node, 1, Integer::sum);
                        unitOfWork.registerLifecycleCallbackForResource(node, new CommitTracker());
                    }
                }
            }
            if (park) {
                park();
                return;
            }
            hits.add(new Hit(node, point, at));
        }

        /** @return applies inside their commit on {@code node}, or on every node when {@code null} */
        synchronized int committing(String node) {
            return node == null ? committing.values().stream().mapToInt(Integer::intValue).sum() : committing.getOrDefault(node, 0);
        }

        private synchronized void ended(String node) {
            committing.merge(node, -1, Integer::sum);
        }

        private final class CommitTracker implements UnitOfWorkLifecycleCallback<String> {
            @Override
            public BeforeCommitProcessingStatus beforeCommit(UnitOfWork unitOfWork, List<String> nodes) {
                return BeforeCommitProcessingStatus.COMPLETED;
            }

            @Override
            public void afterCommit(UnitOfWork unitOfWork, List<String> nodes) {
                nodes.forEach(FaultPlan.this::ended);
            }

            @Override
            public void beforeRollback(UnitOfWork unitOfWork, List<String> nodes, Throwable cause) {
            }

            @Override
            public void afterRollback(UnitOfWork unitOfWork, List<String> nodes, Throwable cause) {
                nodes.forEach(FaultPlan.this::ended);
            }

            @Override
            public boolean hasPendingChanges(String node) {
                return false;
            }
        }

        private void park() {
            try {
                released.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (crash) {
                throw new IllegalStateException("This node has crashed");
            }
        }
    }
}
