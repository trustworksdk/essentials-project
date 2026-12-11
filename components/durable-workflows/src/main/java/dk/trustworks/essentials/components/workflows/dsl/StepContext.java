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
 * instance and computed from the input and earlier results only.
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
     * Schedules a step without suspending.
     */
    <R> StepHandle<R> async(String id, Object request, Class<R> resultType);

    /**
     * Suspends until every handle is done.
     */
    void all(StepHandle<?>... handles);

    /**
     * Suspends until at least one handle is done, and returns the first done in argument order.
     */
    StepHandle<?> any(StepHandle<?>... handles);

    /**
     * Waits for a signal of the given type, at most {@code timeout}. The step id names the wait and its timer.
     */
    <S> Optional<S> awaitSignal(String id, Class<S> signalType, Duration timeout);

    <S> S awaitSignal(String id, Class<S> signalType);

    void sleep(String id, Duration duration);

    /**
     * One step per chunk: chunk {@code n} gets step id {@code <id>#chunk-<nnnn>}. At most {@code maxParallel} chunks
     * are in flight; the next are scheduled as earlier ones complete. Returns the results in chunk order.
     */
    <R> List<R> forEachChunk(String id, long totalItems, int chunkSize, int maxParallel,
                             LongFunction<Object> requestForChunk, Class<R> resultType);

    /**
     * The current fact's timestamp: the same on every re-run.
     */
    Instant now();

    /**
     * Seeded by the workflow id and the step count.
     */
    Random random();

    UUID uuid();

    /**
     * Runs the registered compensations in reverse completion order, then fails the workflow. Use as
     * {@code throw ctx.failAndCompensate("...")}.
     */
    WorkflowFailedException failAndCompensate(String reason);

    /**
     * Completes this generation and starts a fresh one with the given input. Use as
     * {@code throw ctx.continueAsNew(input)}.
     */
    WorkflowFailedException continueAsNew(Object input);
}
