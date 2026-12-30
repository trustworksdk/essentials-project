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
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;

import java.util.*;

/**
 * The check an upgrade (and the resume of a diverged instance) runs before it commits: the mapped history's facts are
 * replayed, in order and with their recorded times, through the target version in an in-memory
 * {@link TransitionLoop}, and after every fact the effects the target version asks for must be the effects the history
 * recorded after that fact (G73):
 * <ul>
 *     <li>a fact the target version would ignore (a result for a step it never asked for, a timer it never started)
 *     is a divergence;</li>
 *     <li>a divergence of the replayed transition itself (another request for a recorded step, a request no activity
 *     handles) is a divergence;</li>
 *     <li>an effect the target asks for that the history lacks, or one the history has that the target no longer asks
 *     for, is a divergence. Effects are compared as a set per fact: scheduled steps by id and request
 *     ({@link RequestEquality}), timers by id, {@code Complete} by result, {@code Fail} by kind.</li>
 * </ul>
 * For a diverged instance the fact that diverged is the exception: the history recorded no effects for it, so the
 * target version's effects for it are not compared but returned, to be appended with the upgrade or resume.
 * Engine records (attempts, ignored facts, the divergence itself, a {@link WorkflowFailed#byEngine} failure) are not
 * compared.
 * <p>
 * A shadow run from a live instance (phase 8) runs the same check fact by fact through {@link #mismatch}, so its
 * pre-deploy divergence check and an upgrade agree on what contradicts a history.
 */
