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
import dk.trustworks.essentials.components.workflows.activity.*;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.Optional;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The {@link ActivityContext} of an external or asynchronous attempt (decision G38). A heartbeat renews the attempt's
 * lease row and stores the checkpoint, fenced by attempt: when the row belongs to another attempt, or was fenced by a
 * timeout, the heartbeat throws {@link ActivityLeaseLostException}, and so does every later one.
 * <p>
 * Throttled by the engine's clock to one write per third of the lease duration; the first heartbeat of an attempt
 * always writes. A throttled heartbeat keeps its checkpoint as pending: the next write stores it, and so does the
 * transaction that records the attempt's failure, so a retried attempt resumes from it.
 */
final class ExternalActivityContext implements ActivityContext {
    /**
     * Renews the lease of {@code attempt} to {@code leaseUntil}, storing {@code checkpointJson} unless it is null.
     */
    @FunctionalInterface
    interface LeaseRenewal {
        /**
         * @return false when the lease belongs to another attempt or is fenced
         */
        boolean renew(int attempt, Instant leaseUntil, String checkpointJson);
    }

    private final WorkflowType workflowType;
    private final WorkflowId   workflowId;
    private final int          generation;
    private final StepId       stepId;
    private final int          attempt;
    private final Duration     leaseDuration;
    private final Duration     heartbeatInterval;
    private final Clock        clock;
    private final LeaseRenewal renewal;
    private final ObjectMapper mapper;
    private final String       idempotencyKey;
    private final ActivityTokenSigner tokenSigner;

    private String  latestCheckpoint;
    private String  pendingCheckpoint;
    private Instant lastWrite;
    private boolean lost;

    /**
     * @param claimedCheckpoint the checkpoint the lease row held when the attempt was claimed, as JSON; null for none
     * @param idempotencyKey    the step's key, built from its original id (an upgrade may have renamed the step since)
     */
    ExternalActivityContext(WorkflowType workflowType, WorkflowId workflowId, int generation, StepId stepId, int attempt, Duration leaseDuration,
                            Clock clock, LeaseRenewal renewal, ObjectMapper mapper, String claimedCheckpoint, String idempotencyKey,
                            ActivityTokenSigner tokenSigner) {
        this.tokenSigner = requireNonNull(tokenSigner, "No tokenSigner provided");
        this.idempotencyKey = requireNonNull(idempotencyKey, "No idempotencyKey provided");
        this.workflowType = requireNonNull(workflowType, "No workflowType provided");
        this.workflowId = requireNonNull(workflowId, "No workflowId provided");
        this.generation = generation;
        this.stepId = requireNonNull(stepId, "No stepId provided");
        this.attempt = attempt;
        this.leaseDuration = requireNonNull(leaseDuration, "No leaseDuration provided");
        this.heartbeatInterval = leaseDuration.dividedBy(3);
        this.clock = requireNonNull(clock, "No clock provided");
        this.renewal = requireNonNull(renewal, "No renewal provided");
        this.mapper = requireNonNull(mapper, "No mapper provided");
        this.latestCheckpoint = claimedCheckpoint;
    }

    /**
     * {@code <type name>:<stream id>:<stepId>} with the generation's stream id ({@link EventLogHistoryStore#streamId})
     * and the step's original id (the one it was scheduled under). It is the same on every attempt of the step, also
     * across an upgrade, which changes the type's version and may rename the step; another generation of the instance,
     * or an instance of another type with the same id, has another key. In each part {@code %} is written {@code %25} and
     * {@code :} is written {@code %3A}, so ids that hold a {@code :} cannot give two steps one key.
     *
     * @param stepId     the step's original id
     * @param scheduling which scheduling under {@code stepId} in the generation this step is
     *                   ({@link dk.trustworks.essentials.components.workflows.engine.HistoryView#openStepScheduling}); from
     *                   the second on, {@code :<scheduling>} ends the key
     */
    static String idempotencyKey(WorkflowName type, WorkflowId workflowId, int generation, StepId stepId, int scheduling) {
        var key = keyPart(type.toString()) + ":" + keyPart(EventLogHistoryStore.streamId(workflowId, generation)) + ":" + keyPart(stepId.toString());
        return scheduling > 1 ? key + ":" + scheduling : key;
    }

    private static String keyPart(String part) {
        return part.replace("%", "%25").replace(":", "%3A");
    }

    @Override
    public WorkflowType workflowType() {
        return workflowType;
    }

    @Override
    public WorkflowId workflowId() {
        return workflowId;
    }

    @Override
    public StepId stepId() {
        return stepId;
    }

    @Override
    public int attempt() {
        return attempt;
    }

    @Override
    public String idempotencyKey() {
        return idempotencyKey;
    }

    @Override
    public ActivityToken token() {
        return tokenSigner.sign(new ActivityToken(workflowType.name(), workflowId, generation, stepId, attempt));
    }

    @Override
    public synchronized void heartbeat(Object checkpoint) {
        if (lost) {
            throw leaseLost();
        }
        if (checkpoint != null) {
            var json = mapper.writeValueAsString(checkpoint);
            latestCheckpoint = json;
            pendingCheckpoint = json;
        }
        var now = clock.instant();
        if (lastWrite != null && now.isBefore(lastWrite.plus(heartbeatInterval))) {
            return;
        }
        if (!renewal.renew(attempt, now.plus(leaseDuration), pendingCheckpoint)) {
            lost = true;
            throw leaseLost();
        }
        lastWrite = now;
        pendingCheckpoint = null;
    }

    @Override
    public synchronized <T> Optional<T> lastCheckpoint(Class<T> checkpointType) {
        requireNonNull(checkpointType, "No checkpointType provided");
        return latestCheckpoint == null ? Optional.empty() : Optional.ofNullable(mapper.readValue(latestCheckpoint, checkpointType));
    }

    /**
     * @return a checkpoint a throttled heartbeat has not written yet, as JSON; null when there is none
     */
    synchronized String pendingCheckpoint() {
        return pendingCheckpoint;
    }

    /**
     * @return true once a heartbeat found the lease taken over or fenced
     */
    synchronized boolean isLeaseLost() {
        return lost;
    }

    private ActivityLeaseLostException leaseLost() {
        return new ActivityLeaseLostException("Attempt " + attempt + " of step '" + stepId + "' of workflow " + workflowType.name() + "/" + workflowId +
                                              " has lost its lease: it timed out, or another attempt has started");
    }
}
