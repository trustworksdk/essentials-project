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

package dk.trustworks.essentials.components.workflows.api;

import dk.trustworks.essentials.components.workflows.*;

import java.util.*;

/**
 * The admin SPI of durable workflows (phase 9). Reads, a shadow run included, need
 * {@link DurableWorkflowsRoles#WORKFLOW_READER}, every change {@link DurableWorkflowsRoles#WORKFLOW_WRITER}
 * ({@code ESSENTIALS_ADMIN} may do both). A missing role is an {@code EssentialsSecurityException}; malformed input,
 * an unknown payload type and a refused operation are {@link IllegalArgumentException}s; a refused upgrade is a
 * {@code WorkflowUpgradeRefusedException}.
 * <p>
 * Payload types sent as JSON (signals, shadow inputs, stub results) are never loaded by name: only the types the
 * registry knows are accepted ({@link WorkflowPayloadTypes}).
 * <p>
 * Application payloads in a response need {@link DurableWorkflowsRoles#WORKFLOW_PAYLOAD_READER} (or
 * {@code ESSENTIALS_ADMIN}), like the queues' {@code QUEUE_PAYLOAD_READER}. Without it the payload JSON is
 * {@code null} and the payload type name stays: in {@link #getInstance} each timeline entry's {@code payload}
 * (and the payload in an ignored fact's summary, written as {@code <redacted TypeName>}) and the dead letters' {@code lastError}, in {@link #shadow} the
 * {@code result} and each trace line's payloads (written as {@code <redacted TypeName>}).
 */
public interface DurableWorkflowsApi {
    /**
     * Instances from the instances view, newest update first. The view follows the history asynchronously
     *
     * @param statuses empty for every status
     * @param limit    at most {@link DefaultDurableWorkflowsApi#MAX_PAGE_SIZE}; a larger ask is clamped
     */
    ApiWorkflowInstancesPage getInstances(Object principal, Optional<WorkflowName> type, Optional<Integer> version, Set<WorkflowInstanceStatus> statuses,
                                          long offset, int limit);

    /**
     * An instance read from its history, with one page of its timeline (oldest entry first), all its steps, and its dead
     * letters read from the queue; empty when it does not exist. The timeline's payloads and the dead letters' error text
     * are {@code null} unless the caller holds {@link DurableWorkflowsRoles#WORKFLOW_PAYLOAD_READER}. The error's exception type is given to every
     * reader; it is {@code null} unless the text starts with a package-qualified class name ending in {@code Exception} or
     * {@code Error} ({@link ApiWorkflowDeadLetters}). {@link #getInstances} does not show dead letters
     *
     * @param offset the timeline entries to skip, 0 or higher; {@code null} for the last page, the newest {@code limit} entries
     * @param limit  the most timeline entries to return, 1 or higher; at most {@link DefaultDurableWorkflowsApi#MAX_PAGE_SIZE},
     *               a larger ask is clamped
     */
    Optional<ApiWorkflowInstanceDetail> getInstance(Object principal, WorkflowName type, WorkflowId id, Long offset, int limit);

    /** @return false when the instance does not exist */
    boolean signal(Object principal, WorkflowName type, WorkflowId id, ApiSignalRequest signal);

    /** @return false when the instance does not exist */
    boolean cancel(Object principal, WorkflowName type, WorkflowId id, String reason);

    /** @return false when the instance does not exist */
    boolean terminate(Object principal, WorkflowName type, WorkflowId id, String reason);

    /**
     * Runs the instance's open steps now, a step waiting for its retry backoff included, and re-queues its pending
     * timers (a queued {@code Resume}), also when their messages were dead-lettered. The dead letters themselves stay in
     * the queue. Refused for a stopped or diverged instance
     *
     * @return false when the instance does not exist
     */
    boolean retryNow(Object principal, WorkflowName type, WorkflowId id);

    /**
     * Resumes a {@code DIVERGED} instance after a fix: its history is replayed and {@code decide} runs again for the
     * fact that diverged (G72). Refused for an instance that has not diverged
     *
     * @return false when the instance does not exist
     */
    boolean resumeDiverged(Object principal, WorkflowName type, WorkflowId id);

    /** Upgrades one instance; empty when it does not exist */
    Optional<ApiUpgradeResult> upgrade(Object principal, WorkflowName type, WorkflowId id, int toVersion);

    /**
     * Upgrades up to {@code limit} instances of {@code from} that the instances view lists as not stopped, in id order. To
     * upgrade every one, call again with the result's {@code continueAfter} as {@code startAfter} until it is {@code null}.
     * The view must be run by some engine of the application: when none does, instances are missed. An instance whose
     * upgrade fails is counted and does not stop the others
     *
     * @param startAfter only instances with an id after this one are upgraded; {@code null} to start with the first
     * @param limit      at most {@link DefaultDurableWorkflowsApi#MAX_PAGE_SIZE}; a larger ask is clamped
     */
    ApiUpgradeAllResult upgradeAll(Object principal, WorkflowType from, int toVersion, WorkflowId startAfter, int limit);

    /**
     * The read-only dry run of {@link #upgradeAll}: what it would report for the same range of instances, without writing
     * anything. It does not apply the engine's limits (such as {@code maxHistoryEvents} and {@code maxPayloadBytes}), so an
     * instance it reports as would upgrade can still be refused
     *
     * @param startAfter as for {@link #upgradeAll}
     * @param limit      as for {@link #upgradeAll}
     */
    ApiUpgradeCheckResult checkUpgradeAll(Object principal, WorkflowType from, int toVersion, WorkflowId startAfter, int limit);

    /** Per type and version, the instances that have not stopped; optionally of one type. Every registered version is listed, with 0 when none runs on it */
    List<ApiRunningVersionCount> countRunningPerVersion(Object principal, Optional<WorkflowName> type);

    /**
     * The registered upgrades, read-only: what {@link #checkUpgradeAll} and {@link #upgradeAll} apply; optionally of one
     * type. Sorted by type, from version and to version
     */
    List<ApiWorkflowUpgrade> getUpgrades(Object principal, Optional<WorkflowName> type);

    /**
     * A read-only shadow run of {@code type}, see {@link ApiShadowRequest}. A shadow of a live instance under another
     * version applies the upgrade registered from the instance's version first, as the real upgrade would, and reports
     * the version it upgraded from in {@link ApiShadowResult#upgradeFromVersion()}. The result is {@code null} and the trace's
     * payloads redacted unless the caller holds {@link DurableWorkflowsRoles#WORKFLOW_PAYLOAD_READER}
     */
    ApiShadowResult shadow(Object principal, WorkflowName type, ApiShadowRequest request);
}
