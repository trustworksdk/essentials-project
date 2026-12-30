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

import ch.qos.logback.classic.*;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.HandleQueuedMessage;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.shadow.ShadowOutcome;
import dk.trustworks.essentials.components.workflows.upgrade.*;
import dk.trustworks.essentials.shared.interceptor.InterceptorChain;
import org.awaitility.Awaitility;
import org.jdbi.v3.core.statement.*;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static dk.trustworks.essentials.components.workflows.persistence.DurableWorkflowsSchemaContributor.*;
import static dk.trustworks.essentials.components.workflows.persistence.UpgradeFlow.*;
import static org.assertj.core.api.Assertions.*;

/**
 * Phase 7 on PostgreSQL: upgrades across renamed and dropped steps and timers with messages in flight, the refusals,
 * the missing-version startup check, divergence with {@code Resume}, the upgrade of a diverged instance and
 * {@code upgradeAll}.
 */
class WorkflowUpgradeIT extends AbstractWorkflowIT {

    private static WorkflowId newId() {
        return WorkflowId.of("up-" + UUID.randomUUID());
    }

    private static Input transactional(WorkflowId id, boolean waitForGo) {
        return new Input(id.toString(), false, waitForGo, null);
    }

    @AfterEach
    void releaseActivities() {
        CONTROLS.values().forEach(c -> c.release.countDown());
        CONTROLS.clear();
    }

    @Test
    void a_pending_timer_renamed_by_an_upgrade_fires_under_its_new_id() {
        var workflows = startWorkflows(registry(V1, V2));
        var id = newId();
        workflows.start(V1.type(), id, new Input(id.toString(), false, true, Duration.ofSeconds(4)));
        awaitHistory(id, ActivityCompleted.class);

        assertThat(workflows.upgrade(NAME, id, 2)).isEqualTo(V2.type());

        // the FireTimer queued under "deadline" before the upgrade is read through the map, and the firing is recorded under the new id
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(HistoryView.of(history(NAME, id)).result()).contains("timer:deadline-v2");
        assertThat(history(NAME, id)).filteredOn(TimerFired.class::isInstance).singleElement()
                                     .satisfies(e -> assertThat(((TimerFired) e).timer().toString()).isEqualTo("deadline-v2"));
        assertThat(workflows.status(NAME, id).orElseThrow().type()).isEqualTo(V2.type());
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_queued_activity_of_a_renamed_step_runs_under_the_new_id_with_the_original_key_and_cause() {
        var workflows = startWorkflows(registry(V1, V2));
        var id = newId();
        // the RunActivity is queued at historyOrder 1, before the upgrade, and commits together with it
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.start(V1.type(), id, transactional(id, false));
            workflows.upgrade(NAME, id, 2);
        });

        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(effects(id)).containsExactly("reserve", "ship");
        assertThat(effectDetail(id, "reserve")).isEqualTo("UpgradeFlow:" + id + ":reserve-stock");
        assertThat(deadLetters(NAME)).isZero();