public final class UpgradeReplay {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UpgradeReplay.class);

    /**
     * @param newEvents       the effects decided again for the fact that diverged (a diverged instance only)
     * @param announcedEvents the effects the version asks for on the closing {@code UpgradeAnnounced} (an upgrade only)
     */
    record Result(String refusal, List<HistoryEvent> newEvents, List<HistoryEvent> announcedEvents) {
    }

    private UpgradeReplay() {
    }

    static Result replay(WorkflowDefinition<?, ?> definition, WorkflowId id, List<HistoryEvent> mapped, ActivityTypeResolver activityTypes,
                         RequestEquality equality, boolean diverged, boolean announced, int generation) {
        var loop = new TransitionLoop(new InMemoryHistoryStore(), activityTypes, equality).generation(generation);
        var store = loop.store();
        var name = definition.type().name();
        var version = "version " + definition.type().version();
        var divergingFact = diverged ? lastDivergingFact(mapped) : -1;
        var newEvents = new ArrayList<HistoryEvent>();
        var announcedEvents = new ArrayList<HistoryEvent>();
        // the closing UpgradeAnnounced of an upgrade: decided anew, so only checked for a divergence (G145)
        var announcedFact = announced ? mapped.size() - 1 : -1;
        if (announced && !(mapped.getLast() instanceof UpgradeAnnounced)) {
            throw new IllegalArgumentException("An upgrade's replay must end with UpgradeAnnounced");
        }
        for (int i = 0; i < mapped.size(); i++) {
            if (!(mapped.get(i) instanceof FactEvent fact)) {
                continue;
            }
            TransitionResult<?> result;
            try {
                result = loop.transition(definition, id, fact.fact(), fact.at(), store.load(name, id), FactDetails.of(fact));
            } catch (RuntimeException e) {
                // every reader sees the reason, and the exception's message may hold payload values (G124)
                var failed = version + " failed while replaying " + describe(fact);
                log.debug("Workflow {}/{}: {}", name, id, failed, e);
                return refused(failed + ": " + e.getClass().getName());
            }
            var mismatch = mismatch(mapped, i, result, equality, version, i == divergingFact || i == announcedFact);
            if (mismatch != null) {
                return refused(mismatch);
            }
            if (i == divergingFact) {
                newEvents.addAll(result.appended().subList(1, result.appended().size()));
            } else if (i == announcedFact) {
                if (TransitionLoop.continuedAsNew(result).isPresent()) {
                    return refused(version + " continues as new on " + describe(fact) + ", which an upgrade does not allow");
                }
                announcedEvents.addAll(result.appended().subList(1, result.appended().size()));
            }
        }
        return new Result(null, newEvents, announcedEvents);
    }

    /**
     * Checks one replayed fact against the history it was read from (phase 8, a shadow run from a live instance): the
     * transition that replayed the fact at {@code factIndex} of {@code mapped} must not have ignored it, must not have
     * diverged, and must have asked for the effects the history recorded after that fact (compared as {@link #replay}
     * does).
     *
     * @param mapped    the history read through its upgrades ({@link UpgradedHistory#map})
     * @param factIndex the index in {@code mapped} of the {@link FactEvent} {@code result} replayed
     * @param result    the replayed transition
     * @param equality  how requests are compared
     * @param version   how the replaying version is named in the reason, e.g. {@code "version 2"}
     * @return null when the replayed transition matches the history, else why it does not
     */
    public static String mismatch(List<HistoryEvent> mapped, int factIndex, TransitionResult<?> result, RequestEquality equality, String version) {
        return mismatch(mapped, factIndex, result, equality, version, false);
    }

    private static String mismatch(List<HistoryEvent> mapped, int factIndex, TransitionResult<?> result, RequestEquality equality, String version,
                                   boolean divergingFact) {
        var fact = mapped.get(factIndex);
        if (result.ignored()) {
            return version + " does not expect " + describe(fact) + " at that point of the history: " +
                   ((FactIgnored) result.appended().getFirst()).reason();
        }
        var replayed = result.appended().subList(1, result.appended().size());
        var divergence = replayed.stream().filter(WorkflowDiverged.class::isInstance).map(WorkflowDiverged.class::cast).findFirst();
        if (divergence.isPresent()) {
            return version + " diverges at " + describe(fact) + ": " + divergence.get().reason();
        }
        if (divergingFact) {
            return null;
        }
        var mismatch = compare(effectsAfter(mapped, factIndex), replayed, equality, version);
        return mismatch == null ? null : "after " + describe(fact) + ", " + mismatch;
    }

    private static Result refused(String reason) {
        return new Result(reason, List.of(), List.of());
    }

    /** @return the index of the fact that the last {@link WorkflowDiverged} answered; -1 when there is none */
    static int lastDivergingFact(List<HistoryEvent> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i) instanceof WorkflowDiverged) {
                for (int j = i - 1; j >= 0; j--) {
                    if (history.get(j) instanceof FactEvent) {
                        return j;
                    }
                }
                return -1;
            }
        }
        return -1;
    }

    private static List<HistoryEvent> effectsAfter(List<HistoryEvent> history, int fact) {
        var effects = new ArrayList<HistoryEvent>();
        for (int j = fact + 1; j < history.size() && !(history.get(j) instanceof FactEvent); j++) {
            var event = history.get(j);
            // a record the engine wrote itself, not decide (phase 9: a WorkflowFailed for a limit breach), is not compared
            if (isEffect(event) && !(event instanceof WorkflowFailed failed && failed.byEngine())) {
                effects.add(event);
            }
        }
        return effects;
    }

    private static boolean isEffect(HistoryEvent event) {
        return event instanceof ActivityScheduled || event instanceof TimerStarted || event instanceof TimerCancelled ||
               event instanceof WorkflowCompleted || event instanceof WorkflowFailed;
    }

    private static String compare(List<HistoryEvent> recorded, List<HistoryEvent> replayed, RequestEquality equality, String version) {
        var left = new ArrayList<>(recorded);
        for (var event : replayed) {
            if (!isEffect(event)) {
                continue;
            }
            var match = left.stream().filter(r -> same(r, event, equality)).findFirst();
            if (match.isEmpty()) {
                log.debug("{} asks for {}; recorded effects not yet matched: {}", version, event, left);
                return version + " asks for " + describe(event) + ", " + howTheHistoryDiffers(event, left);
            }
            left.remove(match.get());
        }
        if (!left.isEmpty()) {
            log.debug("{} no longer asks for these recorded effects: {}", version, left);
            return "the history has " + describe(left.getFirst()) + ", which " + version + " no longer asks for";
        }
        return null;
    }

    /**
     * The end of the reason for an effect that matches none of {@code left}. An effect recorded with another payload is
     * told apart from a missing one, because the reason names payload types and the two types may be equal
     */
    private static String howTheHistoryDiffers(HistoryEvent asked, List<HistoryEvent> left) {
        for (var recorded : left) {
            if (asked instanceof ActivityScheduled a && recorded instanceof ActivityScheduled r && a.step().equals(r.step())) {
                return "but the history has that step with a different request of type " + typeName(r.request());
            }
            if (asked instanceof WorkflowCompleted && recorded instanceof WorkflowCompleted) {
                return "but the history has a different one: " + describe(recorded);
            }
        }
        return "which the history does not have";
    }

    /**
     * @return how a reason or an exception message names {@code payload}: its class name, or "null"
     */
    public static String typeName(Object payload) {
        return payload == null ? "null" : payload.getClass().getName();
    }

    private static boolean same(HistoryEvent recorded, HistoryEvent replayed, RequestEquality equality) {
        return switch (recorded) {
            case ActivityScheduled r when replayed instanceof ActivityScheduled p -> r.step().equals(p.step()) && equality.equal(r.request(), p.request());
            case TimerStarted r when replayed instanceof TimerStarted p -> r.timer().equals(p.timer());
            case TimerCancelled r when replayed instanceof TimerCancelled p -> r.timer().equals(p.timer());
            case WorkflowCompleted r when replayed instanceof WorkflowCompleted p -> equality.equal(r.result(), p.result());
            case WorkflowFailed ignored when replayed instanceof WorkflowFailed -> true;
            default -> false;
        };
    }

    /**
     * @return how a reason names {@code event}, e.g. "the result of step 'reserve'". A reader without the payload role
     * sees reasons, so no payload value is in it: a request, a workflow result and a signal are named by their type, the
     * input and a step's result not at all
     */
    public static String describe(HistoryEvent event) {
        return switch (event) {
            case WorkflowStarted ignored -> "the start";
            case HistoryEvent.ActivityCompleted e -> "the result of step '" + e.step() + "'";
            case HistoryEvent.ActivityFailed e -> "the failure of step '" + e.step() + "'";
            case HistoryEvent.TimerFired e -> "timer '" + e.timer() + "' firing";
            case HistoryEvent.SignalReceived e -> "signal " + (e.signal() == null ? "null" : e.signal().getClass().getSimpleName());
            case HistoryEvent.CancelRequested ignored -> "the cancel request";
            case HistoryEvent.UpgradeAnnounced e -> "the upgrade from version " + e.from().version() + " to " + e.to().version();
            case ActivityScheduled e -> "step '" + e.step() + "' with a request of type " + typeName(e.request());
            case TimerStarted e -> "timer '" + e.timer() + "'";
            case TimerCancelled e -> "cancelling timer '" + e.timer() + "'";
            case WorkflowCompleted e -> e.result() == null ? "completion without a result" : "completion with a result of type " + e.result().getClass().getName();
            case WorkflowFailed e -> "failure '" + e.reason() + "'";
            default -> event.getClass().getSimpleName();
        };
    }
}
