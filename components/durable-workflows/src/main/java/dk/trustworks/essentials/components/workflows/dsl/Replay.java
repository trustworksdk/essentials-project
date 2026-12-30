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

package dk.trustworks.essentials.components.workflows.dsl;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.dsl.StepJournal.Closure;
import dk.trustworks.essentials.components.workflows.shadow.UnstubbedResult;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * One call of {@link StepWorkflow#run} against a journal: the {@link StepContext} the run sees.
 * <p>
 * <b>The horizon.</b> The replay tracks the newest fact the run has consumed so far: every waiting call that returns
 * moves it to the fact that let it return (a step's result, a fired timer, a signal). It makes the run see the history
 * as it was when that code first ran, on every later re-run: {@link #now()} is the horizon fact's timestamp, and a
 * handle {@link StepHandle#isDone() is done} only when its result is at or before the horizon.
 */
final class Replay implements StepContext {
    private static final String CHUNK_FORMAT = "%s#chunk-%04d";

    private record Compensation(int completedSeq, StepId step, Object request) {
    }

    private final StepJournal         journal;
    private final List<Effect>        effects       = new ArrayList<>();
    private final Set<String>         usedIds       = new HashSet<>();
    private final Set<Integer>        consumed      = new HashSet<>();
    private final List<Compensation>  compensations = new ArrayList<>();
    private       int                 horizon;
    private       int                 stepCount;
    private       int                 randomCalls;
    private       StepSuspension      suspension;
    private       boolean             terminalRequested;
    private       String              failureReason;
    private       int                 failureSeq;

    Replay(StepJournal journal) {
        this.journal = journal;
    }

    // ------------------------------------------------------------------------------------------------ outcome

    StepSuspension suspension() {
        return suspension;
    }

    List<Effect> effects() {
        return List.copyOf(effects);
    }

    /**
     * After {@code run} returned: keeps the effects the run collected, so every parallel step it scheduled that has no
     * result yet stays asked for, and adds {@code Complete} once none of those steps is still open. A re-run returns the
     * same {@code result}: the results that arrive during the wait lie after the horizon the run returned at.
     */
    List<Effect> complete(Object result) {
        if (terminalRequested) {
            throw new IllegalStateException("run returned normally after calling failAndCompensate or continueAsNew without throwing " +
                                            "the exception it returned; use 'throw ctx.failAndCompensate(...)'");
        }
        if (scheduledSteps(effects).isEmpty()) {
            effects.add(new Effect.Complete(result));
        }
        return effects();
    }

    List<Effect> continueAsNewEffects(Object input) {
        effects.add(new Effect.ContinueAsNew(input));
        return effects();
    }

    /**
     * @return the signals in the journal that no {@code awaitSignal} of the run took, oldest first
     */
    List<Object> unconsumedSignals() {
        return journal.signals().stream().filter(signal -> !consumed.contains(signal.seq())).map(StepJournal.Signal::payload).toList();
    }

    /**
     * After a failure: keeps the effects the run collected, so every step it scheduled that has no result yet stays
     * asked for, then the registered compensations in reverse completion order, each as {@code <step>#compensate}, one
     * at a time (G53); {@code Fail} once every compensation has closed and none of those steps is still open.
     */
    List<Effect> compensateAndFail(String reason) {
        failureReason = reason;
        failureSeq = horizon;       // the fact that made the run fail: the same on every re-run
        return compensateAndFail(reason, scheduledSteps(effects), failureSeq);
    }

    /**
     * The steps {@code effects} schedules. For the effects of a run that has not compensated yet, these are the steps
     * the run scheduled that have no result in its journal: a parallel step without one is asked for on every re-run.
     */
    static Set<StepId> scheduledSteps(List<Effect> effects) {
        var steps = new LinkedHashSet<StepId>();
        for (var effect : effects) {
            if (effect instanceof Effect.ScheduleActivity schedule) {
                steps.add(schedule.step());
            }
        }
        return steps;
    }

    /**
     * @return the reason the run failed with ({@code failAndCompensate} or an uncaught {@link StepFailedException}),
     * or {@code null} when it did not fail
     */
    String failureReason() {
        return failureReason;
    }

    /**
     * @return the position in the journal the run failed at; only meaningful when {@link #failureReason()} is not {@code null}
     */
    int failureSeq() {
        return failureSeq;
    }

    /**
     * After a cancel (G46): drops every effect the run collected, then compensates every step whose compensation the
     * run registered, one at a time in reverse completion order (G53); {@code Fail} once every compensation has closed
     * and none of the {@code open} steps (scheduled before the cancel, not closed yet) is still running.
     *
     * @param startSeq the position compensating began at: the cancel, or the failure when the run had already failed (G52)
     */
    List<Effect> cancelAndFail(String reason, Set<StepId> open, int startSeq) {
        effects.clear();
        return compensateAndFail(reason, open, startSeq);
    }

    /**
     * Schedules the one compensation that runs now, or {@code Fail} once none is left and no {@code open} step is
     * still running.
     * <p>
     * The journal does not record which compensation was scheduled, so this derives it the same way on every
     * transition, from the seq of the newest compensation result ({@code since}; {@code startSeq} when none closed
     * yet, the point compensating began). A compensation starts only when the one before it closed: the one running
     * now is the next in reverse completion order among the steps that had completed by {@code since}; when every one
     * of those has closed, it is the first step that completed after {@code since} (a step that was running at the
     * cancel or the failure, G46), and a later one waits for it.
     *
     * @param startSeq the position compensating began at: the cancel or the failure
     */
    private List<Effect> compensateAndFail(String reason, Set<StepId> open, int startSeq) {
        var ordered = new ArrayList<>(compensations);
        ordered.sort(Comparator.comparingInt(Compensation::completedSeq).reversed());
        var failedCompensations = new ArrayList<String>();
        var pending = new ArrayList<Compensation>();
        int since = -1;
        for (var compensation : ordered) {
            var closure = journal.closure(compensateId(compensation));
            if (closure == null) {
                pending.add(compensation);
            } else {
                since = Math.max(since, closure.seq());
                if (closure.failed()) {
                    failedCompensations.add(compensateId(compensation) + " (" + closure.failure().message() + ")");
                }
            }
        }
        if (since < 0) {
            since = startSeq;
        }
        if (!pending.isEmpty()) {
            int from = since;
            var running = pending.stream()                                       // pending is in reverse completion order
                                 .filter(c -> c.completedSeq() <= from)
                                 .findFirst()
                                 .orElse(pending.getLast());                     // all completed after since: the earliest
            effects.add(new Effect.ScheduleActivity(compensateId(running), running.request(), ActivityOptions.defaults()));
        } else if (open.isEmpty()) {
            effects.add(new Effect.Fail(failedCompensations.isEmpty()
                                        ? reason
                                        : reason + "; compensations that failed: " + String.join(", ", failedCompensations)));
        }
        return effects();
    }

    private static StepId compensateId(Compensation compensation) {
        return StepId.of(compensation.step() + "#compensate");
    }

    void checkNotSuspended(Throwable thrown) {
        if (suspension != null) {
            throw swallowed(thrown);
        }
    }

    SuspensionSwallowedException swallowed(Throwable thrown) {
        var step = suspension != null ? suspension.step() : thrown instanceof StepSuspension s ? s.step() : null;
        return new SuspensionSwallowedException("run swallowed the engine's suspension at step '" + step + "' and then " +
                                                (thrown == null ? "returned normally" : "threw " + thrown) +
                                                ". A catch (Throwable) or catch (Error) around a step must rethrow " +
                                                StepSuspension.class.getSimpleName() + "; catch Exception or StepFailedException instead",
                                                thrown);
    }

    // ------------------------------------------------------------------------------------------------ steps

    @Override
    public WorkflowId workflowId() {
        return journal.workflowId().orElseThrow(() -> new IllegalStateException("This journal was created without a workflow id"));
    }

    @Override
    public <R> R step(String id, Object request, Class<R> resultType) {
        return step(id, request, resultType, ActivityOptions.defaults(), null);
    }

    @Override
    public <R> R step(String id, Object request, Class<R> resultType, ActivityOptions options) {
        return step(id, request, resultType, options, null);
    }

    @Override
    public <R> R step(String id, Object request, Class<R> resultType, Function<? super R, Object> compensation) {
        return step(id, request, resultType, ActivityOptions.defaults(), compensation);
    }

    @Override
    public <R> R step(String id, Object request, Class<R> resultType, ActivityOptions options, Function<? super R, Object> compensation) {
        var step = claim(id);
        requireNonNull(request, "Step '" + id + "' has no request");
        requireNonNull(resultType, "Step '" + id + "' has no resultType");
        requireNonNull(options, "Step '" + id + "' has no options");
        var closure = journal.closure(step);
        if (closure == null) {
            effects.add(new Effect.ScheduleActivity(step, request, options));
            throw suspend(step);
        }
        advance(closure.seq());
        if (closure.failed()) {
            throw new StepFailedException(step, closure.failure());
        }
        var result = cast(step, closure.result(), resultType);
        registerCompensation(step, closure, result, compensation);
        return result;
    }

    private <R> void registerCompensation(StepId step, Closure closure, R result, Function<? super R, Object> compensation) {
        if (compensation == null) {
            return;
        }
        var undo = compensation.apply(result);
        if (undo != null) {
            compensations.add(new Compensation(closure.seq(), step, undo));
        }
    }

    @Override
    public <R> StepHandle<R> async(String id, Object request, Class<R> resultType) {
        return async(id, request, resultType, null);
    }

    @Override
    public <R> StepHandle<R> async(String id, Object request, Class<R> resultType, Function<? super R, Object> compensation) {
        var step = claim(id);
        requireNonNull(request, "Step '" + id + "' has no request");
        requireNonNull(resultType, "Step '" + id + "' has no resultType");
        var closure = journal.closure(step);
        if (closure == null) {
            effects.add(new Effect.ScheduleActivity(step, request, ActivityOptions.defaults()));
        } else if (compensation != null && !closure.failed()) {
            // registered as soon as the result is in the journal, awaited or not: the step's work is done either way
            registerCompensation(step, closure, cast(step, closure.result(), resultType), compensation);
        }
        return new Handle<>(step, resultType, closure);
    }

    @Override
    public void all(StepHandle<?>... handles) {
        checkActive();
        var own = own(handles);
        int last = horizon;
        for (var handle : own) {
            if (handle.closure == null) {
                throw suspend(handle.step);
            }
            last = Math.max(last, handle.closure.seq());
        }
        advance(last);
        for (var handle : own) {
            if (handle.closure.failed()) {
                throw new StepFailedException(handle.step, handle.closure.failure());
            }
        }
    }

    @Override
    public StepHandle<?> any(StepHandle<?>... handles) {
        checkActive();
        var own = own(handles);
        requireTrue(!own.isEmpty(), "any needs at least one handle");
        for (var handle : own) {
            if (handle.isDone()) {
                return handle;
            }
        }
        Handle<?> first = null;
        for (var handle : own) {
            if (handle.closure != null && (first == null || handle.closure.seq() < first.closure.seq())) {
                first = handle;
            }
        }
        if (first == null) {
            throw suspend(own.getFirst().step);
        }
        advance(first.closure.seq());
        return first;
    }

    @Override
    public <S> Optional<S> awaitSignal(String id, Class<S> signalType, Duration timeout) {
        requireNonNull(timeout, "awaitSignal '" + id + "' has no timeout");
        requireFalse(timeout.isNegative(), "awaitSignal '" + id + "' has a negative timeout");
        return awaitSignal(id, signalType, timeout, true);
    }

    @Override
    public <S> S awaitSignal(String id, Class<S> signalType) {
        return awaitSignal(id, signalType, null, false).orElseThrow();
    }

    private <S> Optional<S> awaitSignal(String id, Class<S> signalType, Duration timeout, boolean timed) {
        var step = claim(id);
        requireNonNull(signalType, "awaitSignal '" + id + "' has no signalType");
        var timer = TimerId.of(id);
        Integer firedAt = timed ? journal.timerFired(timer) : null;
        for (var signal : journal.signals()) {
            if (firedAt != null && signal.seq() > firedAt) {
                break;
            }
            if (!consumed.contains(signal.seq()) && signalType.isInstance(signal.payload())) {
                consumed.add(signal.seq());
                advance(signal.seq());
                if (timed) {
                    effects.add(new Effect.CancelTimer(timer));
                }
                return Optional.of(signalType.cast(signal.payload()));
            }
        }
        if (firedAt != null) {
            advance(firedAt);
            return Optional.empty();
        }
        if (timed) {
            effects.add(new Effect.StartTimer(timer, timeout));
        }
        throw suspend(step);
    }

    @Override
    public void sleep(String id, Duration duration) {
        var step = claim(id);
        requireNonNull(duration, "sleep '" + id + "' has no duration");
        requireFalse(duration.isNegative(), "sleep '" + id + "' has a negative duration");
        var firedAt = journal.timerFired(TimerId.of(id));
        if (firedAt != null) {
            advance(firedAt);
            return;
        }
        effects.add(new Effect.StartTimer(TimerId.of(id), duration));
        throw suspend(step);
    }

    @Override
    public <R> List<R> forEachChunk(String id, long totalItems, int chunkSize, int maxParallel,
                                    LongFunction<Object> requestForChunk, Class<R> resultType) {
        return forEachChunk(id, totalItems, chunkSize, maxParallel, requestForChunk, resultType, null);
    }

    @Override
    public <R> List<R> forEachChunk(String id, long totalItems, int chunkSize, int maxParallel,
                                    LongFunction<Object> requestForChunk, Class<R> resultType,
                                    Function<? super R, Object> compensation) {
        claim(id);
        requireTrue(totalItems >= 0, "forEachChunk '" + id + "': totalItems must not be negative");
        requireTrue(chunkSize > 0, "forEachChunk '" + id + "': chunkSize must be positive");
        requireTrue(maxParallel > 0, "forEachChunk '" + id + "': maxParallel must be positive");
        requireNonNull(requestForChunk, "forEachChunk '" + id + "' has no requestForChunk");
        requireNonNull(resultType, "forEachChunk '" + id + "' has no resultType");
        long chunks = (totalItems + chunkSize - 1) / chunkSize;
        if (chunks > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("forEachChunk '" + id + "': " + chunks + " chunks is too many; use a larger chunkSize");
        }
        int n = (int) chunks;
        var ids = new StepId[n];
        var closures = new Closure[n];
        var closed = new ArrayList<Integer>();
        for (int chunk = 0; chunk < n; chunk++) {
            ids[chunk] = claim(String.format(CHUNK_FORMAT, id, chunk));
            closures[chunk] = journal.closure(ids[chunk]);
            if (closures[chunk] != null) {
                closed.add(chunk);
            }
        }
        // Replay the scheduling: maxParallel chunks first, one more each time one closes, in history order
        closed.sort(Comparator.comparingInt(chunk -> closures[chunk].seq()));
        int scheduled = Math.min(n, maxParallel);
        int done = 0;
        int last = horizon;
        int failed = -1;
        for (var chunk : closed) {
            if (chunk >= scheduled) {
                continue;               // a result for a chunk this definition had not scheduled yet: not ours
            }
            var closure = closures[chunk];
            if (closure.failed()) {
                failed = chunk;
                break;
            }
            done++;
            last = Math.max(last, closure.seq());
            scheduled = Math.min(n, maxParallel + done);
        }
        StepId firstOpen = null;
        for (int chunk = 0; chunk < scheduled; chunk++) {
            var closure = closures[chunk];
            if (closure == null) {
                // also after a failed chunk: the chunks still running stay asked for, as an open async step does
                effects.add(new Effect.ScheduleActivity(ids[chunk], requireNonNull(requestForChunk.apply(chunk),
                                                                                    "forEachChunk '" + id + "' returned no request for chunk " + chunk),
                                                        ActivityOptions.defaults()));
                if (firstOpen == null) {
                    firstOpen = ids[chunk];
                }
            } else if (compensation != null && !closure.failed()) {
                registerCompensation(ids[chunk], closure, cast(ids[chunk], closure.result(), resultType), compensation);
            }
        }
        if (failed >= 0) {
            advance(closures[failed].seq());
            throw new StepFailedException(ids[failed], closures[failed].failure());
        }
        if (done == n) {
            advance(last);
            var results = new ArrayList<R>(n);
            for (int chunk = 0; chunk < n; chunk++) {
                results.add(cast(ids[chunk], closures[chunk].result(), resultType));
            }
            return results;
        }
        throw suspend(firstOpen);
    }

    // ------------------------------------------------------------------------------------------------ determinism helpers

    @Override
    public Instant now() {
        checkActive();
        return journal.timestampAt(horizon);
    }

    @Override
    public Random random() {
        checkActive();
        return new Random(seed());
    }

    @Override
    public UUID uuid() {
        checkActive();
        var random = new Random(seed());
        long msb = (random.nextLong() & ~0xF000L) | 0x4000L;                       // version 4
        long lsb = (random.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L; // IETF variant
        return new UUID(msb, lsb);
    }

    /**
     * Seeded by the workflow id, the number of steps the run has reached and the number of earlier {@code random()} and
     * {@code uuid()} calls, so the same code point gets the same numbers on every re-run.
     */
    private long seed() {
        long hash = 0xcbf29ce484222325L;                                        // FNV-1a 64
        for (byte b : journal.workflowId().map(Object::toString).orElse("").getBytes(StandardCharsets.UTF_8)) {
            hash ^= b & 0xff;
            hash *= 0x100000001b3L;
        }
        return mix(hash ^ mix(((long) stepCount << 32) | (randomCalls++ & 0xffffffffL)));
    }

    private static long mix(long z) {                                           // SplitMix64 finaliser
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    // ------------------------------------------------------------------------------------------------ terminal

    @Override
    public WorkflowFailedException failAndCompensate(String reason) {
        checkActive();
        terminalRequested = true;
        return new WorkflowFailedException(reason);
    }

    @Override
    public WorkflowFailedException continueAsNew(Object input) {
        checkActive();
        terminalRequested = true;
        return WorkflowFailedException.continuingAsNew(input);
    }

    // ------------------------------------------------------------------------------------------------ internals

    private StepId claim(String id) {
        checkActive();
        requireNonNull(id, "No step id provided");
        requireTrue(!id.isBlank(), "A step id must not be blank");
        if (!usedIds.add(id)) {
            throw new IllegalStateException("Step id '" + id + "' is used twice in one run; every step, wait and sleep needs its own id");
        }
        stepCount++;
        return StepId.of(id);
    }

    private void checkActive() {
        if (suspension != null) {
            throw suspension;   // the run went on after a swallowed suspension: stop it again
        }
    }

    private StepSuspension suspend(StepId step) {
        suspension = new StepSuspension(step);
        return suspension;
    }

    private void advance(int seq) {
        horizon = Math.max(horizon, seq);
    }

    private static <R> R cast(StepId step, Object result, Class<R> resultType) {
        if (result instanceof UnstubbedResult) {
            return null;        // a lenient shadow run's placeholder for an unstubbed activity
        }
        if (result != null && !resultType.isInstance(result)) {
            throw new ClassCastException("Step '" + step + "' completed with a " + result.getClass().getName() + ", not the expected " +
                                         resultType.getName());
        }
        return resultType.cast(result);
    }

    private List<Handle<?>> own(StepHandle<?>... handles) {
        requireNonNull(handles, "No handles provided");
        var own = new ArrayList<Handle<?>>(handles.length);
        for (var handle : handles) {
            if (!(handle instanceof Handle<?> h) || h.replay() != this) {
                throw new IllegalArgumentException("Handle " + handle + " was not returned by async in this run");
            }
            own.add(h);
        }
        return own;
    }

    private final class Handle<R> implements StepHandle<R> {
        private final StepId   step;
        private final Class<R> resultType;
        private final Closure  closure;

        Handle(StepId step, Class<R> resultType, Closure closure) {
            this.step = step;
            this.resultType = resultType;
            this.closure = closure;
        }

        Replay replay() {
            return Replay.this;
        }

        @Override
        public StepId step() {
            return step;
        }

        @Override
        public R result() {
            if (!isDone()) {
                throw new IllegalStateException("Step '" + step + "' is not done: await it with all or any first");
            }
            if (closure.failed()) {
                throw new StepFailedException(step, closure.failure());
            }
            return cast(step, closure.result(), resultType);
        }

        @Override
        public boolean isDone() {
            return closure != null && closure.seq() <= horizon;
        }

        @Override
        public String toString() {
            return "StepHandle[" + step + "]";
        }
    }
}
