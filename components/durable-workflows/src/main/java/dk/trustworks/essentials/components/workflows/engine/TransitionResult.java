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

import java.time.Instant;
import java.util.List;

/**
 * What one transition did.
 *
 * @param fact     the fact the transition was run for
 * @param at       the transition's timestamp
 * @param appended the history entries appended, the fact's entry (or its {@link HistoryEvent.FactIgnored}) first
 * @param recorded the effects {@code decide} asked for that were recorded
 * @param dropped  re-issued effects dropped as no-ops: a step already scheduled with an equal request, a timer that
 *                 is already pending, a cancel of a timer that is not pending
 * @param state    the definition's state after the transition (unchanged when the fact was ignored)
 * @param view     the engine's view of the instance after the transition
 * @param <STATE>  the definition's state type
 */
public record TransitionResult<STATE>(Fact fact,
                                      Instant at,
                                      List<HistoryEvent> appended,
                                      List<Effect> recorded,
                                      List<Effect> dropped,
                                      STATE state,
                                      HistoryView view) {
    public TransitionResult {
        appended = List.copyOf(appended);
        recorded = List.copyOf(recorded);
        dropped = List.copyOf(dropped);
    }

    /**
     * @return true when the fact was recorded as ignored and neither folded nor decided
     */
    public boolean ignored() {
        return !appended.isEmpty() && appended.getFirst() instanceof HistoryEvent.FactIgnored;
    }
}
