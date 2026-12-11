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
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.ActivityScheduled;
import dk.trustworks.essentials.components.workflows.persistence.WorkflowSnapshots;

import java.time.*;
import java.util.*;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * The phase 1 shadow runner: {@link TransitionLoop} over an {@link InMemoryHistoryStore}, with stubs and a virtual
 * clock. See {@link ShadowRun} for how a run proceeds.
 */
final class DefaultShadowRun implements ShadowRun {
    private static final WorkflowId SHADOW_ID = WorkflowId.of("shadow-run");

    private record ScriptedSignal(Duration after, Object signal) {
    }

    private final WorkflowDefinition<?, ?>                         definition;
    private final LinkedHashMap<Class<?>, Function<Object, ?>> stubs   = new LinkedHashMap<>();
    private final List<ScriptedSignal>                             signals = new ArrayList<>();
    private       Object                                           input;
    private       boolean                                          inputGiven;
    private       boolean                                          strict  = true;
    private       Instant                                          start   = Instant.EPOCH;
    private       WorkflowId                                       id      = SHADOW_ID;

    DefaultShadowRun(WorkflowDefinition<?, ?> definition) {
        this.definition = requireNonNull(definition, "No definition provided");
    }

    @Override
    public ShadowRun input(Object input) {
        this.input = input;
        this.inputGiven = true;
        return this;
    }

    @Override
    public ShadowRun workflowId(WorkflowId workflowId) {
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
        requireNonNull(after, "No after provided");
        requireFalse(after.isNegative(), "after must not be negative");
        signals.add(new ScriptedSignal(after, signal));
        return this;
    }

    @Override
    public ShadowRun startingAt(Instant start) {
        this.start = requireNonNull(start, "No start provided");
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
        return new Execution().run();
    }

    /**
     * One run's mutable state, so a configured {@link ShadowRun} can be run more than once.
     */
    private final class Execution {
        private       TransitionLoop             loop      = TransitionLoop.inMemory();
        private       HistorySnapshot            snapshot;
        private final List<TraceEntry>           trace     = new ArrayList<>();
        private final List<StepId>               unstubbed = new ArrayList<>();
        private final ArrayDeque<ActivityScheduled> toRun  = new ArrayDeque<>();
        private final List<ScriptedSignal>       script    = signals.stream().sorted(Comparator.comparing(ScriptedSignal::after)).toList();
        private       int                        nextSignal;
        private       int                        transitions;
        private       Instant                    now       = start;
        private       HistoryView                view;

        ShadowRunResult run() {
            transition(new Fact.Started(input));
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
                    transition(new Fact.SignalReceived(signal.signal()));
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

        private void transition(Fact fact) {
            if (++transitions > MAX_TRANSITIONS) {
                throw new IllegalStateException("Shadow run of " + definition.type() + " exceeded " + MAX_TRANSITIONS + " transitions at virtual time " + now);
            }
            var full = loop.store().load(definition.type().name(), id);
            List<HistoryEvent> history = snapshot != null
                                         ? new SnapshottedHistory(snapshot, full.subList(snapshot.size(), full.size()), () -> full)
                                         : full;
            TransitionResult<?> result = loop.transition(definition, id, fact, now, history);
            if (snapshotEvery > 0 && result.view().size() - (snapshot == null ? 0 : snapshot.size()) >= snapshotEvery) {
                WorkflowSnapshots.encode(definition, result.view(), result.state(), HistorySnapshot.upgradesIn(loop.store().load(definition.type().name(), id), 0))
                                 .flatMap(WorkflowSnapshots::decode)
                                 .ifPresent(taken -> snapshot = taken);
            }
            view = result.view();
            trace.add(new TraceEntry(now, fact, result.recorded()));
            if (TransitionLoop.continuedAsNew(result).isPresent()) {
                // phase 8: the next generation starts at once; the closed generation's open steps are abandoned
                var businessKey = view.businessKey().orElse(null);
                var started = loop.continueAsNew(definition, id, result, businessKey);
                loop = loop.generation(loop.generation() + 1);
                snapshot = null;
                toRun.clear();
                view = started.view();
                trace.add(new TraceEntry(now, started.fact(), started.recorded()));
                result = started;
            }
            result.appended().stream()
                  .filter(ActivityScheduled.class::isInstance)
                  .map(ActivityScheduled.class::cast)
                  .forEach(toRun::add);
        }

        private ShadowRunResult result() {
            ShadowOutcome outcome = switch (view.status()) {
                case COMPLETED -> new ShadowOutcome.Completed(view.result().orElse(null));
                case FAILED -> new ShadowOutcome.Failed(view.stopReason().orElse(null));
                case DIVERGED -> new ShadowOutcome.Diverged(view.stopReason().orElse(null));
                default -> new ShadowOutcome.Waiting();
            };
            return new ShadowRunResult(outcome, trace, unstubbed, loop.state(definition, id).orElse(null));
        }
    }
}
