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

import java.time.*;
import java.util.*;
import java.util.function.*;

/**
 * The step DSL's view of the engine. Every method that waits takes a step id written by the author, unique within the
 * instance and computed from the input and earlier results only. Using one id twice in a run fails the transition.
 * <p>
 * A method that waits either returns what the history already holds, or records what to schedule and suspends the run
 * by throwing the engine's {@link StepSuspension} (an {@link Error}). Never catch it: see
 * {@link SuspensionSwallowedException}.
 * <p>
 * The run sees the history as it was when each line first ran: a waiting call that returns moves the run's position to
 * the fact that let it return, and {@link #now()} and {@link StepHandle#isDone()} answer for that position, not for
 * the newest fact. That keeps them the same on every re-run.
 */
public interface StepContext {
    WorkflowId workflowId();

    /**
     * Runs a step and returns its result, or suspends the run until the result is there.
     *
     * @throws StepFailedException when the step's retries are exhausted
     */
    <R> R step(String id, Object request, Class<R> resultType);

    <R> R step(String id, Object request, Class<R> resultType, ActivityOptions options);

    /**
     * As {@link #step(String, Object, Class)}, and registers a compensation request for the step once it completed.
     */
    <R> R step(String id, Object request, Class<R> resultType, Function<? super R, Object> compensation);

    <R> R step(String id, Object request, Class<R> resultType, ActivityOptions options,
               Function<? super R, Object> compensation);

    /**
     * Schedules a step without suspending, with {@link ActivityOptions#defaults()}. The step has no compensation: work it
     * completed is not undone by a failure or a cancel, which only wait for it to complete or fail. Use
     * {@link #async(String, Object, Class, Function)} for a step that must be undone.
     * <p>
     * A run that returns while the step is open completes the workflow only once the step has completed or failed,
     * awaited or not. A failure of the step during that wait does not fail the workflow: await the step with
     * {@link #all} or {@link #any} and read its result when it should. {@link #continueAsNew(Object)} does not wait for it.
     */
    <R> StepHandle<R> async(String id, Object request, Class<R> resultType);

    /**
     * As {@link #async(String, Object, Class)}, and registers a compensation request for the step once it completed.
     * <p>
     * The compensation is registered as soon as the step's result is in the history, whether or not the run awaited it,
     * so a step that is still running when the workflow fails or is cancelled is compensated too once it completes. A
     * return waits for the step but compensates nothing, unless the workflow is cancelled during that wait. A run that
     * continues as new while the step is open ends this generation without waiting for the step, and nothing is
     * compensated.
     *
     * @param compensation computes the request from the step's result. It runs inside this call on every re-run that has
     *                     the result, also before the run awaits it, so it must depend only on the result and on values
     *                     known before this call, and must not call this context. {@code null} from it: nothing to undo
     */
    <R> StepHandle<R> async(String id, Object request, Class<R> resultType, Function<? super R, Object> compensation);

    /**
     * Suspends until every handle is done.
     *
     * @throws StepFailedException for the first failed handle in argument order, once all are done
     */
    void all(StepHandle<?>... handles);

    /**
     * Suspends until at least one handle is done. When some are already done at the run's position, returns the first
     * of those in argument order; otherwise the one whose result arrived first in the history. Its
     * {@link StepHandle#result()} throws {@link StepFailedException} when the step failed. The other steps keep running,
     * and a run that returns completes only once they have completed or failed too.
     */
    StepHandle<?> any(StepHandle<?>... handles);

