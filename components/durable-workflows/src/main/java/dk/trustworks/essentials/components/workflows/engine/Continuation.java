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

package dk.trustworks.essentials.components.workflows.engine;

import dk.trustworks.essentials.components.workflows.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * What {@link TransitionLoop#continueAsNew} did: the start of the next generation and one transition per signal carried
 * over from the closed one. A carried signal can make that generation continue as new too, so the transitions may span
 * several generations.
 *
 * @param generation  the newest generation, the one the instance is in now
 * @param transitions every transition, in the order they ran; the first is a {@link Fact.Started}
 * @param <STATE>     the definition's state type
 */
public record Continuation<STATE>(int generation, List<TransitionResult<STATE>> transitions) {
    public Continuation {
        transitions = List.copyOf(requireNonNull(transitions, "No transitions provided"));
        requireTrue(!transitions.isEmpty(), "A continuation has at least the start of the next generation");
    }

    /**
     * The transitions of the newest {@link #generation()} as one result: its whole history so far in
     * {@link TransitionResult#appended()}, the recorded and dropped effects of all of them, and the state and view after
     * the last one.
     */
    public TransitionResult<STATE> lastGeneration() {
        var appended = new ArrayList<HistoryEvent>();
        var recorded = new ArrayList<Effect>();
        var dropped = new ArrayList<Effect>();
        var first = transitions.getFirst();
        for (var transition : transitions) {
            if (transition.fact() instanceof Fact.Started) {
                first = transition;
                appended.clear();
                recorded.clear();
                dropped.clear();
            }
            appended.addAll(transition.appended());
            recorded.addAll(transition.recorded());
            dropped.addAll(transition.dropped());
        }
        var last = transitions.getLast();
        return new TransitionResult<>(first.fact(), first.at(), appended, recorded, dropped, last.state(), last.view());
    }
}
