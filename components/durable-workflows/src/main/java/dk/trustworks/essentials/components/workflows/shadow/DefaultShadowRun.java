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
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.persistence.*;
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.time.*;
import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * The shadow runner: {@link TransitionLoop} over an {@link InMemoryHistoryStore}, with stubs and a virtual clock; from
 * a live instance (phase 8) it first replays the instance's history. See {@link ShadowRun} for how a run proceeds.
 */
final class DefaultShadowRun implements ShadowRun {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DefaultShadowRun.class);

    private static final WorkflowId SHADOW_ID = WorkflowId.of("shadow-run");

    private record ScriptedSignal(Duration after, Object signal, FactDetails details) {
    }

    private final WorkflowDefinition<?, ?>                         definition;
    private final LinkedHashMap<Class<?>, Function<Object, ?>> stubs   = new LinkedHashMap<>();
    private final List<ScriptedSignal>                             signals = new ArrayList<>();
    private       Object                                           input;
    private       boolean                                          inputGiven;
    private       boolean                                          strict  = true;
    private       Instant                                          start   = Instant.EPOCH;
    private       WorkflowId                                       id      = SHADOW_ID;
    private       boolean                                          startGiven;
    /** From a live instance: the generation's history as stored; null for a run from an input */
    private final List<HistoryEvent>                               seed;
    /**
     * Decision G114: the replay compares requests the way the persistent engine and an upgrade do ({@code RequestEquality.json}
     * over the history mapper), so a shadow never reports a divergence an upgrade would not
     */
    private static final RequestEquality                           ENGINE_EQUALITY = UpgradePreview.ENGINE_EQUALITY;
    private final int                                              generation;

    DefaultShadowRun(WorkflowDefinition<?, ?> definition) {
        this.definition = requireNonNull(definition, "No definition provided");
        this.seed = null;
        this.generation = 0;
    }

    DefaultShadowRun(WorkflowDefinition<?, ?> definition, WorkflowId id, int generation, List<HistoryEvent> history) {
        this.definition = requireNonNull(definition, "No definition provided");
        this.id = requireNonNull(id, "No id provided");
        requireNonNull(history, "No history provided");
        if (generation < 0) {
            throw new IllegalArgumentException("Generation " + generation + " is negative");
        }
        if (history.isEmpty() || !(history.getFirst() instanceof WorkflowStarted started)) {
            throw new IllegalArgumentException("The history of workflow " + definition.type().name() + "/" + id + " is empty or does not start with WorkflowStarted");
        }
        if (!started.type().name().equals(definition.type().name())) {
            throw new IllegalArgumentException("The history of workflow " + started.type().name() + "/" + id + " cannot be shadowed with a definition of " +
                                               definition.type().name());
        }
        this.seed = List.copyOf(history);
        this.generation = generation;
        this.start = history.getLast().at();
        this.inputGiven = true;
    }

    @Override
    public ShadowRun input(Object input) {
        if (seed != null) {
            throw new IllegalStateException("A shadow run from workflow " + definition.type().name() + "/" + id +
                                            " continues from its history, which records its input; input(...) is not taken");
        }
        this.input = input;
        this.inputGiven = true;
        return this;
    }

    @Override
    public ShadowRun workflowId(WorkflowId workflowId) {
        if (seed != null) {
            throw new IllegalStateException("A shadow run from a live instance runs under the instance's id " + id);
        }
        this.id = requireNonNull(workflowId, "No workflowId provided");
        return this;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <REQ> ShadowRun stub(Class<REQ> requestType, Function<? super REQ, ?> result) {
        requireNonNull(requestType, "No requestType provided");
        requireNonNull(result, "No result function provided");
        stubs.remove(requestType);
        stubs.put(requestType, (Function<Object, ?>) result);
        return this;
    }

    @Override
    public ShadowRun signal(Duration after, Object signal) {
        return signal(after, signal, FactDetails.none());
    }

    @Override
    public ShadowRun signal(Duration after, Object signal, String signalId) {
        return signal(after, signal, FactDetails.ofSignal(requireNonNull(signalId, "No signalId provided")));
    }

    private ShadowRun signal(Duration after, Object signal, FactDetails details) {
        requireNonNull(after, "No after provided");
        requireFalse(after.isNegative(), "after must not be negative");
        signals.add(new ScriptedSignal(after, signal, details));
        return this;
    }

    @Override
    public ShadowRun startingAt(Instant start) {
        this.start = requireNonNull(start, "No start provided");
        this.startGiven = true;
        return this;
    }

    @Override
    public ShadowRun strict() {
        strict = true;
        return this;
    }

    @Override
    public ShadowRun snapshotEvery(int entries) {
        requireTrue(entries >= 0, "entries must be 0 (no snapshots) or higher");
        snapshotEvery = entries;
        return this;
    }

    private WorkflowUpgrade upgrade;

    @Override
    public ShadowRun upgrade(WorkflowUpgrade upgrade) {
        requireNonNull(upgrade, "No upgrade provided");
        if (seed == null) {
            throw new IllegalStateException("Only a shadow run from a live instance can preview an upgrade; workflow " + definition.type().name() +
                                            " runs from an input");
        }
        if (!upgrade.to().equals(definition.type())) {
            throw new IllegalArgumentException("Upgrade " + upgrade.from() + " -> " + upgrade.to() + " does not lead to the shadowed definition " + definition.type());
        }
        this.upgrade = upgrade;
        return this;
    }

    @Override
    public ShadowRun lenient() {
        strict = false;
        return this;
    }

    private int snapshotEvery;

    @Override
    public ShadowRunResult run() {
        if (!inputGiven) {
            throw new IllegalStateException("No input given: call input(...) before run()");
        }
        if (seed != null && startGiven && start.isBefore(seed.getLast().at())) {
            throw new IllegalStateException("startingAt(" + start + ") is before the last entry of the history of workflow " + definition.type().name() +
                                            "/" + id + " at " + seed.getLast().at());
        }
        return new Execution().run();
    }

    /**
     * One run's mutable state, so a configured {@link ShadowRun} can be run more than once.
     */
    private final class Execution {
        // a live shadow (G114) runs its loop, the double run included, with the engine's request equality
        private       TransitionLoop             loop      = (seed == null ? TransitionLoop.inMemory()
                                                                            : new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), ENGINE_EQUALITY,
                                                                                                 DeterminismVerification.always())).generation(generation);
        private       HistorySnapshot            snapshot;
        private final List<TraceEntry>           trace     = new ArrayList<>();
        private final List<StepId>               unstubbed = new ArrayList<>();
        private final ArrayDeque<ActivityScheduled> toRun  = new ArrayDeque<>();
        private final List<ScriptedSignal>       script    = signals.stream().sorted(Comparator.comparing(ScriptedSignal::after)).toList();
        private       int                        nextSignal;
        private       int                        transitions;
        private       Instant                    now       = start;
        private       HistoryView                view;
        private       int                        replayed;
        private       String                     divergence;
        private       List<HistoryEvent>         history   = seed;

        ShadowRunResult run() {
            if (seed != null) {
                if (upgrade != null) {
                    history = upgraded();
                    if (divergence != null) {
                        return result();
                    }
                }
                replay();
                if (divergence != null || view.isStopped()) {
                    return result();
                }
                var recorded = HistoryView.of(history);
                if (recorded.isStopped()) {
                    // G110: stopped by an engine record (terminate, a divergence), not by a
                    // replayed fact; the shadow ends where the history ends and never continues past the stop
                    return stoppedAsRecorded(recorded);
                }
                view.openSteps().forEach(toRun::add);
            } else {
                transition(new Fact.Started(input));
            }
            while (true) {
                while (!toRun.isEmpty()) {
                    var scheduled = toRun.poll();
                    transition(resolve(scheduled));
                }
                if (view.isStopped()) {
                    break;
                }
                var timer = view.pendingTimers().entrySet().stream().min(Map.Entry.comparingByValue()).orElse(null);
                var signal = nextSignal < script.size() ? script.get(nextSignal) : null;
                if (timer == null && signal == null) {
                    break;
                }
                if (timer != null && (signal == null || !timer.getValue().isAfter(start.plus(signal.after())))) {
                    advanceTo(timer.getValue());
                    transition(new Fact.TimerFired(timer.getKey()));
                } else {
                    nextSignal++;
                    advanceTo(start.plus(signal.after()));
                    transition(new Fact.SignalReceived(signal.signal()), signal.details());
                }
            }
            return result();
        }

        private void advanceTo(Instant due) {
            if (due.isAfter(now)) {
                now = due;
            }
        }

        private Fact resolve(ActivityScheduled scheduled) {
            var request = scheduled.request();
            var stub = stubFor(request.getClass());
            if (stub == null) {
                unstubbed.add(scheduled.step());
                if (strict) {
                    throw new UnstubbedActivityException(scheduled.step(), request.getClass(), result());
                }
                return new Fact.ActivityCompleted(scheduled.step(), new UnstubbedResult(scheduled.step(), request));
            }
            try {
                return new Fact.ActivityCompleted(scheduled.step(), stub.apply(request));
            } catch (StubFailure e) {
                return new Fact.ActivityFailed(scheduled.step(), e.toFailure());
            } catch (Exception e) {
                return new Fact.ActivityFailed(scheduled.step(), Failure.of(e));
            }
        }

        private Function<Object, ?> stubFor(Class<?> requestType) {
            var exact = stubs.get(requestType);
            if (exact != null) {
                return exact;
            }
            return stubs.entrySet().stream()
                        .filter(e -> e.getKey().isAssignableFrom(requestType))
                        .map(Map.Entry::getValue)
                        .findFirst()
                        .orElse(null);
        }

        /**
         * Replays the live history's facts, mapped through its upgrades, at their recorded times; stops at the first
         * fact whose replayed effects contradict what the history recorded after it ({@link #divergence}).
         */
        private void replay() {
            var mapped = UpgradedHistory.map(history);
            var version = "version " + definition.type().version();
            for (int i = 0; i < mapped.size(); i++) {
                if (!(mapped.get(i) instanceof FactEvent fact)) {
                    continue;
                }
                now = fact.at();
                TransitionResult<?> result;
                try {
                    result = apply(fact.fact(), FactDetails.of(fact));
                } catch (NonDeterministicWorkflowException e) {
                    // the reason stays short; the message says where the two runs differ, and TransitionLoop logs their payloads at DEBUG
                    log.debug("Shadow run of workflow {}/{} diverges: {}", definition.type(), id, e.getMessage());
                    divergence = version + " is not deterministic: replaying " + UpgradeReplay.describe(fact) + " twice, decide returned different effects";
                    return;
                } catch (RuntimeException e) {
                    // every reader sees the reason, and the exception's message may hold payload values (G124)
                    var failed = version + " failed while replaying " + UpgradeReplay.describe(fact);
                    log.debug("Shadow run of workflow {}: {}", id, failed, e);
                    divergence = failed + ": " + e.getClass().getName();
                    return;
                }
                replayed++;
                divergence = UpgradeReplay.mismatch(mapped, i, result, ENGINE_EQUALITY, version);
                if (divergence == null && TransitionLoop.continuedAsNew(result).isPresent()) {
                    divergence = version + " continues as new after " + UpgradeReplay.describe(fact) + ", which the history does not";
                }
                if (divergence != null) {
                    return;
                }
            }
            now = start;
        }

        /**
         * The live history with {@link #upgrade} applied by the engine's own upgrade transition, on an in-memory copy;
         * the seed itself when the upgrade is refused, with the refusal in {@link #divergence}
         */
        private List<HistoryEvent> upgraded() {
            var outcome = UpgradePreview.apply(definition, upgrade, id, generation, seed);
            outcome.refusal().ifPresent(refusal -> divergence = refusal.getMessage());
            return outcome.history();
        }

        /** One transition at {@link #now}, recorded in the trace; the snapshot taken when due */
        private TransitionResult<?> apply(Fact fact, FactDetails details) {
            var full = loop.store().load(definition.type().name(), id);
            List<HistoryEvent> history = snapshot != null
                                         ? new SnapshottedHistory(snapshot, full.subList(snapshot.size(), full.size()), () -> full)
                                         : full;
            TransitionResult<?> result = loop.transition(definition, id, fact, now, history, details);
            if (snapshotEvery > 0 && result.view().size() - (snapshot == null ? 0 : snapshot.size()) >= snapshotEvery) {
                WorkflowSnapshots.encode(definition, result.view(), result.state(), HistorySnapshot.upgradesIn(loop.store().load(definition.type().name(), id), 0))
                                 .flatMap(WorkflowSnapshots::decode)
                                 .ifPresent(taken -> snapshot = taken);
            }
            view = result.view();
            trace.add(new TraceEntry(now, fact, result.recorded()));
            return result;
        }

        private void transition(Fact fact) {
            transition(fact, FactDetails.none());
        }

        private void transition(Fact fact, FactDetails details) {
            if (++transitions > MAX_TRANSITIONS) {
                throw new IllegalStateException("Shadow run of " + definition.type() + " exceeded " + MAX_TRANSITIONS + " transitions at virtual time " + now);
            }
            TransitionResult<?> result = apply(fact, details);
            if (TransitionLoop.continuedAsNew(result).isPresent()) {
                // phase 8: the next generation starts at once, with the signals the closed one left unconsumed; the
                // closed generation's open steps are abandoned
                var businessKey = view.businessKey().orElse(null);
                var continuation = loop.continueAsNew(definition, id, result, businessKey);
                loop = loop.generation(continuation.generation());
                snapshot = null;
                toRun.clear();
                continuation.transitions().forEach(t -> trace.add(new TraceEntry(now, t.fact(), t.recorded())));
                result = continuation.lastGeneration();
                view = result.view();
            }
            result.appended().stream()
                  .filter(ActivityScheduled.class::isInstance)
                  .map(ActivityScheduled.class::cast)
                  .forEach(toRun::add);
        }

        private ShadowRunResult stoppedAsRecorded(HistoryView recorded) {
            var reason = recorded.stopReason().orElse(null);
            ShadowOutcome outcome = switch (recorded.status()) {
                case COMPLETED -> new ShadowOutcome.Completed(recorded.result().orElse(null));
                case FAILED -> new ShadowOutcome.Failed(reason);
                case DIVERGED -> new ShadowOutcome.Diverged(reason);
                case TERMINATED -> new ShadowOutcome.Terminated(reason);
                default -> new ShadowOutcome.Waiting();
            };
            return new ShadowRunResult(outcome, trace, unstubbed, loop.state(definition, id).orElse(null), replayed);
        }

        private ShadowRunResult result() {
            if (divergence != null) {
                Object state;
                try {
                    state = loop.state(definition, id).orElse(null);
                } catch (RuntimeException e) {
                    state = null;
                }
                return new ShadowRunResult(new ShadowOutcome.Diverged(divergence), trace, unstubbed, state, replayed);
            }
            ShadowOutcome outcome = switch (view.status()) {
                case COMPLETED -> new ShadowOutcome.Completed(view.result().orElse(null));
                case FAILED -> new ShadowOutcome.Failed(view.stopReason().orElse(null));
                case DIVERGED -> new ShadowOutcome.Diverged(view.stopReason().orElse(null));
                default -> new ShadowOutcome.Waiting();
            };
            return new ShadowRunResult(outcome, trace, unstubbed, loop.state(definition, id).orElse(null), replayed);
        }
    }
}
