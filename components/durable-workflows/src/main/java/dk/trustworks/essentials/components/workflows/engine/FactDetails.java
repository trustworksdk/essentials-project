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

import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;

import java.util.List;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * What the engine records with a fact but the definition does not see: {@code evolve} and {@code decide} get the
 * {@link dk.trustworks.essentials.components.workflows.Fact} alone.
 *
 * @param businessKey       for a start: the optional business key, or {@code null}
 * @param previousSignalIds for the start of a generation after a {@code continueAsNew}: the signal ids handed
 *                          on to it, recorded as {@link WorkflowStarted#previousSignalIds()}; empty otherwise
 * @param signalId          for a signal: the optional id its sender gave it, or {@code null}
 * @param signalAccepted    for a signal: true when the engine has accepted this very signal before, so its id being
 *                          known already does not make it a redelivery: a signal carried over by a
 *                          {@code continueAsNew}, or a recorded one that is replayed
 * @param answeredAttempt   for a step's result given from outside ({@code completeActivity} or {@code failActivity}): the
 *                          attempt its token names, recorded as {@link FactIgnored#attempt()} when the result is
 *                          ignored; {@code null} otherwise
 */
public record FactDetails(String businessKey, List<String> previousSignalIds, String signalId, boolean signalAccepted, Integer answeredAttempt) {
    /**
     * The maximum length of a signal id a sender gives, in {@code char}s ({@link String#length()}); {@link #ofSignal}
     * refuses a longer one. Every id a generation received is written into the next generation's
     * {@link WorkflowStarted#previousSignalIds()}, which no payload limit measures (G156).
     */
    public static final int MAX_SIGNAL_ID_LENGTH = 256;

    private static final FactDetails NONE = new FactDetails(null, List.of(), null, false, null);

    public FactDetails {
        previousSignalIds = List.copyOf(requireNonNull(previousSignalIds, "No previousSignalIds provided"));
        requireTrue(signalId == null || !signalId.isBlank(), "A signal id must not be blank");
    }

    public static FactDetails none() {
        return NONE;
    }

    /**
     * @param businessKey the optional business key, or {@code null}
     */
    public static FactDetails ofStart(String businessKey) {
        return businessKey == null ? NONE : new FactDetails(businessKey, List.of(), null, false, null);
    }

    /**
     * A signal as its sender delivers it. The length is checked here and not in the constructor, so a recorded signal is
     * replayed ({@link #of(FactEvent)}) whatever the length of its id.
     *
     * @param signalId the optional signal id, or {@code null}
     * @throws IllegalArgumentException when {@code signalId} is blank or longer than {@link #MAX_SIGNAL_ID_LENGTH}
     */
    public static FactDetails ofSignal(String signalId) {
        if (signalId == null) {
            return NONE;
        }
        requireTrue(signalId.length() <= MAX_SIGNAL_ID_LENGTH,
                    "A signal id must be at most " + MAX_SIGNAL_ID_LENGTH + " characters long, but this one has " + signalId.length());
        return new FactDetails(null, List.of(), signalId, false, null);
    }

    /**
     * A step's result given from outside.
     *
     * @param attempt the attempt the answer's token names
     */
    public static FactDetails ofOutsideAnswer(int attempt) {
        return new FactDetails(null, List.of(), null, false, attempt);
    }

    /**
     * @return the details {@code event} was recorded with, so running its fact again records them again; a signal is
     * {@link #signalAccepted()}
     */
    public static FactDetails of(FactEvent event) {
        return switch (requireNonNull(event, "No event provided")) {
            case WorkflowStarted started -> new FactDetails(started.businessKey(), started.previousSignalIds(), null, false, null);
            case SignalReceived signal -> new FactDetails(null, List.of(), signal.signalId(), true, null);
            default -> NONE;
        };
    }
}