    /**
     * Waits for a signal of the given type, at most {@code timeout}. The step id names the wait and its timer. The wait
     * takes the oldest signal of the type that no earlier wait in the run took, including one that arrived before the
     * wait was reached; a signal that arrives after the timer fired is left for a later wait.
     * A signal no wait took before {@link #continueAsNew(Object)} is left for the waits of the next generation.
     * <p>
     * A wait tells signals apart by type only. When a run waits for one type more than once, a signal delivered twice
     * satisfies two waits, unless its sender gave it a signal id
     * ({@link DurableWorkflows#signal(WorkflowName, WorkflowId, Object, String)}): the second delivery of an id is then
     * ignored. Without an id, put what the signal answers in its payload (an {@code Approved} that names the step it
     * approves) and wait again when it names another one.
     *
     * @return empty when the timer fired first
     */
    <S> Optional<S> awaitSignal(String id, Class<S> signalType, Duration timeout);

    /**
     * As {@link #awaitSignal(String, Class, Duration)}, without a timeout: waits until a signal of the type arrives.
     */
    <S> S awaitSignal(String id, Class<S> signalType);

    /**
     * Waits for the timer {@code id} to fire.
     */
    void sleep(String id, Duration duration);

    /**
     * One step per chunk: chunk {@code n} gets step id {@code <id>#chunk-<nnnn>}. At most {@code maxParallel} chunks
     * are in flight; the next are scheduled as earlier ones complete. Returns the results in chunk order.
     * <p>
     * The chunks have no compensation: chunks that completed are not undone by a failure or a cancel, which only wait for
     * the chunks still running. Use the overload with a compensation for chunks that must be undone.
     *
     * @param requestForChunk the request for chunk {@code n}, numbered from 0
     * @throws StepFailedException for the first chunk that failed, in history order; chunks already scheduled may still
     *                             be running then. A run that catches it and returns completes only once they have
     *                             completed or failed; no further chunk is scheduled
     */
    <R> List<R> forEachChunk(String id, long totalItems, int chunkSize, int maxParallel,
                             LongFunction<Object> requestForChunk, Class<R> resultType);

    /**
     * As {@link #forEachChunk(String, long, int, int, LongFunction, Class)}, and registers a compensation request for
     * each chunk once it completed: chunk {@code n} is undone by step {@code <id>#chunk-<nnnn>#compensate}. That includes
     * the chunks that completed before another chunk failed, and those still running then, once they complete.
     *
     * @param compensation computes the request from one chunk's result. It runs inside this call on every re-run that has
     *                     the chunk's result, so it must depend only on the result and on values known before this call,
     *                     and must not call this context. {@code null} from it: nothing to undo
     */
    <R> List<R> forEachChunk(String id, long totalItems, int chunkSize, int maxParallel,
                             LongFunction<Object> requestForChunk, Class<R> resultType,
                             Function<? super R, Object> compensation);

    /**
     * The timestamp of the fact at the run's position: the current fact's timestamp the first time a line runs, and
     * the same on every re-run (the start's timestamp before the first wait returns).
     */
    Instant now();

    /**
     * Seeded by the workflow id, the step count and the number of earlier {@code random()} and {@code uuid()} calls,
     * so the same line gets the same numbers on every re-run.
     */
    Random random();

    /**
     * A version 4 UUID from the same seed as {@link #random()}.
     */
    UUID uuid();

    /**
     * Runs the registered compensations one at a time, in reverse completion order, as {@code <step>#compensate} steps, then fails
     * the workflow once every one has completed or failed and no parallel step the run scheduled is still open. A step
     * that completes during that wait is compensated too when it was given a compensation; a parallel step without one is
     * waited for but not undone. Use as {@code throw ctx.failAndCompensate("...")}.
     */
    WorkflowFailedException failAndCompensate(String reason);

    /**
     * Completes this generation and starts a fresh one with the given input. Use as
     * {@code throw ctx.continueAsNew(input)}. The signals no {@code awaitSignal} of this generation took are carried over
     * in the order they arrived, so the waits of the next generation find them; its history shows them as received at the
     * time of the continue. A signal of a type no wait asks for is carried over by every continue. Open steps and pending
     * timers are abandoned: unlike a return, this does not wait for open parallel steps. Await them first when the next
     * generation must not start beside them.
     */
    WorkflowFailedException continueAsNew(Object input);
}
