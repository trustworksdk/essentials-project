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

package dk.trustworks.essentials.components.workflows.shadow;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.persistence.WorkflowJson;
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * Applies an upgrade to a copy of a live instance's history in memory, through the engine's own upgrade transition
 * ({@code TransitionLoop.upgrade}): the same refusals, replay check, step id map and payload conversion as
 * {@code DurableWorkflows.upgrade}, and nothing written. Used by {@link ShadowRun#upgrade} and by
 * {@code DurableWorkflows.checkUpgradeAll}, so a preview and a check judge the replay as the upgrade they predict does.
 * <p>
 * What it cannot see: the engine's limits (such as {@code maxHistoryEvents} and {@code maxPayloadBytes}; the real
 * upgrade enforces them), a change committed to the instance after its history was read, an activity attempt that starts
 * afterwards (the upgrade is then refused with {@code retryLater}), and an upgrade that is no longer registered when the
 * real one runs.
 */
public final class UpgradePreview {
    /** The equality the persistent engine and an upgrade compare requests with (G4, G114) */
    static final RequestEquality ENGINE_EQUALITY = RequestEquality.json(WorkflowJson.mapper());

    private UpgradePreview() {
    }

    /**
     * The outcome of a preview
     *
     * @param history the upgraded history, or the history as given when the upgrade was refused
     * @param refusal the refusal the real upgrade would throw; empty when it would succeed
     */
    public record Outcome(List<HistoryEvent> history, Optional<WorkflowUpgradeRefusedException> refusal) {
        public Outcome {
            history = List.copyOf(history);
            requireNonNull(refusal, "No refusal provided");
        }

        public boolean refused() {
            return refusal.isPresent();
        }
    }

    /**
     * @param to         the definition of the version the upgrade leads to
     * @param upgrade    the upgrade from the version the history runs
     * @param id         the instance
     * @param generation the generation the history belongs to
     * @param history    the generation's history as stored (not mapped through its upgrades); not empty
     */
    public static Outcome apply(WorkflowDefinition<?, ?> to, WorkflowUpgrade upgrade, WorkflowId id, int generation, List<HistoryEvent> history) {
        requireNonNull(to, "No definition provided");
        requireNonNull(upgrade, "No upgrade provided");
        requireNonNull(id, "No id provided");
        requireNonNull(history, "No history provided");
        requireFalse(history.isEmpty(), "The history of workflow " + id + " is empty; there is nothing to upgrade");
        var name = to.type().name();
        var store = new InMemoryHistoryStore().generation(generation);
        store.append(name, id, 0, history);
        var upgrading = new TransitionLoop(store, ActivityTypeResolver.anyRequest(), ENGINE_EQUALITY).generation(generation);
        try {
            upgrading.upgrade(to, upgrade, id, history.getLast().at(), store.load(name, id));
        } catch (WorkflowUpgradeRefusedException e) {
            return new Outcome(history, Optional.of(e));
        }
        return new Outcome(store.load(name, id), Optional.empty());
    }
}
