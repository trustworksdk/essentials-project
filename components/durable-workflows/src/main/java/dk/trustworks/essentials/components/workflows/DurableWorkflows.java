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

import java.time.Duration;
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
     * Delivers a signal. Refused for an unknown or stopped instance.
     * <p>
     * Every call is a signal of its own, also one with an equal payload. An Inbox handler that calls this may run more
     * than once for one message, and the second signal can then satisfy a later wait for the same signal type: one
     * approval would approve two steps. Such a caller uses {@link #signal(WorkflowName, WorkflowId, Object, String)}, or
     * the workflow checks the payload itself (an {@code Approved} that names the step it approves).
     *
     * @throws IllegalStateException when the instance does not exist or has stopped
     */
    void signal(WorkflowName type, WorkflowId id, Object signal);

    /**
     * {@link #signal(WorkflowName, WorkflowId, Object)} for the type of {@code definition}.
     */
    void signal(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object signal);

    /**
     * Delivers a signal at most once per {@code signalId} (G156). When the instance has already received a signal with
     * this id, the call returns normally and the signal is recorded in the history as ignored, whatever its payload:
     * the definition never sees it. That also holds when the instance has stopped since. A repeated id still fails when
     * the instance's version is not registered in this deployment, or its history is full. A signal with a new id is
     * refused for an unknown or stopped instance, as {@link #signal(WorkflowName, WorkflowId, Object)} is.
     * <p>
     * An instance knows the ids its current generation received and those that generation was started with
     * ({@code WorkflowStarted.previousSignalIds}). A {@code continueAsNew} hands on the ids the closing generation
     * received, not those it was started with, so after two continues an id counts as new again. A generation that starts
     * and ends within one continue, on a signal carried over to it, hands on both and does not count as one of the two.
     * A signal carried over by a {@code continueAsNew} keeps its id.
     *
     * @param signalId names the signal within the instance and is the same on every redelivery, such as the id of the
     *                 event or message the signal is made from. The reason recorded with an ignored signal holds it, and
     *                 every reader of the instance sees that reason, so it must not hold anything secret. At most 256
     *                 characters ({@code FactDetails.MAX_SIGNAL_ID_LENGTH}); for a longer key, such as a URL, pass a hash of it
     * @throws IllegalArgumentException when {@code signalId} is null, blank or longer than 256 characters; nothing is
     *                                  recorded
     * @throws IllegalStateException    when the instance does not exist, has stopped and did not receive
     *                                  {@code signalId} before, or runs a version that is not registered in this
     *                                  deployment, also for a repeated id
     * @throws WorkflowLimitExceededException when the payload is too large, or the history is full, also for a repeated
     *                                        id: an ignored signal is an entry in it too
     */
    void signal(WorkflowName type, WorkflowId id, Object signal, String signalId);

    /**
     * {@link #signal(WorkflowName, WorkflowId, Object, String)} for the type of {@code definition}.
     */
    void signal(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object signal, String signalId);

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
     * Upgrades up to {@code limit} running instances of version {@code from} to {@code toVersion}, in id order and each in
     * its own transaction, as {@link #upgrade(WorkflowName, WorkflowId, int)} would. To upgrade every running instance, call
     * it again with the summary's {@code continueAfter} until that is {@code null}:
     * <pre>{@code
     * WorkflowId startAfter = null;
     * do {
     *     var summary = workflows.upgradeAll(from, toVersion, startAfter, 500);
     *     startAfter = summary.continueAfter();
     * } while (startAfter != null);
     * }</pre>
     * The instances are read from the instances view, so an instance started a moment ago may be missed, as is one started
     * later with an id before {@code startAfter}; start again with the first to pick those up. The view must be run by some
     * engine of the application: when none does, instances are missed and the summary can be empty although instances run.
     * <p>
     * An instance whose upgrade fails does not stop the others: a failure that would repeat (a broken limit, a history
     * that cannot be read) is reported as refused; a running activity attempt, a lost race with other appends or any
     * other failure (the database, the commit) as retry later. When a commit's answer was lost the instance may
     * have been upgraded all the same; {@link #status(WorkflowName, WorkflowId)} tells.
     * <p>
     * In a caller's unit of work all instances share the caller's transaction: any failure other than a refusal, a
     * running attempt or a lost race is thrown to the caller, and what was upgraded commits or rolls back with it.
     *
     * @param startAfter only instances with an id after this one are upgraded; {@code null} to start with the first
     * @param limit      the most instances to examine, 1 or higher
     * @throws IllegalArgumentException when no upgrade from {@code from} to {@code toVersion} is registered, or {@code limit}
     *                                  is below 1
     */
    dk.trustworks.essentials.components.workflows.upgrade.UpgradeSummary upgradeAll(WorkflowType from, int toVersion, WorkflowId startAfter, int limit);

    /**
     * The read-only dry run of {@link #upgradeAll(WorkflowType, int, WorkflowId, int)}: for each instance of the same range,
     * the registered upgrade to {@code toVersion} is applied to an in-memory copy of its history through
     * the engine's own upgrade transition, so each instance is reported as {@code upgradeAll} would report it now
     * (would upgrade, refused with the refusal's reason, or retry later because an activity attempt is running).
     * Nothing is written. The instances are read from the instances view, as {@code upgradeAll} reads them, so it too
     * misses instances when no engine runs the view. An instance can still change between the check and the upgrade, and
     * the check does not apply the engine's limits (such as {@code maxHistoryEvents} and {@code maxPayloadBytes}), so a
     * clean check does not guarantee a clean upgrade. Unlike {@code upgradeAll}, the check fails as a whole when one
     * instance's history cannot be read.
     *
     * @param startAfter only instances with an id after this one are checked; {@code null} to start with the first
     * @param limit      the most instances to examine, 1 or higher
     * @throws IllegalArgumentException when version {@code toVersion} or an upgrade from {@code from} to it is not
     *                                  registered, or {@code limit} is below 1
     */
    dk.trustworks.essentials.components.workflows.upgrade.UpgradeCheck checkUpgradeAll(WorkflowType from, int toVersion, WorkflowId startAfter, int limit);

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
     * {@link #status(WorkflowName, WorkflowId)} and {@link #history} from one read of the history, for a caller that needs both
     *
     * @return the status and the history it was derived from; empty when the instance does not exist
     */
    Optional<WorkflowInstanceHistory> instanceHistory(WorkflowName type, WorkflowId id);

    /**
     * Reads which dead letters of the workflow type's queue ({@code wf:<name>}) address the instance's current
     * generation (G155): work that was given up with nothing recorded in the history, which {@link #status} therefore
     * does not show. One bounded read of the queue's dead letters; {@link WorkflowDeadLetters#truncated()} tells when
     * the queue held more.
     *
     * @return the count and the last error; a count of 0 when none is found or the instance does not exist
     */
    WorkflowDeadLetters deadLetters(WorkflowName type, WorkflowId id);

    /**
     * Permanently deletes the bookkeeping rows of up to {@code maxInstances} stopped instances of {@code type}, those
     * with the oldest last history entry first (decision G154). The engine never purges on its own: nothing is deleted
     * unless this is called.
     * <p>
     * <b>What qualifies:</b> an instance the instances view lists as {@code COMPLETED}, {@code FAILED} or
     * {@code TERMINATED}, whose last history entry is at least {@code stoppedFor} old. That entry is the one that stopped
     * it, or a later fact recorded as ignored. A {@code DIVERGED} instance is never purged, because it can still be
     * resumed or upgraded. The check and the delete are one statement that locks the instance: one that is in a
     * transition at that moment is skipped, and one that has continued as new is not taken for stopped.
     * <p>
     * <b>What is deleted:</b> the instance's {@code wf_instances} row, so lists, counts, the admin console's instance
     * list and the instances gauge no longer include it, and its {@code wf_snapshots} rows.
     * <p>
     * <b>What stays:</b>
     * <ul>
     *     <li>the history of every generation: the event log has no operation that deletes a stream</li>
     *     <li>the {@code wf_instance_heads} row, which records that the id is taken</li>
     *     <li>messages of the instance on the {@code wf:<name>} queue, dead letters included</li>
     * </ul>
     * Its {@code wf_activity_leases} rows were deleted when it stopped. {@link #status(WorkflowName, WorkflowId)},
     * {@link #history} and {@link #shadow(WorkflowName, WorkflowId)} read the history, so they answer as before.
     * Starting a purged id again starts nothing: as before the purge, an equal input returns the instance's type and a
     * different one is refused.
     * <p>
     * <b>What brings a row back:</b>
     * <ul>
     *     <li>rebuilding the instances view restores the {@code wf_instances} row of every purged instance</li>
     *     <li>a late activity outcome that is recorded as ignored restores that instance's {@code wf_instances} row,
     *     whether it comes from {@link #completeActivity} or {@link #failActivity}, or from an external activity attempt
     *     that was still running when the instance stopped. Where the engine takes snapshots, it can also write a new
     *     {@code wf_snapshots} row. A later call purges both once the instance qualifies again. Of the answers given
     *     through {@link #completeActivity} or {@link #failActivity} to one attempt only the first ignored one is
     *     recorded, so a further one restores nothing</li>
     *     <li>a signal redelivered with a signal id the instance already received does the same, because it is recorded
     *     as ignored too</li>
     *     <li>the exception is a late {@link #completeActivity} or {@link #failActivity} for a generation that had
     *     continued as new: the restored {@code wf_instances} row names that older generation, so a later call does not
     *     purge it until a rebuild of the view, or a late outcome recorded in the current generation, has replaced it
     *     with the current generation's row</li>
     * </ul>
     * The candidates are read from the instances view, which follows the history asynchronously; where no engine runs the
     * view, nothing is found. The call joins the caller's unit of work, or a new one, and holds its locks until that
     * ends, so purge a large backlog in several calls of moderate size.
     *
     * @param type         the workflow type to purge; it need not be registered
     * @param stoppedFor   how old an instance's last history entry must be at least; {@link Duration#ZERO} for any age
     * @param maxInstances the most instances to purge in this call, 1 or more
     * @return the number of instances purged. Fewer than {@code maxInstances} can also mean that some were skipped
     * because they were locked
     * @throws IllegalArgumentException when {@code stoppedFor} is negative or {@code maxInstances} is below 1
     */
    int purgeStopped(WorkflowName type, Duration stoppedFor, int maxInstances);

    /**
     * Delivers the result of an {@code AsyncActivity} attempt, named by the token its {@code ActivityContext.token()}
     * gave (G105). A result for an attempt that is no longer current, or for an older generation of the instance, is
     * recorded as ignored; so is one for a step that has closed or an instance that has stopped. Only the first ignored
     * answer to an attempt is recorded, whether a result or a failure: a further one is logged at DEBUG, and the call
     * returns normally.
     */
    void completeActivity(ActivityToken token, Object result);

    /**
     * Delivers the failure of an {@code AsyncActivity} attempt, fenced like {@link #completeActivity}. A large failure is
     * not refused, as that would leave the step open: a message above
     * {@value dk.trustworks.essentials.components.workflows.engine.TransitionLimits#MAX_FAILURE_MESSAGE_LENGTH}
     * characters, or an exception type above
     * {@value dk.trustworks.essentials.components.workflows.engine.TransitionLimits#MAX_FAILURE_TYPE_LENGTH}, is recorded
     * cut to at most that length, ending in a marker that gives its original length (G49).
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
