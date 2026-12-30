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
 * <p>
 * <b>From a live instance</b> (phase 8, {@code DurableWorkflows.shadow(type, id)} or {@link #fromHistory}): instead of
 * a start, the run first replays the facts of the instance's history (read through its recorded upgrades) through
 * the chosen definition, at their recorded times, so completed steps replay their recorded results. After every
 * replayed fact the effects the definition asks for must be the effects the history recorded (the check an upgrade
 * runs); when they are not, the run stops at once with {@link ShadowOutcome.Diverged} — the pre-deploy check of a new
 * version against a real instance. Then it continues in shadow as above: every step that is open at the end of the
 * history (scheduled, no result yet) is resolved by its stub, in scheduling order, a claimed attempt in progress
 * included (the real attempt's result is never awaited or seen); pending timers fire on the virtual clock; scripted
 * signals are delivered {@code after} the virtual start, which is the time of the history's last entry. The first
 * {@link ShadowRunResult#replayed()} entries of the trace are the replayed ones. A completed instance replays to
 * {@link ShadowOutcome.Completed}.
 */
public interface ShadowRun {
    /**
     * A shadow run of a definition instance, without a {@code DurableWorkflows}, for unit tests.
     */
    static ShadowRun of(WorkflowDefinition<?, ?> definition) {
        return new DefaultShadowRun(definition);
    }

    /**
     * A shadow run that continues from an existing history (phase 8), without a {@code DurableWorkflows}: what
     * {@code DurableWorkflows.shadow(type, id)} runs on the history it loaded. {@code history} is the history of one
     * generation as it is stored (with its {@code WorkflowUpgraded} records, unmapped); it is copied, never changed.
     *
     * @param definition the version to run; it may differ from the version the history runs (the pre-deploy check)
     * @param id         the instance's id (the step DSL seeds {@code random()} and {@code uuid()} with it)
     * @param generation the history's generation; a {@code continueAsNew} in the shadow starts the one after it
     * @param history    the generation's history; it must start with {@code WorkflowStarted}
     * @throws IllegalArgumentException when the history is empty or does not start with {@code WorkflowStarted}, or
     *                                  its type name is not {@code definition}'s
     */
    static ShadowRun fromHistory(WorkflowDefinition<?, ?> definition, WorkflowId id, int generation, java.util.List<dk.trustworks.essentials.components.workflows.engine.HistoryEvent> history) {
        return new DefaultShadowRun(definition, id, generation, history);
    }

    /**
     * The most transitions one shadow run performs before it gives up.
     */
    int MAX_TRANSITIONS = 10_000;

    /**
     * @throws IllegalStateException on a shadow run from a live instance, whose input is recorded in its history
     */
    ShadowRun input(Object input);

    /**
     * The id the shadow instance runs under. Default {@code shadow-run}. The step DSL seeds {@code random()} and
     * {@code uuid()} with it, so set it to reproduce a live instance's numbers.
     *
     * @throws IllegalStateException on a shadow run from a live instance, which runs under the instance's id
     */
    ShadowRun workflowId(WorkflowId workflowId);

    /**
     * Resolves every step whose request is of {@code requestType}. A stub may throw to fail the attempt; the failure's
     * exception type is the thrown class's name, or the name a {@link StubFailure} carries. A stub for the
     * exact request class wins; otherwise the first registered stub whose type the request is an instance of. A second
     * stub for the same type replaces the first.
     */
    <REQ> ShadowRun stub(Class<REQ> requestType, Function<? super REQ, ?> result);

    /**
     * Delivers a signal when the virtual clock reaches {@code after} past the start.
     */
    ShadowRun signal(Duration after, Object signal);

    /**
     * {@link #signal(Duration, Object)} with a signal id, as {@code DurableWorkflows.signal} takes one: a second signal
     * with the same id, or with an id the live instance already received, is ignored. The trace shows it with no effects.
     *
     * @param signalId at most 256 characters, as for {@code DurableWorkflows.signal}
     * @throws IllegalArgumentException when {@code signalId} is null, blank or longer than 256 characters
     */
    ShadowRun signal(Duration after, Object signal, String signalId);

    /**
     * The virtual instant the run starts at. Default {@link Instant#EPOCH}. Set it when the input carries absolute
     * instants (a market close, a settlement date), so the trace reads in the input's time.
     * <p>
     * From a live instance: where the continuation starts, by default the time of the history's last entry; an
     * instant before that is refused by {@link #run()} ({@link IllegalStateException}).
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
     * Previews an upgrade of a live instance (design *Versioning* point 3b): before the replay, the run applies
     * {@code upgrade} to the history exactly as {@code DurableWorkflows.upgrade} would, on an in-memory copy, step id
     * map, payload conversion and {@code Fact.Upgraded} included. A refused upgrade ends the run with
     * {@link ShadowOutcome.Diverged} carrying the refusal; otherwise the run replays the upgraded history and continues
     * from it, so the trace shows the steps the newer version schedules on {@code Fact.Upgraded}. Nothing is written.
     *
     * @param upgrade the upgrade from the version the history runs to this run's definition's version
     * @throws IllegalStateException    on a shadow run from an input, which has no history to upgrade
     * @throws IllegalArgumentException when {@code upgrade} does not lead to this run's definition's version
     */
    ShadowRun upgrade(dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgrade upgrade);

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
     * @throws IllegalStateException      when no input was given, or the run exceeds {@link #MAX_TRANSITIONS}; from a
     *                                     live instance, when {@link #startingAt} is before the history's last entry
     */
    ShadowRunResult run();
}