        var events = persistedEvents(NAME, id);
        var scheduled = events.stream().filter(e -> HistoryEventSerializer.deserialize(e.event()) instanceof ActivityScheduled s && s.step().is("reserve-stock"))
                              .findFirst().orElseThrow();
        var completed = events.stream().filter(e -> HistoryEventSerializer.deserialize(e.event()) instanceof ActivityCompleted c && c.step().is("reserve"))
                              .findFirst().orElseThrow();
        assertThat(completed.causedByEventId()).contains(scheduled.eventId());
    }

    @Test
    void a_repeated_start_of_an_upgraded_instance_returns_the_upgraded_version() {
        var workflows = startWorkflows(registry(V1, V2));
        var id = newId();
        var input = transactional(id, true);
        assertThat(workflows.start(V1.type(), id, input)).isEqualTo(V1.type());
        workflows.upgrade(NAME, id, 2);

        assertThat(workflows.start(V1.type(), id, input)).isEqualTo(V2.type())
                                                         .isEqualTo(workflows.status(NAME, id).orElseThrow().type());
    }

    @Test
    void a_queued_activity_of_a_dropped_step_is_acknowledged_and_ignored() {
        var workflows = startWorkflows(registry(V1, V3_NO_STOCK));
        var id = newId();
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.start(V1.type(), id, transactional(id, false));
            workflows.upgrade(NAME, id, 3);
        });

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
        assertThat(effects(id)).isEmpty();
        assertThat(history(NAME, id)).noneMatch(e -> e instanceof ActivityCompleted || e instanceof ActivityStarted);
        assertThat(HistoryView.of(history(NAME, id)).openSteps()).isEmpty();

        workflows.signal(NAME, id, new Go("test"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(effects(id)).containsExactly("ship");
    }

    @Test
    void a_swap_rename_carries_both_lease_rows_over() {
        startWorkflows(registry(V1, V2));
        var id = newId();
        var a = new ActivityLeases.Key(NAME, id, 0, StepId.of("a"));
        var b = new ActivityLeases.Key(NAME, id, 0, StepId.of("b"));
        var swap = dk.trustworks.essentials.components.workflows.upgrade.StepIdMap.builder().rename("a", "b").rename("b", "a").build();
        jdbi.useTransaction(handle -> {
            ActivityLeases.claim(handle, a, 3, "w", java.time.Instant.now());
            ActivityLeases.fence(handle, a, 3, "{\"step\":\"a\"}");
            ActivityLeases.claim(handle, b, 5, "w", java.time.Instant.now());
            ActivityLeases.fence(handle, b, 5, "{\"step\":\"b\"}");
            // renaming one row at a time would hit the primary key here
            ActivityLeases.carryOver(handle, NAME, id, 0, swap);
        });
        var rows = jdbi.withHandle(handle -> handle.createQuery("SELECT step_id, attempt, checkpoint->>'step' AS was FROM " + ACTIVITY_LEASES_TABLE +
                                                                        " WHERE workflow_id = :id ORDER BY step_id")
                                                  .bind("id", id.toString())
                                                  .map((rs, ctx) -> rs.getString("step_id") + "/" + rs.getInt("attempt") + "/" + rs.getString("was"))
                                                  .list());
        assertThat(rows).containsExactly("a/5/b", "b/3/a");
    }

    @Test
    void an_upgrade_is_refused_while_an_attempt_runs_and_succeeds_once_it_completed() {
        var workflows = startWorkflows(registry(V1, V2));
        var id = newId();
        var control = control(id.toString());
        control.block = true;
        workflows.start(V1.type(), id, new Input(id.toString(), true, true, null));
        awaitHistory(id, ActivityStarted.class);
        var before = history(NAME, id);

        assertThatThrownBy(() -> workflows.upgrade(NAME, id, 2))
                .isInstanceOfSatisfying(WorkflowUpgradeRefusedException.class, e -> assertThat(e.retryLater()).isTrue());
        assertThat(history(NAME, id)).isEqualTo(before);

        control.release.countDown();
        awaitHistory(id, ActivityCompleted.class);
        assertThat(workflows.upgrade(NAME, id, 2)).isEqualTo(V2.type());
        workflows.signal(NAME, id, new Go("test"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(workflows.status(NAME, id).orElseThrow().type()).isEqualTo(V2.type());
        assertThat(control.attempts).singleElement().isEqualTo(new Attempt("reserve-stock", 1, "UpgradeFlow:" + id + ":reserve-stock"));
    }

    @Test
    void a_retry_after_a_rename_keeps_the_idempotency_key_and_the_lease_row_follows_the_step() {
        var workflows = startWorkflows(registry(V1, V2));
        var id = newId();
        var control = control(id.toString());
        control.fail = true;
        workflows.start(V1.type(), id, new Input(id.toString(), true, false, null));
        awaitHistory(id, ActivityAttemptFailed.class);
        assertThat(leaseSteps(id)).containsExactly("reserve-stock");

        // an attempt may be running at any moment: retry the upgrade until it lands between two attempts
        Awaitility.await().atMost(Duration.ofSeconds(20)).ignoreExceptionsMatching(e -> e instanceof WorkflowUpgradeRefusedException r && r.retryLater())
                  .until(() -> workflows.upgrade(NAME, id, 2).equals(V2.type()));
        assertThat(leaseSteps(id)).doesNotContain("reserve-stock");

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> control.attempts.stream().anyMatch(a -> a.step().equals("reserve")));
        control.fail = false;
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(control.attempts).extracting(Attempt::idempotencyKey).containsOnly("UpgradeFlow:" + id + ":reserve-stock");
        assertThat(control.attempts).extracting(Attempt::step).contains("reserve-stock", "reserve");
        assertThat(effectDetail(id, "ship")).isEqualTo("UpgradeFlow:" + id + ":ship");
        var events = persistedEvents(NAME, id);
        var scheduled = events.stream().filter(e -> HistoryEventSerializer.deserialize(e.event()) instanceof ActivityScheduled s && s.step().is("reserve-stock"))
                              .findFirst().orElseThrow();
        var completed = events.stream().filter(e -> HistoryEventSerializer.deserialize(e.event()) instanceof ActivityCompleted c && c.step().is("reserve"))
                              .findFirst().orElseThrow();
        assertThat(completed.causedByEventId()).contains(scheduled.eventId());
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void an_upgrade_that_does_not_replay_is_refused_and_appends_nothing() {
        var workflows = startWorkflows(registry(V1, V2_OTHER));
        var id = newId();
        workflows.start(V1.type(), id, transactional(id, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        var before = history(NAME, id);

        assertThatThrownBy(() -> workflows.upgrade(NAME, id, 2))
                .isInstanceOfSatisfying(WorkflowUpgradeRefusedException.class, e -> assertThat(e.retryLater()).isFalse())
                .hasMessageContaining("does not replay through version 2");
        assertThat(history(NAME, id)).isEqualTo(before);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> workflows.queries().find(NAME, id).isPresent());
        assertThat(workflows.queries().find(NAME, id).orElseThrow().type()).isEqualTo(V1.type());
    }

    @Test
    void running_instances_of_a_version_or_type_not_registered_refuse_startup_unless_allowed() {
        var first = startWorkflows(registry(V1, V2));
        var id = newId();
        first.start(V1.type(), id, transactional(id, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        Awaitility.await().atMost(Duration.ofSeconds(10))
                  .until(() -> first.queries().find(NAME, id).map(s -> s.status() == WorkflowInstanceStatus.WAITING_SIGNAL).orElse(false));
        first.stop();

        assertThatThrownBy(() -> startWorkflows(registry(V2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UpgradeFlow version 1: 1 running instance");
        workflows.stop();
        // an orphaned type: no version of it is registered at all (G75)
        assertThatThrownBy(() -> startWorkflows(TestFlow.registry()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UpgradeFlow version 1: 1 running instance");
        workflows.stop();

        var allowed = startWorkflows(registry(V2), b -> b.setAllowMissingVersions(true)
                                                         .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1000)));
        assertThat(allowed.queries().find(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.VERSION_MISSING);
        var before = history(NAME, id);
        durableQueues.queueMessage(EventLogDurableWorkflows.queueName(NAME), Message.of(new Resume(id, 0)));
        // redelivered, never dead-lettered, and nothing appended
        Awaitility.await().during(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(5))
                  .until(() -> deadLetters(NAME) == 0 && queued(NAME) == 1 && history(NAME, id).equals(before));
        allowed.stop();

        var again = startWorkflows(registry(V1, V2));
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
        again.signal(NAME, id, new Go("test"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
    }

    @Test
    void a_message_of_a_missing_version_waits_beyond_the_redelivery_cap_and_never_dead_letters() {
        var first = startWorkflows(registry(V1, V2));
        var id = newId();
        first.start(V1.type(), id, transactional(id, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        first.stop();

        // every delivery of the instance's Resume, to prove it was handed back more often than the policy allows
        var deliveries = new AtomicInteger();
        durableQueues.addInterceptor(new DurableQueuesInterceptor() {
            @Override
            public void setDurableQueues(DurableQueues durableQueues) {
            }

            @Override
            public Void intercept(HandleQueuedMessage operation, InterceptorChain<HandleQueuedMessage, Void, DurableQueuesInterceptor> chain) {
                if (operation.getMessage().getMessage().getPayload() instanceof Resume resume && resume.workflowId().equals(id)) {
                    deliveries.incrementAndGet();
                }
                return chain.proceed();
            }
        });
        // two redeliveries at most: the wait for a deployment that registers version 1 must not use them up (G153)
        var allowed = startWorkflows(registry(V2), b -> b.setAllowMissingVersions(true)
                                                         .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(50), 2)));
        var before = history(NAME, id);
        durableQueues.queueMessage(EventLogDurableWorkflows.queueName(NAME), Message.of(new Resume(id, 0)));
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> deliveries.get() >= 6);
        assertThat(deadLetters(NAME)).isZero();
        assertThat(queued(NAME)).isEqualTo(1);
        assertThat(history(NAME, id)).isEqualTo(before);
        allowed.stop();

        var again = startWorkflows(registry(V1, V2));
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(deadLetters(NAME)).isZero();
        again.signal(NAME, id, new Go("test"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void a_diverged_instance_stays_diverged_on_resume_until_the_fix_is_deployed() {
        var buggy = startWorkflows(registry(V1_BUGGY));
        var id = newId();
        buggy.start(V1.type(), id, transactional(id, false));
        awaitStatus(NAME, id, WorkflowInstanceStatus.DIVERGED);
        var diverged = history(NAME, id);

        resume(id);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> queued(NAME) == 0);
        assertThat(history(NAME, id)).isEqualTo(diverged);
        assertThat(buggy.status(NAME, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.DIVERGED);
        buggy.stop();

        startWorkflows(registry(V1));
        resume(id);
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(history(NAME, id)).filteredOn(WorkflowResumed.class::isInstance).hasSize(1);
        assertThat(effects(id)).containsExactly("reserve-stock", "ship");
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void an_upgrade_of_a_diverged_instance_runs_the_new_versions_effects() {
        var workflows = startWorkflows(registry(V1_BUGGY, V2));
        var id = newId();
        workflows.start(V1.type(), id, transactional(id, false));
        awaitStatus(NAME, id, WorkflowInstanceStatus.DIVERGED);

        assertThat(workflows.upgrade(NAME, id, 2)).isEqualTo(V2.type());
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
        assertThat(workflows.status(NAME, id).orElseThrow().type()).isEqualTo(V2.type());
        assertThat(effects(id)).containsExactly("reserve-stock", "ship");
        var history = history(NAME, id);
        var upgradedAt = indexOf(history, WorkflowUpgraded.class);
        assertThat(indexOf(history, WorkflowDiverged.class)).isLessThan(upgradedAt);
        assertThat(history.subList(upgradedAt, history.size())).anyMatch(e -> e instanceof ActivityScheduled s && s.step().is("ship"));
        assertThat(deadLetters(NAME)).isZero();
    }

    @Test
    void upgrade_all_upgrades_what_replays_and_reports_refusals_and_running_attempts() {
        var workflows = startWorkflows(registry(V1, V2_PICKY));
        var plain = List.of(newId(), newId());
        var legacy = WorkflowId.of("legacy-" + UUID.randomUUID());
        var running = newId();
        var control = control(running.toString());
        control.block = true;
        plain.forEach(id -> workflows.start(V1.type(), id, transactional(id, true)));
        workflows.start(V1.type(), legacy, transactional(legacy, true));
        workflows.start(V1.type(), running, new Input(running.toString(), true, true, null));
        plain.forEach(id -> awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL));
        awaitStatus(NAME, legacy, WorkflowInstanceStatus.WAITING_SIGNAL);
        awaitHistory(running, ActivityStarted.class);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> workflows.queries().countRunningPerVersion(NAME).getOrDefault(1, 0L) == 4);

        var summary = workflows.upgradeAll(V1.type(), 2, null, 500);
        assertThat(summary.from()).isEqualTo(V1.type());
        assertThat(summary.to()).isEqualTo(V2_PICKY.type());
        assertThat(summary.upgraded()).containsExactlyInAnyOrderElementsOf(plain);
        // a refusal for a running attempt is listed in retryLater only, not also in refused (G76)
        assertThat(summary.refused()).as(summary.toString()).containsOnlyKeys(legacy);
        assertThat(summary.retryLater()).containsExactly(running);
        plain.forEach(id -> assertThat(workflows.status(NAME, id).orElseThrow().type()).isEqualTo(V2_PICKY.type()));
        assertThat(workflows.status(NAME, legacy).orElseThrow().type()).isEqualTo(V1.type());
        assertThat(workflows.status(NAME, running).orElseThrow().type()).isEqualTo(V1.type());

        control.release.countDown();
        awaitHistory(running, ActivityCompleted.class);
        assertThat(workflows.upgrade(NAME, running, 2)).isEqualTo(V2_PICKY.type());
        plain.forEach(id -> workflows.signal(NAME, id, new Go("test")));
        plain.forEach(id -> awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED));
    }

    @Test
    void upgrade_all_reports_an_instance_above_the_history_limit_as_refused_and_upgrades_the_others() {
        // the middle instance's timer gives it one history entry more than the others, so only its upgrade breaks the limit
        var workflows = startWorkflows(registry(V1, V2), b -> b.setMaxHistoryEvents(5));
        var first = WorkflowId.of("a-first");
        var middle = WorkflowId.of("b-middle");
        var last = WorkflowId.of("c-last");
        workflows.start(V1.type(), first, transactional(first, true));
        workflows.start(V1.type(), middle, new Input(middle.toString(), false, true, Duration.ofHours(1)));
        workflows.start(V1.type(), last, transactional(last, true));
        List.of(first, middle, last).forEach(id -> awaitHistory(id, ActivityCompleted.class));
        awaitRunningVersion1(3);
        assertThat(history(NAME, first)).hasSize(3);
        assertThat(history(NAME, middle)).hasSize(4);

        var summary = workflows.upgradeAll(V1.type(), 2, null, 500);

        assertThat(summary.upgraded()).containsExactly(first, last);
        assertThat(summary.refused()).containsOnlyKeys(middle);
        assertThat(summary.refused().get(middle)).contains("above maxHistoryEvents (5)");
        assertThat(summary.retryLater()).isEmpty();
        assertThat(history(NAME, middle)).hasSize(4);
    }

    @Test
    void upgrade_all_lists_a_passing_failure_as_retry_later_but_throws_it_in_a_callers_unit_of_work() {
        var workflows = startWorkflows(registry(V1, V2));
        var first = WorkflowId.of("a-first");
        var middle = WorkflowId.of("b-middle");
        var last = WorkflowId.of("c-last");
        var ids = List.of(first, middle, last);
        ids.forEach(id -> workflows.start(V1.type(), id, transactional(id, true)));
        ids.forEach(id -> awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL));
        awaitRunningVersion1(3);
        var caller = Thread.currentThread();
        var locked = new AtomicInteger();
        workflows.seams(point -> {
            if (caller.equals(Thread.currentThread()) && point == TransitionSeams.Point.HEAD_LOCKED && locked.incrementAndGet() == 2) {
                throw new UnsupportedOperationException("planned database failure");
            }
        });

        var summary = workflows.upgradeAll(V1.type(), 2, null, 500);

        assertThat(summary.upgraded()).containsExactly(first, last);
        assertThat(summary.refused()).isEmpty();
        assertThat(summary.retryLater()).containsExactly(middle);

        // only the middle instance still runs version 1; the view may still list the others, which are then refused
        Supplier<RuntimeException> failure = () -> new UnsupportedOperationException("planned database failure");
        var thrown = new AtomicReference<>(failure);
        workflows.seams(point -> {
            if (caller.equals(Thread.currentThread()) && point == TransitionSeams.Point.HEAD_LOCKED) {
                throw thrown.get().get();
            }
        });
        unitOfWorkFactory.usingUnitOfWork(uow -> assertThatThrownBy(() -> workflows.upgradeAll(V1.type(), 2, null, 500)).isInstanceOf(UnsupportedOperationException.class));
        thrown.set(() -> new ConcurrentHistoryAppendException("planned lost race", null));
        unitOfWorkFactory.usingUnitOfWork(uow -> assertThat(workflows.upgradeAll(V1.type(), 2, null, 500).retryLater()).contains(middle));

        workflows.seams(TransitionSeams.NONE);
        assertThat(workflows.upgradeAll(V1.type(), 2, null, 500).upgraded()).containsExactly(middle);
    }

    @Test
    void an_engine_with_its_view_off_warns_that_it_sees_only_what_another_engines_view_wrote() {
        var id = newId();
        var logged = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(EventLogDurableWorkflows.class);
        logged.start();
        logger.addAppender(logged);
        try {
            var viewOff = startWorkflows(registry(V1, V2), b -> b.setInstancesView(false));
            viewOff.start(V1.type(), id, transactional(id, true));
            awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
            assertThat(viewOff.upgradeAll(V1.type(), 2, null, 500).upgraded()).isEmpty();
            assertThat(warnings(logged)).anyMatch(m -> m.contains("upgradeAll of UpgradeFlow") && m.contains("setInstancesView(false)"));
            viewOff.stop();

            // no engine has run the view, so version 1 is not found missing: the start only warns
            logged.list.clear();
            startWorkflows(registry(V2), b -> b.setInstancesView(false)).stop();
            assertThat(warnings(logged)).anyMatch(m -> m.contains("the check for running instances") && m.contains("setInstancesView(false)"));
        } finally {
            logger.detachAppender(logged);
        }

        var viewOn = startWorkflows(registry(V1, V2));
        awaitRunningVersion1(1);
        viewOn.stop();
        // another engine's view has written the row, so the check refuses with this engine's view off too
        assertThatThrownBy(() -> startWorkflows(registry(V2), b -> b.setInstancesView(false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("UpgradeFlow version 1: 1 running instance");
    }

    private void awaitRunningVersion1(long instances) {
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> workflows.queries().countRunningPerVersion(NAME).getOrDefault(1, 0L) == instances);
    }

    private static List<String> warnings(ListAppender<ILoggingEvent> logged) {
        return List.copyOf(logged.list).stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void check_upgrade_all_predicts_upgrade_all_and_writes_nothing() {
        var workflows = startWorkflows(registry(V1, V2_PICKY));
        var plain = List.of(newId(), newId());
        var legacy = WorkflowId.of("legacy-" + UUID.randomUUID());
        var running = newId();
        var control = control(running.toString());
        control.block = true;
        plain.forEach(id -> workflows.start(V1.type(), id, transactional(id, true)));
        workflows.start(V1.type(), legacy, transactional(legacy, true));
        workflows.start(V1.type(), running, new Input(running.toString(), true, true, null));
        plain.forEach(id -> awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL));
        awaitStatus(NAME, legacy, WorkflowInstanceStatus.WAITING_SIGNAL);
        awaitHistory(running, ActivityStarted.class);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> workflows.queries().countRunningPerVersion(NAME).getOrDefault(1, 0L) == 4);
        var all = new ArrayList<>(plain);
        all.add(legacy);
        all.add(running);
        var historiesBefore = all.stream().map(id -> workflows.history(NAME, id).size()).toList();

        var check = workflows.checkUpgradeAll(V1.type(), 2, null, 500);

        assertThat(check.from()).isEqualTo(V1.type());
        assertThat(check.to()).isEqualTo(V2_PICKY.type());
        assertThat(check.wouldUpgrade()).containsExactlyInAnyOrderElementsOf(plain);
        assertThat(check.wouldRefuse()).as(check.toString()).containsOnlyKeys(legacy);
        assertThat(check.retryLater()).containsExactly(running);
        // nothing written: every instance still runs version 1 with the history it had
        all.forEach(id -> assertThat(workflows.status(NAME, id).orElseThrow().type()).isEqualTo(V1.type()));
        assertThat(all.stream().map(id -> workflows.history(NAME, id).size()).toList()).isEqualTo(historiesBefore);

        // and the real upgrade agrees with the check
        var summary = workflows.upgradeAll(V1.type(), 2, null, 500);
        assertThat(summary.upgraded()).containsExactlyInAnyOrderElementsOf(check.wouldUpgrade());
        assertThat(summary.refused()).containsOnlyKeys(check.wouldRefuse().keySet());
        assertThat(summary.retryLater()).isEqualTo(check.retryLater());
        control.release.countDown();
        awaitHistory(running, ActivityCompleted.class);
    }

    @Test
    void upgrade_all_upgrades_one_range_of_instances_per_call_and_says_where_to_continue() {
        var workflows = startWorkflows(registry(V1, V2));
        var first = WorkflowId.of("a-first");
        var middle = WorkflowId.of("b-middle");
        var last = WorkflowId.of("c-last");
        var ids = List.of(first, middle, last);
        ids.forEach(id -> workflows.start(V1.type(), id, transactional(id, true)));
        ids.forEach(id -> awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL));
        awaitRunningVersion1(3);

        var firstRange = workflows.upgradeAll(V1.type(), 2, null, 2);

        assertThat(firstRange.upgraded()).containsExactly(first, middle);
        assertThat(firstRange.upgradedCount()).isEqualTo(2);
        assertThat((Object) firstRange.continueAfter()).isEqualTo(middle);
        assertThat(workflows.status(NAME, last).orElseThrow().type()).isEqualTo(V1.type());

        var secondRange = workflows.upgradeAll(V1.type(), 2, firstRange.continueAfter(), 2);

        assertThat(secondRange.upgraded()).containsExactly(last);
        assertThat(secondRange.upgradedCount()).isEqualTo(1);
        assertThat((Object) secondRange.continueAfter()).isNull();
        assertThatThrownBy(() -> workflows.upgradeAll(V1.type(), 2, null, 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("limit");
    }

    @Test
    void check_upgrade_all_covers_every_instance_in_ranges_when_one_is_updated_between_the_reads() {
        var workflows = startWorkflows(registry(V1, V2_PICKY));
        // rows of the view only: with no history behind it, each instance the check covers would be refused
        var insert = "INSERT INTO " + INSTANCES_TABLE + " (type_name, workflow_id, version, generation, status, attempt, started_at, updated_at, history_size)";
        jdbi.useHandle(h -> {
            h.execute(insert + " SELECT ?, 'row-' || n, 1, 0, 'RUNNING', 0, now(), now() - n * interval '1 minute', 1 FROM generate_series(1, 150) n", NAME.toString());
            h.execute(insert + " VALUES (?, 'stopped', 1, 0, 'COMPLETED', 0, now(), now(), 1), (?, 'version-2', 2, 0, 'RUNNING', 0, now(), now(), 1)",
                      NAME.toString(), NAME.toString());
        });

        var ranges = unitOfWorkFactory.withUnitOfWork(uow -> {
            // after every read of the view, the least recently updated instance is updated by another transaction
            uow.handle().getConfig(SqlStatements.class).setSqlLogger(new SqlLogger() {
                @Override
                public void logAfterExecution(StatementContext context) {
                    if (context.getRenderedSql().contains("FROM " + INSTANCES_TABLE)) {
                        jdbi.useHandle(h -> h.execute("UPDATE " + INSTANCES_TABLE + " SET updated_at = now() WHERE workflow_id = 'row-150'"));
                    }
                }
            });
            var checks = new ArrayList<UpgradeCheck>();
            WorkflowId startAfter = null;
            do {
                var check = workflows.checkUpgradeAll(V1.type(), 2, startAfter, 50);
                checks.add(check);
                startAfter = check.continueAfter();
            } while (startAfter != null);
            return checks;
        });

        assertThat(ranges).extracting(UpgradeCheck::wouldRefuseCount).containsExactly(50, 50, 50);
        assertThat(ranges.stream().flatMap(check -> check.wouldRefuse().keySet().stream()).toList())
                .containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 150).mapToObj(n -> WorkflowId.of("row-" + n)).toList());
        // in one range the count is exact, and only the first ids are listed
        var all = workflows.checkUpgradeAll(V1.type(), 2, null, 500);
        assertThat(all.wouldRefuseCount()).isEqualTo(150);
        assertThat(all.wouldRefuse()).hasSize(UpgradeSummary.MAX_LISTED_IDS);
        assertThat((Object) all.continueAfter()).isNull();
        boolean updatedDuringTheRead = jdbi.withHandle(h -> h.createQuery("SELECT updated_at > started_at FROM " + INSTANCES_TABLE + " WHERE workflow_id = 'row-150'")
                                                             .mapTo(Boolean.class).one());
        assertThat(updatedDuringTheRead).isTrue();
    }

    @Test
    void check_upgrade_all_refuses_an_unregistered_target_or_upgrade() {
        var workflows = startWorkflows(registry(V1, V2_PICKY));
        assertThatThrownBy(() -> workflows.checkUpgradeAll(V1.type(), 9, null, 500)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not registered");
        assertThatThrownBy(() -> workflows.checkUpgradeAll(V2_PICKY.type(), 1, null, 500)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void a_shadow_upgrade_replays_renamed_steps_where_a_plain_shadow_under_the_new_version_diverges() {
        var workflows = startWorkflows(registry(V1, V2));
        var id = newId();
        workflows.start(V1.type(), id, transactional(id, true));
        awaitStatus(NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        var historyBefore = workflows.history(NAME, id).size();

        // V2 renames reserve-stock to reserve: without the upgrade's step id map the replay contradicts the history
        var plain = workflows.shadow(NAME, id, 2).lenient().run();
        assertThat(plain.outcome()).isInstanceOf(ShadowOutcome.Diverged.class);

        var preview = workflows.shadowUpgrade(NAME, id, 2).lenient().run();
        assertThat(preview.outcome()).as(preview.toString()).isNotInstanceOf(ShadowOutcome.Diverged.class);
        assertThat(workflows.status(NAME, id).orElseThrow().type()).isEqualTo(V1.type());
        assertThat(workflows.history(NAME, id)).hasSize(historyBefore);

        assertThatThrownBy(() -> workflows.shadowUpgrade(NAME, id, 1)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no upgrade");
        workflows.signal(NAME, id, new Go("test"));
        awaitStatus(NAME, id, WorkflowInstanceStatus.COMPLETED);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    // ------------------------------------------------------------------- upgrading data (design point 3b, G142-G150)

    @Test
    void a_converted_result_is_persisted_and_the_newer_version_fetches_the_missing_data_on_fact_upgraded() {
        var name = ConvertingUpgradeFlow.NAME;
        var workflows = startWorkflows(ConvertingUpgradeFlow.registry());
        var id = newId();
        workflows.start(ConvertingUpgradeFlow.V1.type(), id, new ConvertingUpgradeFlow.Order(id.toString()));
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> history(name, id).stream().anyMatch(ActivityCompleted.class::isInstance));

        assertThat(workflows.upgrade(name, id, 2)).isEqualTo(ConvertingUpgradeFlow.V2.type());

        // the lookup version 2 scheduled on Fact.Upgraded is queued after the upgrade and runs under its own id
        Awaitility.await().atMost(Duration.ofSeconds(20))
                  .until(() -> history(name, id).stream().anyMatch(e -> e instanceof ActivityCompleted c && c.step().is("lookup-warehouse")));
        workflows.signal(name, id, new ConvertingUpgradeFlow.Go("test"));
        awaitStatus(name, id, WorkflowInstanceStatus.COMPLETED);

        assertThat(HistoryView.of(history(name, id)).result()).contains("shipped:wh-looked-up");
        assertThat(effects(id)).containsExactly("lookup-warehouse", "reserve", "ship");
        assertThat(effectDetail(id, "reserve")).isEqualTo("v1");
        assertThat(effectDetail(id, "lookup-warehouse")).isEqualTo("r:" + id);
        assertThat(deadLetters(name)).isZero();
        // read back from the event log: the stored result is version 1's, the recorded conversion version 2's
        var stored = history(name, id);
        assertThat(stored).filteredOn(e -> e instanceof ActivityCompleted c && c.step().is("reserve")).singleElement()
                          .satisfies(e -> assertThat(((ActivityCompleted) e).result()).isEqualTo(new ConvertingUpgradeFlow.ReservedV1("r:" + id)));
        assertThat(stored).filteredOn(WorkflowUpgraded.class::isInstance).singleElement()
                          .satisfies(e -> assertThat(((WorkflowUpgraded) e).payloads())
                                  .extracting(p -> p.value())
                                  .containsExactly(new ConvertingUpgradeFlow.ReserveV2(id.toString(), 1), new ConvertingUpgradeFlow.ReservedV2("r:" + id, null)));
        assertThat(indexOf(stored, UpgradeAnnounced.class)).isEqualTo(indexOf(stored, WorkflowUpgraded.class) + 1);
    }

    @Test
    void a_step_pending_at_the_upgrade_runs_its_converted_request_with_the_activity_that_handles_it() {
        var name = ConvertingUpgradeFlow.NAME;
        var workflows = startWorkflows(ConvertingUpgradeFlow.registry());
        var id = newId();
        // the RunActivity of the reserve step is queued before the upgrade, while it still asks for a ReserveV1
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            workflows.start(ConvertingUpgradeFlow.V1.type(), id, new ConvertingUpgradeFlow.Order(id.toString()));
            workflows.upgrade(name, id, 2);
        });

        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> history(name, id).stream().anyMatch(ActivityCompleted.class::isInstance));
        workflows.signal(name, id, new ConvertingUpgradeFlow.Go("test"));
        awaitStatus(name, id, WorkflowInstanceStatus.COMPLETED);

        // run by version 2's activity with the converted request; nothing to look up, the reservation came from version 2
        assertThat(effectDetail(id, "reserve")).isEqualTo("v2:1");
        assertThat(effects(id)).containsExactly("reserve", "ship");
        assertThat(HistoryView.of(history(name, id)).result()).contains("shipped:wh-reserved");
        assertThat(deadLetters(name)).isZero();
    }

    private void awaitHistory(WorkflowId id, Class<? extends HistoryEvent> type) {
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> history(NAME, id).stream().anyMatch(type::isInstance));
    }

    private void resume(WorkflowId id) {
        durableQueues.queueMessage(EventLogDurableWorkflows.queueName(NAME), Message.of(new Resume(id, 0)));
    }

    private static int indexOf(List<HistoryEvent> history, Class<? extends HistoryEvent> type) {
        for (int i = 0; i < history.size(); i++) {
            if (type.isInstance(history.get(i))) {
                return i;
            }
        }
        throw new AssertionError("No " + type.getSimpleName() + " in " + history);
    }

    private String effectDetail(WorkflowId id, String step) {
        return jdbi.withHandle(h -> h.createQuery("SELECT detail FROM effects WHERE workflow_id = :id AND step = :step")
                                     .bind("id", id.toString()).bind("step", step).mapTo(String.class).one());
    }

    private List<String> leaseSteps(WorkflowId id) {
        return jdbi.withHandle(h -> h.createQuery("SELECT step_id FROM " + ACTIVITY_LEASES_TABLE + " WHERE workflow_id = :id ORDER BY step_id")
                                     .bind("id", id.toString()).mapTo(String.class).list());
    }
}
