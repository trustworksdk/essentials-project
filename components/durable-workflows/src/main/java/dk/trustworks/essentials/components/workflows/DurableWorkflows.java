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

package dk.trustworks.essentials.components.workflows;

import dk.trustworks.essentials.components.workflows.activity.ActivityToken;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.shadow.ShadowRun;

import java.util.*;

/**
 * Starts, signals and cancels workflow instances. Each call is a transition and joins the caller's unit of work when
 * there is one. Every call that addresses an existing instance names its workflow type, because a workflow id is
 * unique only within its type.
 */
public interface DurableWorkflows {
    /**
     * Starts an instance with the highest registered version of the definition's type. Idempotent by id: an equal
     * input leaves the existing instance as it is and returns its type, a different one is refused.
     *
     * @return the type and version the instance runs; for an existing instance that was upgraded, the version it was
     *         upgraded to
     */
    default WorkflowType start(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object input) {
        return start(definition, id, input, StartOptions.none());
    }

    /**
     * {@link #start(Class, WorkflowId, Object)} with options, such as a business key recorded with the instance.
     * Idempotent by id, input and the business key when one is given.
     *
     * @return as {@link #start(Class, WorkflowId, Object)}
     */
    WorkflowType start(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object input, StartOptions options);

    /**
     * Starts an instance with the given type and version.
     *
     * @return as {@link #start(Class, WorkflowId, Object)}: for an existing instance not necessarily the given version
     */
    default WorkflowType start(WorkflowType type, WorkflowId id, Object input) {
        return start(type, id, input, StartOptions.none());
    }

    /**
     * {@link #start(WorkflowType, WorkflowId, Object)} with options, such as a business key recorded with the instance.
     *
     * @return as {@link #start(WorkflowType, WorkflowId, Object)}
     */
    WorkflowType start(WorkflowType type, WorkflowId id, Object input, StartOptions options);

    /**
     * Delivers a signal. Refused for an unknown or completed instance.
     */
    void signal(WorkflowName type, WorkflowId id, Object signal);

    void signal(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object signal);

    /**
     * Requests cancellation: the instance runs its compensations, then fails.
     */
    void cancel(WorkflowName type, WorkflowId id, String reason);

    void cancel(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, String reason);

    /**
     * Stops the instance at once, with no compensation.
     */
    void terminate(WorkflowName type, WorkflowId id, String reason);

    /**
     * Upgrades one instance to version {@code toVersion} of its type (phase 7, design *Versioning* point 3), through the
     * {@code WorkflowUpgrade} registered from the instance's current version. One transition: it appends
     * {@code WorkflowUpgraded}, after replaying the mapped history through the new version; nothing is appended when
     * it is refused.
     *
     * @return the instance's new type and version
     * @throws IllegalArgumentException         when version {@code toVersion} is not registered
     * @throws IllegalStateException            when the instance does not exist
     * @throws dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgradeRefusedException when no upgrade is
     *         registered from the instance's version, it has stopped (other than diverged), an activity attempt is
     *         running ({@code retryLater()}: try again once it has finished), or the replay diverged
     */
    WorkflowType upgrade(WorkflowName type, WorkflowId id, int toVersion);

    /**
     * Upgrades every running instance of version {@code from} to {@code toVersion}, each in its own transaction, as
     * {@link #upgrade(WorkflowName, WorkflowId, int)} would. The instances are read from the instances view, so an
     * instance started a moment ago may be missed; run it again to pick those up.
     *
     * @throws IllegalArgumentException when no upgrade from {@code from} to {@code toVersion} is registered
     */
    dk.trustworks.essentials.components.workflows.upgrade.UpgradeSummary upgradeAll(WorkflowType from, int toVersion);

    /**
     * The read-only dry run of {@link #upgradeAll(WorkflowType, int)}: for every running instance of version
     * {@code from}, the registered upgrade to {@code toVersion} is applied to an in-memory copy of its history through
     * the engine's own upgrade transition, so each instance is reported as {@code upgradeAll} would report it now
     * (would upgrade, refused with the refusal's reason, or retry later because an activity attempt is running).
     * Nothing is written. The instances are read from the instances view, as {@code upgradeAll} reads them. An instance
     * can still change between the check and the upgrade, so a clean check does not guarantee a clean upgrade.
     *
     * @throws IllegalArgumentException when version {@code toVersion} or an upgrade from {@code from} to it is not registered
     */
    dk.trustworks.essentials.components.workflows.upgrade.UpgradeCheck checkUpgradeAll(WorkflowType from, int toVersion);

