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

import java.time.Instant;
import java.util.List;

/**
 * A workflow definition: a pure Decider whose commands are the {@link Fact}s the workflow observes.
 * <p>
 * Both methods must be pure. They receive time only as {@code at}, the timestamp of the transition, never through a
 * clock call, and they must not call services, repositories or anything else with a side effect: side effects belong
 * in activities. A definition may hold only final fields of value types (checked at registration).
 *
 * @param <INPUT> the input the workflow is started with
 * @param <STATE> the state folded from the history
 */
public interface WorkflowDefinition<INPUT, STATE> {
    /**
     * @return the workflow type's name and the version this class implements
     */
    WorkflowType type();

    STATE initialState(INPUT input);

    /**
     * The state the engine starts an instance with. The default ignores the id; a definition that needs the id in its
     * state (the step DSL's {@code StepContext.workflowId()} and its seeded {@code random()}) overrides this one.
     *
     * @param id    the instance's id
     * @param input the input the instance is started with
     */
    default STATE initialState(WorkflowId id, INPUT input) {
        return initialState(input);
    }

    /**
     * Fold a fact into the state. Pure.
     */
    STATE evolve(STATE state, Fact fact, Instant at);

    /**
     * Given the state after a fact, what should happen next. Pure.
     */
    List<Effect> decide(STATE state, Fact fact, Instant at);

    /**
     * Whether the engine may keep this definition's state in a history snapshot (phase 8), so a transition folds only
     * the entries after the snapshot. Off by default: a snapshot holds what {@link #evolve} computed when it was taken,
     * so a later deployment that changes {@code evolve} or the state class without a new version would continue from
     * the old state, where folding the full history would use the new code. Turn it on only for a state that is a plain
     * record of facts, which JSON writes and reads back exactly (a state that does not is not snapshotted). A
     * {@link dk.trustworks.essentials.components.workflows.dsl.StepWorkflow}'s state, its step journal, is the
     * engine's own and always snapshotted.
     *
     * @return true when the state may be snapshotted
     */
    default boolean snapshotState() {
        return false;
    }

    /**
     * The signals in {@code state} that the definition has received but not acted on yet, oldest first. When a generation
     * ends with {@link Effect.ContinueAsNew}, the engine delivers them again to the next generation, right after its
     * start. Pure. Empty by default: {@link #decide} is called for every signal when it arrives, so a definition that
     * keeps a signal for later either returns it here or puts it in the input it continues with; the engine carries
     * nothing else over. A {@link dk.trustworks.essentials.components.workflows.dsl.StepWorkflow} returns the signals no
     * {@code awaitSignal} of its run took.
     * <p>
     * Return the payloads as they were received: the engine finds the signal id of each one by comparing it with the
     * received signals, and delivers a payload that equals none of them without an id.
     *
     * @param state the state after the transition that continued as new
     * @return the signals to deliver to the next generation
     */
    default List<Object> unconsumedSignals(STATE state) {
        return List.of();
    }

    /**
     * The signal types this definition handles (phase 9). Used only by the admin API, which reads a signal sent as JSON
     * with a type name: it accepts only a type some registered version of the workflow type lists here (or one the
     * application allows explicitly), so a caller can never make the server load an arbitrary class. The engine itself
     * accepts any signal object. Empty by default: signals cannot then be sent through the admin API.
     *
     * @return the signal classes {@link #decide} handles
     */
    default java.util.Set<Class<?>> signalTypes() {
        return java.util.Set.of();
    }
}
