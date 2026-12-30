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
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The transition loop: the one place where a fact moves an instance forward. The same loop runs under the shadow
 * runner (phase 1) and the persistent engine (phase 3); only the {@link HistoryStore} differs.
 * <p>
 * One transition:
 * <ol>
 *     <li>Load the history and fold it with {@code evolve} (the start with {@code initialState}).</li>
 *     <li>If the instance has stopped ({@code Complete}, {@code Fail}, a divergence), or the fact is stale (a result for
 *     a step that is not open, a timer that is not pending) or a signal whose id was already received (G156), record
 *     the fact as {@link FactIgnored} and stop.</li>
 *     <li>Fold the fact, then run {@code decide} with the fact's transition timestamp as {@code at}.</li>
 *     <li>Check the effects against the history: a {@code ScheduleActivity} for a step id already scheduled is dropped
 *     when the request is equal ({@link RequestEquality}) and a divergence when it differs; a request no activity
 *     handles is a divergence (G5); an effect after {@code Complete} or {@code Fail} in the same list is a divergence;
 *     {@code ContinueAsNew} is terminal like {@code Complete} and records {@link WorkflowContinuedAsNew} with the next
 *     generation (phase 8). A divergence records the fact and {@link WorkflowDiverged} only: none of the transition's
 *     effects.</li>
 *     <li>Append the fact and the effects in one {@link HistoryStore#append}.</li>
 * </ol>
 * Timers: a {@code StartTimer} for a timer that is already pending is dropped and the timer keeps its due time (a
 * restart is a {@code CancelTimer} followed by a {@code StartTimer}); a {@code CancelTimer} for a timer that is not
 * pending is dropped.
 * <p>
 * Double run (enforcement layer 3): when the {@link DeterminismVerification} applies to the workflow type, step 3 runs
 * twice on two independently folded states and the transition fails with {@link NonDeterministicWorkflowException}
 * when the two effect lists differ. {@link #inMemory()} (tests and shadow runs) always verifies.
 * <p>
 * An exception from {@code initialState}, {@code evolve} or {@code decide} propagates and nothing is appended; so does a
 * {@link WorkflowLimitExceededException} from the {@link TransitionLimits} (none for {@link #inMemory()}).
 * A {@link ConcurrentHistoryAppendException} is not retried here; the persistent engine retries (phase 3).
 * <p>
 * Generations (phase 8, decision G3): a loop reads and writes one stream generation of an instance, 0 unless
 * {@link #generation(int)} chose another. A transition that appends {@link WorkflowContinuedAsNew} closes its
 * generation; {@link #continueAsNew} then starts the next one with the new input in the caller's unit of work
 * and delivers the signals the closed one left unconsumed.
 */
public final class TransitionLoop {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TransitionLoop.class);

    private final HistoryStore         store;
    private final ActivityTypeResolver activityTypes;
    private final RequestEquality         requestEquality;
    private final DeterminismVerification determinism;
    private final TransitionLimits        limits;
    private final int                     generation;

    /**
     * A loop that does not run the double run ({@link DeterminismVerification#off()}), the production default.
     */
    public TransitionLoop(HistoryStore store, ActivityTypeResolver activityTypes, RequestEquality requestEquality) {
        this(store, activityTypes, requestEquality, DeterminismVerification.off());
    }

    public TransitionLoop(HistoryStore store, ActivityTypeResolver activityTypes, RequestEquality requestEquality,
                          DeterminismVerification determinism) {
        this(store, activityTypes, requestEquality, determinism, TransitionLimits.none());
    }

    /**
     * @param limits checked on every transition (G49): the workflow input and a signal before anything is appended, and
     *               the new activity requests, their number and a {@code Complete} result before the effects are
     *               appended
     */
    public TransitionLoop(HistoryStore store, ActivityTypeResolver activityTypes, RequestEquality requestEquality,
                          DeterminismVerification determinism, TransitionLimits limits) {
        this(store, activityTypes, requestEquality, determinism, limits, 0);
    }

    private TransitionLoop(HistoryStore store, ActivityTypeResolver activityTypes, RequestEquality requestEquality,
                           DeterminismVerification determinism, TransitionLimits limits, int generation) {
        this.limits = requireNonNull(limits, "No limits provided");
        this.store = requireNonNull(store, "No store provided");
        this.activityTypes = requireNonNull(activityTypes, "No activityTypes provided");
        this.requestEquality = requireNonNull(requestEquality, "No requestEquality provided");
        this.determinism = requireNonNull(determinism, "No determinism provided");
        this.generation = generation;
    }

    /**
     * The same loop over stream generation {@code generation} of every instance (phase 8, decision G3): its
     * {@link #store()} is this loop's store's {@link HistoryStore#generation(int)}, which counts from the instance's
     * first generation whatever generation the store addresses.
     *
     * @throws UnsupportedOperationException when the store has no generations
     */
    public TransitionLoop generation(int generation) {
        return generation == this.generation
               ? this
               : new TransitionLoop(store.generation(generation), activityTypes, requestEquality, determinism, limits, generation);
    }

    /**
     * @return the stream generation this loop reads and writes; 0 unless {@link #generation(int)} chose another
     */
    public int generation() {
        return generation;
    }

    /**
     * Starts the next generation after {@code closed} appended {@link WorkflowContinuedAsNew} (phase 8, decisions G3,
     * G9): a {@link Fact.Started} transition with the continue's input on generation
     * {@link WorkflowContinuedAsNew#nextGeneration()}, under the same definition (so the same version) and the business
     * key of the closed generation. The new generation's first {@code decide} runs here; when it asks for
     * {@code ContinueAsNew} again the generation is refused, because the instance would continue forever without
     * doing anything.
     * <p>
     * Then every signal the closed generation left unconsumed ({@link WorkflowDefinition#unconsumedSignals}) is
     * delivered to the new generation, oldest first: one {@link Fact.SignalReceived} transition each, at the time of the
     * continue. When one of them makes that generation continue as new too, the generation after it is started the same
     * way with the signals still unconsumed. When the new generation stops otherwise, in its first {@code decide} or on a
     * carried signal, the signals not yet delivered are recorded there as {@link FactIgnored}.
     * <p>
     * Signal ids (G156): the new generation's {@link WorkflowStarted#previousSignalIds()} holds every id the closed
     * generation received, the ids of the carried signals included, so a redelivery of any of them is ignored there. A
     * carried signal is delivered with its own id, and is not taken for its own redelivery. The ids the closed generation
     * was itself started with are left out, so the list does not grow with every continue; only a generation that started
     * and ended within this call hands those on too.
     *
     * @param closed      the transition of this loop's generation that appended {@link WorkflowContinuedAsNew}
     * @param businessKey the closed generation's business key, or {@code null}
     * @return the transitions that started the next generation and delivered the carried signals
     * @throws IllegalArgumentException       when {@code closed} did not continue as new
     * @throws IllegalStateException          when the next generation already has a history, its first decide continues
     *                                        as new again, or it continues as new on a carried signal without consuming
     *                                        any
     * @throws WorkflowLimitExceededException when the next generation breaks a limit, the carried signals included
     */
    public <STATE> Continuation<STATE> continueAsNew(WorkflowDefinition<?, STATE> definition, WorkflowId id, TransitionResult<?> closed, String businessKey) {
        requireNonNull(definition, "No definition provided");
        requireNonNull(id, "No id provided");
        var continued = continuedAsNew(requireNonNull(closed, "No closed transition provided"))
                .orElseThrow(() -> new IllegalArgumentException("The transition of " + definition.type() + "/" + id + " did not continue as new"));
        var type = definition.type().name();
        var transitions = new ArrayList<TransitionResult<STATE>>();
        var receivedIds = new LinkedHashSet<>(closed.view().signalIds());
        @SuppressWarnings("unchecked")
        var signals = withIds(definition.unconsumedSignals((STATE) closed.state()), closed.view(), continued.at(), () -> store.load(type, id));
        while (true) {
            var next = generation(continued.nextGeneration());
            var history = new ArrayList<>(next.store.load(type, id));
            var last = next.transition(definition, id, new Fact.Started(continued.input()), continued.at(), history,
                                       new FactDetails(businessKey, List.copyOf(receivedIds), null, false, null));
            if (continuedAsNew(last).isPresent()) {
                throw new IllegalStateException("Workflow " + definition.type() + "/" + id + " asked for ContinueAsNew again in the first decide of generation " +
                                                continued.nextGeneration() + "; a generation must do something before it continues as new");
            }
            transitions.add(last);
            int delivered = 0;
            while (delivered < signals.size() && continuedAsNew(last).isEmpty()) {
                history.addAll(last.appended());
                var signal = signals.get(delivered);
                last = next.transition(definition, id, signal.fact(), continued.at(), history, FactDetails.of(signal));
                transitions.add(last);
                delivered++;
            }
            var again = continuedAsNew(last);
            if (again.isEmpty()) {
                return new Continuation<>(next.generation, transitions);
            }
            history.addAll(last.appended());
            receivedIds.addAll(last.view().signalIds());
            var remaining = new ArrayList<>(withIds(definition.unconsumedSignals(last.state()), last.view(), again.get().at(), () -> history));
            remaining.addAll(signals.subList(delivered, signals.size()));
            if (remaining.size() >= signals.size()) {
                throw new IllegalStateException("Workflow " + definition.type() + "/" + id + " asked for ContinueAsNew again in generation " + next.generation +
                                                " on a signal carried over to it, without consuming one; it would continue as new forever");
            }
            signals = List.copyOf(remaining);
            continued = again.get();
        }
    }

    /**
     * Gives each unconsumed signal the id it was received with. The definition returns payloads only, so each one is
     * looked up among the received signals, from the newest back: of several equal ones the newest are taken to be
     * unconsumed, because {@code awaitSignal} takes the oldest first. A payload that equals no received signal gets no id.
     *
     * @param at      the time of the continue
     * @param history the closed generation's history; read only when there is an id to find
     */
    private List<HistoryEvent.SignalReceived> withIds(List<Object> unconsumed, HistoryView view, Instant at, Supplier<List<HistoryEvent>> history) {
        var received = unconsumed.isEmpty() || view.signalIds().isEmpty()
                       ? new ArrayList<HistoryEvent.SignalReceived>()
                       : new ArrayList<>(UpgradedHistory.map(history.get()).stream()
                                                        .filter(HistoryEvent.SignalReceived.class::isInstance)
                                                        .map(HistoryEvent.SignalReceived.class::cast)
                                                        .toList());
        var signals = new ArrayList<HistoryEvent.SignalReceived>();
        for (var payload : unconsumed.reversed()) {
            int match = received.size() - 1;
            while (match >= 0 && received.get(match).signal() != payload && !requestEquality.equal(received.get(match).signal(), payload)) {
                match--;
            }
            signals.add(new HistoryEvent.SignalReceived(payload, at, match < 0 ? null : received.remove(match).signalId()));
        }
        return List.copyOf(signals.reversed());
    }

    /**
     * @return the {@link WorkflowContinuedAsNew} {@code result} appended, if it continued as new
     */
    public static Optional<WorkflowContinuedAsNew> continuedAsNew(TransitionResult<?> result) {
        requireNonNull(result, "No result provided");
        return result.appended().isEmpty() || !(result.appended().getLast() instanceof WorkflowContinuedAsNew continued)
               ? Optional.empty()
               : Optional.of(continued);
    }

    /**
     * An in-memory loop for tests and shadow runs: accepts every request type, compares requests with phase 1's
     * {@link RequestEquality#typeNameAndEquals()}, and runs the double run on every transition
     * ({@link DeterminismVerification#always()}).
     */
    public static TransitionLoop inMemory() {
        return new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(),
                                  DeterminismVerification.always());
    }

    public HistoryStore store() {
        return store;
    }

    /**
     * Starts an instance: a transition with {@link Fact.Started}.
     *
     * @throws IllegalStateException when the instance already has a history (idempotent start comes in phase 3)
     */
    public <INPUT, STATE> TransitionResult<STATE> start(WorkflowDefinition<INPUT, STATE> definition, WorkflowId id, INPUT input, Instant at) {
        return transition(definition, id, new Fact.Started(input), at);
    }

    /**
     * Runs one transition for {@code fact}.
     *
     * @throws IllegalStateException    for a {@link Fact.Started} on an existing instance, or another fact on an
     *                                  instance that does not exist
     * @throws IllegalArgumentException when the instance was started with another type or version than
     *                                  {@code definition}'s
     */
    public <STATE> TransitionResult<STATE> transition(WorkflowDefinition<?, STATE> definition, WorkflowId id, Fact fact, Instant at) {
        requireNonNull(definition, "No definition provided");
        requireNonNull(id, "No id provided");
        var type = requireNonNull(definition.type(), "Definition " + definition.getClass().getName() + " returned no type");
        return transition(definition, id, fact, at, store.load(type.name(), id));
    }

    /**
     * Runs one transition for {@code fact} on a history the caller has already loaded from {@link #store()} in the
     * same unit of work, so the persistent engine reads the stream once per transition. The append still checks that
     * the history has not grown since ({@link ConcurrentHistoryAppendException}).
     *
     * @param history the instance's history as {@link HistoryStore#load} returned it
     * @throws IllegalStateException    for a {@link Fact.Started} on an existing instance, or another fact on an
     *                                  instance that does not exist
     * @throws IllegalArgumentException when the instance was started with another type or version than
     *                                  {@code definition}'s
     */
    public <STATE> TransitionResult<STATE> transition(WorkflowDefinition<?, STATE> definition, WorkflowId id, Fact fact, Instant at,
                                                      List<HistoryEvent> history) {
        return transition(definition, id, fact, at, history, FactDetails.none());
    }

    /**
     * {@link #transition(WorkflowDefinition, WorkflowId, Fact, Instant, List)} that records {@code businessKey} in the
     * {@code WorkflowStarted} of a {@link Fact.Started}; ignored for any other fact.
     *
     * @param businessKey the optional business key, or {@code null}
     */
    public <STATE> TransitionResult<STATE> transition(WorkflowDefinition<?, STATE> definition, WorkflowId id, Fact fact, Instant at,
                                                      List<HistoryEvent> history, String businessKey) {
        return transition(definition, id, fact, at, history, FactDetails.ofStart(businessKey));
    }

    /**
     * {@link #transition(WorkflowDefinition, WorkflowId, Fact, Instant, List)} that records {@code details} with a
     * {@link Fact.Started}, a {@link Fact.SignalReceived} or an ignored step result
     * ({@link FactDetails#answeredAttempt()}); ignored for any other fact. A signal whose id the instance
     * has already received ({@link HistoryView#hasReceivedSignal}) is recorded as {@link FactIgnored}, unless
     * {@link FactDetails#signalAccepted()}. A repeated answer from outside is recorded each time here: the caller checks
     * {@link HistoryView#hasIgnoredAnswer} first.
     */
    @SuppressWarnings("unchecked")
    public <STATE> TransitionResult<STATE> transition(WorkflowDefinition<?, STATE> definition, WorkflowId id, Fact fact, Instant at,
                                                      List<HistoryEvent> history, FactDetails details) {
        requireNonNull(details, "No details provided");
        requireNonNull(definition, "No definition provided");
        requireNonNull(id, "No id provided");
        requireNonNull(fact, "No fact provided");
        requireNonNull(at, "No at provided");
        requireNonNull(history, "No history provided");
        var type = requireNonNull(definition.type(), "Definition " + definition.getClass().getName() + " returned no type");

        switch (fact) {
            case Fact.Started started -> limits.checkPayload("input", type.name(), id, started.input());
            case Fact.SignalReceived signal -> limits.checkPayload("signal", type.name(), id, signal.signal());
            default -> {
            }
        }
        var view = HistoryView.of(history);
        STATE state;
        if (fact instanceof Fact.Started started) {
            if (!history.isEmpty()) {
                throw new IllegalStateException("Workflow " + type.name() + "/" + id + " is already started");
            }
            state = ((WorkflowDefinition<Object, STATE>) definition).initialState(id, started.input());
        } else {
            if (history.isEmpty()) {
                throw new IllegalStateException("Workflow " + type.name() + "/" + id + " does not exist");
            }
            var recordedType = view.type().orElseThrow();
            if (!recordedType.equals(type)) {
                throw new IllegalArgumentException("Workflow " + type.name() + "/" + id + " runs version " + recordedType.version() +
                                                   ", not the given definition's version " + type.version());
            }
            state = fold(definition, id, history);
            var ignoreReason = ignoreReason(view, fact, details);
            if (ignoreReason != null) {
                var ignored = new FactIgnored(fact, ignoreReason, at, details.answeredAttempt());
                limits.checkHistorySize(type.name(), id, history.size(), 1);
                store.append(type.name(), id, history.size(), List.of(ignored));
                view.apply(ignored);
                return new TransitionResult<>(fact, at, List.of(ignored), List.of(), List.of(), state, view);
            }
        }

        var factEvent = HistoryEvent.of(fact, type, at, details);
        view.apply(factEvent);
        state = definition.evolve(state, fact, at);
        var effects = requireNonNull(definition.decide(state, fact, at),
                                     "Definition " + definition.getClass().getName() + " returned null from decide");
        if (determinism.appliesTo(type.name())) {
            verifyDeterminism(definition, id, history, fact, at, effects);
        }

        var plan = plan(type.name(), id, view.copy(), effects, at);
        var appended = new ArrayList<HistoryEvent>();
        appended.add(factEvent);
        if (plan.divergence != null) {
            appended.add(new WorkflowDiverged(plan.divergence, at));
        } else {
            appended.addAll(plan.events);
        }
        // G104: a transition that continues as new is the way out the limit's own message points to, so it is exempt
        // (as terminate is); it closes the generation, which takes no further transition
        if (!(appended.getLast() instanceof WorkflowContinuedAsNew)) {
            limits.checkHistorySize(type.name(), id, history.size(), appended.size());
        }
        store.append(type.name(), id, history.size(), appended);
        appended.stream().skip(1).forEach(view::apply);
        return plan.divergence != null
               ? new TransitionResult<>(fact, at, appended, List.of(), List.of(), state, view)
               : new TransitionResult<>(fact, at, appended, plan.recorded, plan.dropped, state, view);
    }

    /**
     * Stops the instance at once (decision G1): appends {@link WorkflowTerminated}, runs no compensation and drops its
     * pending timers. Every later fact is recorded as ignored.
     *
     * @param history the instance's history as {@link HistoryStore#load} returned it in this unit of work
     * @return the view after the termination
     * @throws IllegalStateException when the instance does not exist or has already stopped
     */
    public HistoryView terminate(WorkflowName type, WorkflowId id, String reason, Instant at, List<HistoryEvent> history) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        requireNonNull(at, "No at provided");
        requireNonNull(history, "No history provided");
        if (history.isEmpty()) {
            throw new IllegalStateException("Workflow " + type + "/" + id + " does not exist");
        }
        var view = HistoryView.of(history);
        if (view.isStopped()) {
            throw new IllegalStateException("Workflow " + type + "/" + id + " is already " + view.status() + " and cannot be terminated");
        }
        var terminated = new WorkflowTerminated(reason, at);
        store.append(type, id, history.size(), List.of(terminated));
        view.apply(terminated);
        return view;
    }

    /**
     * Upgrades the instance to {@code to}'s version (phase 7, design *Versioning* point 3) in one append:
     * {@link TimerCancelled} for each pending timer the map drops, then {@link WorkflowUpgraded}, and, for a
     * {@code DIVERGED} instance, the effects the new version decides for the fact that diverged.
     * <p>
     * Before anything is appended, the mapped history is replayed through the new version ({@link UpgradeReplay}); a
     * divergence refuses the upgrade and nothing is appended. Pending timers and scheduled-but-unstarted steps carry
     * over under their mapped ids by the reading of the history; nothing is re-scheduled.
     *
     * @param to      the definition of the version to upgrade to
     * @param upgrade the registered upgrade, from the instance's current version to {@code to}'s
     * @param history the instance's history as {@link HistoryStore#load} returned it in this unit of work
     * @throws IllegalStateException            when the instance does not exist
     * @throws WorkflowUpgradeRefusedException when the instance runs another version, has stopped (other than
     *                                          diverged), has an activity attempt running ({@code retryLater}), or
     *                                          the replay diverges
     */
    public TransitionResult<?> upgrade(WorkflowDefinition<?, ?> to, WorkflowUpgrade upgrade, WorkflowId id, Instant at, List<HistoryEvent> history) {
        requireNonNull(to, "No to definition provided");
        requireNonNull(upgrade, "No upgrade provided");
        requireNonNull(id, "No id provided");
        requireNonNull(at, "No at provided");
        requireNonNull(history, "No history provided");
        var name = to.type().name();
        if (!upgrade.to().equals(to.type())) {
            throw new IllegalArgumentException("Upgrade " + upgrade.from() + " -> " + upgrade.to() + " does not lead to definition " + to.type());
        }
        if (history.isEmpty()) {
            throw new IllegalStateException("Workflow " + name + "/" + id + " does not exist");
        }
        var view = HistoryView.of(history);
        var current = view.type().orElseThrow();
        var where = "Upgrade of workflow " + name + "/" + id + " from version " + upgrade.from().version() + " to " + upgrade.to().version() + " refused: ";
        if (!current.equals(upgrade.from())) {
            throw new WorkflowUpgradeRefusedException(where + "it runs version " + current.version(), false);
        }
        var diverged = view.status() == WorkflowInstanceStatus.DIVERGED;
        if (view.isStopped() && !diverged) {
            throw new WorkflowUpgradeRefusedException(where + "it is " + view.status(), false);
        }
        var running = view.runningAttempts();
        if (!running.isEmpty()) {
            var attempt = running.getFirst();
            throw new WorkflowUpgradeRefusedException(where + "attempt " + attempt.attempt() + " of step '" + attempt.step() +
                                                      "' is running; upgrade it again once the attempt has finished", true);
        }
        var map = upgrade.stepIds();
        var appended = new ArrayList<HistoryEvent>();
        view.pendingTimers().keySet().stream().filter(timer -> map.map(timer).isEmpty()).forEach(timer -> appended.add(new TimerCancelled(timer, at)));
        var upgraded = new WorkflowUpgraded(upgrade.from(), upgrade.to(), map, at);
        appended.add(upgraded);
        var candidate = new ArrayList<>(history);
        candidate.addAll(appended);
        var merged = mergedStep(view, map);
        if (merged != null) {
            throw new WorkflowUpgradeRefusedException(where + merged, false);
        }
        // design *Versioning* point 3b: convert once, record the changed values in WorkflowUpgraded (G143)
        var payloads = convertPayloads(where, name, id, upgrade.payloads(), UpgradedHistory.mapWithOrders(candidate), history.size());
        if (!payloads.isEmpty()) {
            upgraded = new WorkflowUpgraded(upgrade.from(), upgrade.to(), map, at, payloads);
            appended.set(appended.size() - 1, upgraded);
            candidate.set(candidate.size() - 1, upgraded);
        }
        // G145: the newer version receives Fact.Upgraded once the history replays; its effects are appended after it
        var announced = new UpgradeAnnounced(upgrade.from(), upgrade.to(), at);
        candidate.add(announced);
        var replay = UpgradeReplay.replay(to, id, UpgradedHistory.map(candidate), activityTypes, requestEquality, diverged, true, generation);
        if (replay.refusal() != null) {
            throw new WorkflowUpgradeRefusedException(where + "the history does not replay through version " + to.type().version() + ": " + replay.refusal(), false);
        }
        appended.addAll(replay.newEvents());
        appended.add(announced);
        appended.addAll(replay.announcedEvents());
        limits.checkHistorySize(name, id, history.size(), appended.size());
        store.append(name, id, history.size(), appended);
        candidate = new ArrayList<>(history);
        candidate.addAll(appended);
        return new TransitionResult<>(null, at, appended, List.of(), List.of(), fold(to, id, candidate), HistoryView.of(candidate));
    }

    /**
     * Runs the upgrade's conversion over the stored history (design *Versioning* point 3b, G142-G144, G147), read
     * through the upgrade's step id map so steps carry their newer ids.
     *
     * @param mapped     the candidate history (the stored one plus the new {@code WorkflowUpgraded}) read through every
     *                   upgrade, with stored positions
     * @param storedSize how many entries are stored; only those are converted
     * @return the values the conversion changed, by stored position
     * @throws WorkflowUpgradeRefusedException when a conversion throws, returns null, or gives a value above the
     *                                          payload limit
     */
    private List<ConvertedPayload> convertPayloads(String where, WorkflowName name, WorkflowId id, PayloadConversion conversion, UpgradedHistory.Mapped mapped,
                                                   int storedSize) {
        if (conversion.isNone()) {
            return List.of();
        }
        var converted = new ArrayList<ConvertedPayload>();
        for (int k = 0; k < mapped.events().size() && mapped.orders()[k] < storedSize; k++) {
            var order = mapped.orders()[k];
            switch (mapped.events().get(k)) {
                case WorkflowStarted e -> convertPayload(where, name, id, conversion, order, ConvertedPayload.Field.INPUT, null, e.input(), "the input", converted);
                case ActivityScheduled e -> convertPayload(where, name, id, conversion, order, ConvertedPayload.Field.REQUEST, e.step(), e.request(),
                                                           "the request of step '" + e.step() + "'", converted);
                case HistoryEvent.ActivityCompleted e -> convertPayload(where, name, id, conversion, order, ConvertedPayload.Field.RESULT, e.step(), e.result(),
                                                                        "the result of step '" + e.step() + "'", converted);
                case HistoryEvent.SignalReceived e -> convertPayload(where, name, id, conversion, order, ConvertedPayload.Field.SIGNAL, null, e.signal(),
                                                                     "signal #" + order, converted);
                default -> {
                }
            }
        }
        return converted;
    }

    private void convertPayload(String where, WorkflowName name, WorkflowId id, PayloadConversion conversion, int order, ConvertedPayload.Field field, StepId step,
                                Object value, String what, List<ConvertedPayload> converted) {
        var convert = conversion.conversionFor(field, step, value);
        if (convert.isEmpty()) {
            return;
        }
        var from = value.getClass().getName();
        Object result;
        try {
            result = convert.get().apply(value);
        } catch (RuntimeException e) {
            throw conversionFailed(where + "converting " + what + " (" + from + ") failed", e);
        }
        if (result == null) {
            throw new WorkflowUpgradeRefusedException(where + "converting " + what + " (" + from + ") returned null", false);
        }
        if (Objects.equals(result, value)) {
            return;
        }
        try {
            limits.checkPayload("converted " + what, name, id, result);
        } catch (WorkflowLimitExceededException e) {
            throw new WorkflowUpgradeRefusedException(where + e.getMessage(), false);
        }
        String activityType = null;
        if (field == ConvertedPayload.Field.REQUEST) {
            // a worker runs the step with the activity of the converted request, resolved as scheduling resolves it
            activityType = activityTypes.activityTypeFor(result.getClass())
                                        .orElseThrow(() -> new WorkflowUpgradeRefusedException(where + "the converted " + what + " is a " + result.getClass().getName() +
                                                                                                ", which no registered activity handles", false));
        }
        converted.add(new ConvertedPayload(order, field, result, activityType));
    }

    /**
     * The refusal names only the class of {@code e} and does not have it as its cause: every reader of an upgrade check
     * sees the refusal, and the message of {@code e} may hold payload values (G124). {@code e} is logged at DEBUG
     */
    private static WorkflowUpgradeRefusedException conversionFailed(String message, RuntimeException e) {
        log.debug("{}", message, e);
        return new WorkflowUpgradeRefusedException(message + ": " + e.getClass().getName(), false);
    }

    /**
     * Resumes a {@code DIVERGED} instance on its own version after a fix (G30, G72): the history is replayed through
     * the registered definition as an upgrade would, and {@code decide} runs again for the fact that diverged. When it
     * matches, {@link WorkflowResumed} and that decision's effects are appended.
     *
     * @throws IllegalStateException            when the instance does not exist or has not diverged
     * @throws WorkflowUpgradeRefusedException when it still diverges; nothing is appended
     */
    public TransitionResult<?> resumeDiverged(WorkflowDefinition<?, ?> definition, WorkflowId id, String reason, Instant at, List<HistoryEvent> history) {
        requireNonNull(definition, "No definition provided");
        requireNonNull(id, "No id provided");
        requireNonNull(at, "No at provided");
        requireNonNull(history, "No history provided");
        var name = definition.type().name();
        var view = HistoryView.of(history);
        if (history.isEmpty() || view.status() != WorkflowInstanceStatus.DIVERGED) {
            throw new IllegalStateException("Workflow " + name + "/" + id + " has not diverged (" + (history.isEmpty() ? "it does not exist" : view.status()) + ")");
        }
        if (!view.type().orElseThrow().equals(definition.type())) {
            throw new IllegalArgumentException("Workflow " + name + "/" + id + " runs version " + view.type().orElseThrow().version() +
                                               ", not the given definition's version " + definition.type().version());
        }
        var replay = UpgradeReplay.replay(definition, id, UpgradedHistory.map(history), activityTypes, requestEquality, true, false, generation);
        if (replay.refusal() != null) {
            throw new WorkflowUpgradeRefusedException("Resume of diverged workflow " + name + "/" + id + " refused, it still diverges: " + replay.refusal(), false);
        }
        var appended = new ArrayList<HistoryEvent>();
        appended.add(new WorkflowResumed(reason, at));
        appended.addAll(replay.newEvents());
        limits.checkHistorySize(name, id, history.size(), appended.size());
        store.append(name, id, history.size(), appended);
        var full = new ArrayList<>(history);
        full.addAll(appended);
        return new TransitionResult<>(null, at, appended, List.of(), List.of(), fold(definition, id, full), HistoryView.of(full));
    }

    /**
     * @return why the map would merge two steps of the history into one (a rename onto the id of a step that keeps
     * it), or null
     */
    private static String mergedStep(HistoryView view, StepIdMap map) {
        var seen = new HashMap<StepId, StepId>();
        for (var step : view.scheduledSteps()) {
            var target = map.map(step);
            if (target.isEmpty()) {
                continue;
            }
            var previous = seen.put(target.get(), step);
            if (previous != null) {
                return "the step id map renames step '" + (previous.equals(target.get()) ? step : previous) + "' to '" + target.get() +
                       "', which the history already has as another step; that would merge two steps";
            }
        }
        return null;
    }

    /**
     * @return the instance's state folded from its history; empty when the instance does not exist
     */
    public <STATE> Optional<STATE> state(WorkflowDefinition<?, STATE> definition, WorkflowId id) {
        requireNonNull(definition, "No definition provided");
        var history = store.load(definition.type().name(), requireNonNull(id, "No id provided"));
        return history.isEmpty() ? Optional.empty() : Optional.ofNullable(fold(definition, id, history));
    }

    /**
     * @return the engine's view of the instance; one with {@code size() == 0} when it does not exist
     */
    public HistoryView view(WorkflowName type, WorkflowId id) {
        return HistoryView.of(store.load(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided")));
    }

    @SuppressWarnings("unchecked")
    private static <STATE> STATE fold(WorkflowDefinition<?, STATE> definition, WorkflowId id, List<HistoryEvent> history) {
        if (history instanceof SnapshottedHistory snapshotted && snapshotted.usable() && snapshotted.snapshot().type().equals(definition.type())) {
            // phase 8: the snapshot's state, then the tail's facts; a usable snapshot's tail has no upgrade to map
            STATE state;
            try {
                state = (STATE) snapshotted.snapshot().state().get();
            } catch (RuntimeException e) {
                log.warn("The snapshot of workflow {}/{} at size {} has a state that cannot be read; folding the full history", definition.type(), id,
                         snapshotted.snapshot().size(), e);
                return foldAll(definition, id, snapshotted.full());
            }
            for (var event : snapshotted.tail()) {
                if (event instanceof FactEvent factEvent) {
                    state = definition.evolve(state, factEvent.fact(), event.at());
                }
            }
            return state;
        }
        return foldAll(definition, id, history);
    }

    @SuppressWarnings("unchecked")
    private static <STATE> STATE foldAll(WorkflowDefinition<?, STATE> definition, WorkflowId id, List<HistoryEvent> history) {
        STATE state = null;
        for (var event : UpgradedHistory.map(history)) {
            if (event instanceof FactEvent factEvent) {
                if (factEvent instanceof WorkflowStarted started) {
                    state = ((WorkflowDefinition<Object, STATE>) definition).initialState(id, started.input());
                }
                state = definition.evolve(state, factEvent.fact(), event.at());
            }
        }
        return state;
    }

    /**
     * The second run of the double run: a state folded again from the history, independently of the first, the same
     * fact, and {@code decide} again. Its effects must equal the first run's.
     */
    @SuppressWarnings("unchecked")
    private <STATE> void verifyDeterminism(WorkflowDefinition<?, STATE> definition, WorkflowId id, List<HistoryEvent> history,
                                           Fact fact, Instant at, List<Effect> first) {
        STATE state = fact instanceof Fact.Started started
                      ? ((WorkflowDefinition<Object, STATE>) definition).initialState(id, started.input())
                      : fold(definition, id, history);
        state = definition.evolve(state, fact, at);
        var second = requireNonNull(definition.decide(state, fact, at),
                                    "Definition " + definition.getClass().getName() + " returned null from decide");
        var difference = firstDifference(first, second);
        if (difference >= 0) {
            // the message reaches logs, a queue message's delivery error and callers, so it holds no payload value
            log.debug("Workflow {}/{} is not deterministic: for fact {} the first run of decide returned {} and the second {}", definition.type(), id, fact,
                      first, second);
            throw new NonDeterministicWorkflowException("Workflow " + definition.type() + "/" + id + " is not deterministic: decide returned " +
                                                        "different effects for the same history and fact (" +
                                                        UpgradeReplay.describe(HistoryEvent.of(fact, definition.type(), at)) + "). The two runs first differ " +
                                                        describeDifference(first, second, difference) + ". First run: " + describe(first) +
                                                        ", second run: " + describe(second) + ". Look for a clock, random number, service call or " +
                                                        "hash-ordered collection between steps");
        }
    }

    /** Where two runs differ, e.g. "at effect 2: none in the first, Complete in the second"; counted from 1 */
    private static String describeDifference(List<Effect> first, List<Effect> second, int index) {
        var inFirst = index < first.size() ? describe(first.get(index)) : "none";
        var inSecond = index < second.size() ? describe(second.get(index)) : "none";
        return "at effect " + (index + 1) + ": " + (inFirst.equals(inSecond)
                                                    ? inFirst + " in both, with another type or value"
                                                    : inFirst + " in the first, " + inSecond + " in the second");
    }

    private static List<String> describe(List<Effect> effects) {
        return effects.stream().map(TransitionLoop::describe).toList();
    }

    /**
     * @return the index of the first effect the two lists do not share, or -1 when they are equal
     */
    private int firstDifference(List<Effect> first, List<Effect> second) {
        var shared = Math.min(first.size(), second.size());
        for (int i = 0; i < shared; i++) {
            var a = first.get(i);
            var b = second.get(i);
            boolean same = switch (a) {
                case Effect.ScheduleActivity x when b instanceof Effect.ScheduleActivity y ->
                        Objects.equals(x.step(), y.step()) && requestEquality.equal(x.request(), y.request()) && Objects.equals(x.options(), y.options());
                case Effect.Complete x when b instanceof Effect.Complete y -> requestEquality.equal(x.result(), y.result());
                case Effect.ContinueAsNew x when b instanceof Effect.ContinueAsNew y -> requestEquality.equal(x.input(), y.input());
                case null, default -> Objects.equals(a, b);
            };
            if (!same) {
                return i;
            }
        }
        return first.size() == second.size() ? -1 : shared;
    }

    private static String ignoreReason(HistoryView view, Fact fact, FactDetails details) {
        if (fact instanceof Fact.SignalReceived && !details.signalAccepted() && view.hasReceivedSignal(details.signalId())) {
            return "signal id '" + details.signalId() + "' was already received";
        }
        if (view.isStopped()) {
            return "instance is " + view.status();
        }
        return switch (fact) {
            case Fact.ActivityCompleted completed -> stepNotOpenReason(view, completed.step());
            case Fact.ActivityFailed failed -> stepNotOpenReason(view, failed.step());
            case Fact.TimerFired fired -> view.pendingTimers().containsKey(fired.timer())
                                          ? null
                                          : "timer '" + fired.timer() + "' is not pending (cancelled, already fired or never started)";
            default -> null;
        };
    }

    private static String stepNotOpenReason(HistoryView view, StepId step) {
        if (view.scheduled(step).isEmpty()) {
            return "step '" + step + "' was never scheduled";
        }
        return view.isOpen(step) ? null : "step '" + step + "' has already completed or failed";
    }

    private record Plan(List<HistoryEvent> events, List<Effect> recorded, List<Effect> dropped, String divergence) {
    }

    private Plan plan(WorkflowName type, WorkflowId id, HistoryView working, List<Effect> effects, Instant at) {
        var events = new ArrayList<HistoryEvent>();
        var recorded = new ArrayList<Effect>();
        var dropped = new ArrayList<Effect>();
        Effect terminal = null;
        for (var effect : effects) {
            requireNonNull(effect, "decide returned a null effect");
            if (terminal != null) {
                log.debug("Workflow {}/{} diverges: decide returned {} after the terminal effect {}", type, id, effect, terminal);
                return diverged("decide returned " + describe(effect) + " after the terminal effect " + describe(terminal) + " in the same list");
            }
            HistoryEvent event = null;
            switch (effect) {
                case Effect.ScheduleActivity schedule -> {
                    requireNonNull(schedule.step(), "ScheduleActivity has no step id");
                    requireNonNull(schedule.request(), "ScheduleActivity for step '" + schedule.step() + "' has no request");
                    var existing = working.scheduled(schedule.step());
                    if (existing.isPresent()) {
                        if (requestEquality.equal(existing.get().request(), schedule.request())) {
                            dropped.add(effect);
                            continue;
                        }
                        log.debug("Workflow {}/{} diverges: step '{}' is in the history with request {}, and decide asked for it again with {}", type, id,
                                  schedule.step(), existing.get().request(), schedule.request());
                        return diverged("step '" + schedule.step() + "' is in the history with a request of type " + existing.get().request().getClass().getName() +
                                        ", and decide asked for it again with a different request of type " + schedule.request().getClass().getName());
                    }
                    var activityType = activityTypes.activityTypeFor(schedule.request().getClass());
                    if (activityType.isEmpty()) {
                        return diverged("step '" + schedule.step() + "' asks for request type " + schedule.request().getClass().getName() +
                                        ", which no registered activity handles");
                    }
                    limits.checkPayload("request of step '" + schedule.step() + "'", type, id, schedule.request());
                    event = new ActivityScheduled(schedule.step(), activityType.get(), schedule.request(),
                                                  schedule.options() != null ? schedule.options() : ActivityOptions.defaults(), at);
                }
                case Effect.StartTimer start -> {
                    requireNonNull(start.timer(), "StartTimer has no timer id");
                    requireNonNull(start.after(), "StartTimer for timer '" + start.timer() + "' has no duration");
                    if (working.pendingTimers().containsKey(start.timer())) {
                        dropped.add(effect);
                        continue;
                    }
                    event = new TimerStarted(start.timer(), at.plus(start.after()), at);
                }
                case Effect.CancelTimer cancel -> {
                    if (!working.pendingTimers().containsKey(cancel.timer())) {
                        dropped.add(effect);
                        continue;
                    }
                    event = new TimerCancelled(cancel.timer(), at);
                }
                case Effect.Complete complete -> {
                    terminal = effect;
                    limits.checkPayload("result", type, id, complete.result());
                    event = new WorkflowCompleted(complete.result(), at);
                }
                case Effect.Fail fail -> {
                    terminal = effect;
                    event = new WorkflowFailed(fail.reason(), at);
                }
                case Effect.ContinueAsNew continueAsNew -> {
                    terminal = effect;
                    requireNonNull(continueAsNew.input(), "ContinueAsNew has no input");
                    limits.checkPayload("input", type, id, continueAsNew.input());
                    event = new WorkflowContinuedAsNew(continueAsNew.input(), generation + 1, at);
                }
            }
            working.apply(event);
            events.add(event);
            recorded.add(effect);
        }
        limits.checkScheduled(type, id, (int) events.stream().filter(ActivityScheduled.class::isInstance).count());
        return new Plan(events, recorded, dropped, null);
    }

    /**
     * How a divergence reason and the double run's exception name {@code effect}: its kind and its step or timer, never
     * a payload value
     */
    private static String describe(Effect effect) {
        if (effect == null) {
            return "a null effect";
        }
        var kind = effect.getClass().getSimpleName();
        return switch (effect) {
            case Effect.ScheduleActivity e -> kind + " of step '" + e.step() + "'";
            case Effect.StartTimer e -> kind + " of timer '" + e.timer() + "'";
            case Effect.CancelTimer e -> kind + " of timer '" + e.timer() + "'";
            case Effect.Complete _, Effect.Fail _, Effect.ContinueAsNew _ -> kind;
        };
    }

    /**
     * @param reason stored in the history and shown to every reader of the instance, so it names payload types, not
     *               payload values
     */
    private static Plan diverged(String reason) {
        return new Plan(List.of(), List.of(), List.of(), reason);
    }
}