    /**
     * Reads the instance's history in the caller's unit of work (or a new one), so the result includes the caller's own
     * writes; lists and counts come from the instances view instead, which follows the history asynchronously.
     *
     * @return the instance's current status; empty when it does not exist
     */
    Optional<WorkflowStatus> status(WorkflowName type, WorkflowId id);

    Optional<WorkflowStatus> status(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id);

    /**
     * Queues a {@code Resume} of the instance's current generation (phase 9, the admin API's "retry now" and "resume";
     * G30, G72). Served by the instance's queue consumer in a transition of its own: a {@code DIVERGED} instance replays
     * its history and runs {@code decide} again for the fact that diverged; any other instance that has not stopped gets
     * a {@code RunActivity} per open step at its current attempt (a step waiting for its retry backoff runs now) and a
     * {@code FireTimer} per pending timer, each with no delay. A stopped instance ignores it. The message joins the
     * caller's unit of work, or a new one.
     *
     * @return false when the instance does not exist (nothing is queued)
     */
    boolean resume(WorkflowName type, WorkflowId id);

    /**
     * Reads the history of the instance's current generation in the caller's unit of work (or a new one): the
     * records as stored, without mapping step ids through recorded upgrades.
     *
     * @return the history; empty when the instance does not exist
     */
    List<HistoryEvent> history(WorkflowName type, WorkflowId id);

    /**
     * Delivers the result of an {@code AsyncActivity} attempt, named by the token its {@code ActivityContext.token()}
     * gave (G105). A result for an attempt that is no longer current, or for an older generation of the instance, is
     * recorded as ignored.
     */
    void completeActivity(ActivityToken token, Object result);

    /**
     * Delivers the failure of an {@code AsyncActivity} attempt, fenced like {@link #completeActivity}.
     */
    void failActivity(ActivityToken token, Failure failure);

    /**
     * A shadow run (dry-run) of a definition: nothing is persisted.
     */
    ShadowRun shadow(Class<? extends WorkflowDefinition<?, ?>> definition);

    /**
     * A shadow run continuing from a live instance (phase 8), under the version the instance runs: the history of its
     * current generation is read once, read-only (no lock is taken, nothing is appended or enqueued, the unit of work
     * it reads in writes nothing), and replayed through its recorded upgrades, so completed steps replay their recorded
     * results; the run then continues in memory with the given stubs, signals and virtual time. Activities never run.
     * Any existing instance can be shadowed (G110): a completed one replays to its result; one that failed, was
     * terminated or diverged replays up to its stop and ends there with the recorded outcome.
     *
     * @throws IllegalArgumentException when the instance does not exist, or runs a version that is not registered here
     */
    ShadowRun shadow(WorkflowName type, WorkflowId id);

    /**
     * {@link #shadow(WorkflowName, WorkflowId)} under registered version {@code version} of the instance's type
     * instead of the one it runs: the manual pre-deploy check. When that version contradicts the recorded history,
     * {@code run()} reports {@code ShadowOutcome.Diverged} with the reason.
     *
     * @throws IllegalArgumentException as {@link #shadow(WorkflowName, WorkflowId)}, or when {@code version} is not
     *                                  registered
     */
    ShadowRun shadow(WorkflowName type, WorkflowId id, int version);

    /**
     * {@link #shadow(WorkflowName, WorkflowId, int)} under the registered version whose definition is of class
     * {@code definition}.
     *
     * @throws IllegalArgumentException as {@link #shadow(WorkflowName, WorkflowId)}, or when no registered version has
     *                                  that class
     */
    ShadowRun shadow(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id);

    /**
     * {@link #shadow(WorkflowName, WorkflowId, int)} under {@code definition}, which need not be registered: the
     * pre-deploy check of a version that is not deployed yet against a real instance of its type.
     *
     * @throws IllegalArgumentException as {@link #shadow(WorkflowName, WorkflowId)}
     */
    ShadowRun shadow(WorkflowDefinition<?, ?> definition, WorkflowId id);

    /**
     * The preview of {@link #upgrade(WorkflowName, WorkflowId, int)}: {@link #shadow(WorkflowName, WorkflowId, int)}
     * under version {@code toVersion}, with the upgrade registered from the instance's current version applied first
     * ({@link ShadowRun#upgrade}), so renamed steps and converted payloads replay as they would after the real upgrade. A
     * refused upgrade ends the run with {@code ShadowOutcome.Diverged} carrying the refusal. Nothing is written.
     *
     * @throws IllegalArgumentException as {@link #shadow(WorkflowName, WorkflowId)}, or when version {@code toVersion}
     *                                  or an upgrade from the instance's version to it is not registered
     */
    ShadowRun shadowUpgrade(WorkflowName type, WorkflowId id, int toVersion);
}
