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

import java.time.*;
import java.util.function.Function;

/**
 * A dry-run of a definition: the same transition code against an in-memory history, with activities resolved by
 * stubs and time that is virtual. Nothing is appended, enqueued or committed, so it needs no database.
 * <p>
 * How a run proceeds: the instance is started at the virtual start ({@link #startingAt(Instant)}, default
 * {@link Instant#EPOCH}, never the wall clock, so a run is reproducible). Every scheduled activity is resolved at once,
 * at the current virtual time, in scheduling order. When none is left, the clock jumps to the next due timer or
 * scripted signal; on a tie a timer comes before a signal. The run ends when the instance stops or nothing is left to
 * deliver ({@link ShadowOutcome.Waiting}). Activities scheduled by the transition that stopped the instance are still
 * resolved, so strict mode sees them; their results are recorded as ignored.
 * <p>
 * Phase 1 limits: a stub that throws produces {@code ActivityFailed} at once, with <b>no retries</b> (the
 * {@code RetrySchedule} is not applied in a shadow run); a run is bounded to {@value #MAX_TRANSITIONS} transitions,
 * after which it throws {@link IllegalStateException} (a workflow that re-arms a timer forever never ends on its own).
 */
public interface ShadowRun {
    /**
     * A shadow run of a definition instance, without a {@code DurableWorkflows}, for unit tests.
     */
    static ShadowRun of(WorkflowDefinition<?, ?> definition) {
        return new DefaultShadowRun(definition);
    }

    /**
     * The most transitions one shadow run performs before it gives up.
     */
    int MAX_TRANSITIONS = 10_000;

    ShadowRun input(Object input);

    /**
     * The id the shadow instance runs under. Default {@code shadow-run}. The step DSL seeds {@code random()} and
     * {@code uuid()} with it, so set it to reproduce a live instance's numbers.
     */
    ShadowRun workflowId(WorkflowId workflowId);

    /**
     * Resolves every step whose request is of {@code requestType}. A stub may throw to fail the attempt. A stub for the
     * exact request class wins; otherwise the first registered stub whose type the request is an instance of. A second
     * stub for the same type replaces the first.
     */
    <REQ> ShadowRun stub(Class<REQ> requestType, Function<? super REQ, ?> result);

    /**
     * Delivers a signal when the virtual clock reaches {@code after} past the start.
     */
    ShadowRun signal(Duration after, Object signal);

    /**
     * The virtual instant the run starts at. Default {@link Instant#EPOCH}. Set it when the input carries absolute
     * instants (a market close, a settlement date), so the trace reads in the input's time.
     */
    ShadowRun startingAt(Instant start);

    /**
     * An unstubbed activity fails the run: {@link #run()} throws {@link UnstubbedActivityException}, which carries the
     * result up to that point. The default.
     */
    ShadowRun strict();

    /**
     * An unstubbed activity completes with an {@link UnstubbedResult} placeholder and is listed in {@link ShadowRunResult#unstubbed()}.
     */
    ShadowRun lenient();

    /**
     * Runs every transition the way the engine does with history snapshots (phase 8): a snapshot of the folded state
     * is written as JSON every {@code entries} history entries and read back, and each later transition starts from
     * the latest snapshot plus the entries after it. A run with snapshots must give the same result as one without;
     * use it to check that a definition whose {@code snapshotState()} is true snapshots correctly. 0 (the default):
     * every transition folds the full history.
     */
    ShadowRun snapshotEvery(int entries);

    /**
     * @throws UnstubbedActivityException in strict mode, when the run reaches an activity with no stub
     * @throws IllegalStateException      when no input was given, or the run exceeds {@link #MAX_TRANSITIONS}
     */
    ShadowRunResult run();
}
