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

import java.time.Instant;
import java.util.*;

/**
 * A workflow written as one method, {@link #run}. The engine calls {@code run} again from the top on every
 * transition; each call ends at the first step that has no result yet, or returns the workflow's result. Only the
 * code between steps must be deterministic: read time with {@link StepContext#now()}, never call services directly.
 * <p>
 * How a call of {@code run} ends decides the transition's effects:
 * <ul>
 *     <li>a step with no result yet: the effects collected up to that step (the engine drops those already in the
 *     history)</li>
 *     <li>{@code run} returns: {@code Complete} with the returned value</li>
 *     <li>{@code throw ctx.failAndCompensate(reason)}, or a {@link StepFailedException} that {@code run} does not
 *     catch (G10): the registered compensations as {@code <step>#compensate} steps in reverse completion order, then
 *     {@code Fail} once every one of them has completed or failed</li>
 *     <li>a cancel was recorded ({@code CancelRequested}, G46): the run's other effects are dropped; every step
 *     whose compensation the run registered is compensated in reverse completion order, then {@code Fail}
 *     "cancelled: &lt;reason&gt;" once every compensation has closed and no step that was running at the cancel is
 *     still open. Such a step that completes is compensated too; one that fails needs no compensation</li>
 *     <li>{@code throw ctx.continueAsNew(input)}: {@code ContinueAsNew} (refused as a divergence until phase 8)</li>
 *     <li>any other exception: the transition fails and nothing is recorded</li>
 *     <li>the run swallowed the engine's {@link StepSuspension}: the transition fails with
 *     {@link SuspensionSwallowedException}</li>
 * </ul>
 *
 * @param <INPUT>  the input the workflow is started with
 * @param <RESULT> the workflow's result
 */
public abstract class StepWorkflow<INPUT, RESULT> implements WorkflowDefinition<INPUT, StepJournal> {
    /**
     * Called by the engine on every transition, never by application code.
     */
    protected abstract RESULT run(INPUT input, StepContext ctx);

    /**
     * A journal without a workflow id: {@link StepContext#workflowId()} then throws. The engine uses
     * {@link #initialState(WorkflowId, Object)}.
     */
    @Override
    public final StepJournal initialState(INPUT input) {
        return new StepJournal(null, input);
    }

    @Override
    public final StepJournal initialState(WorkflowId id, INPUT input) {
        return new StepJournal(id, input);
    }

    @Override
    public final StepJournal evolve(StepJournal journal, Fact fact, Instant at) {
        journal.record(fact, at);
        return journal;
    }

    /**
     * Replays {@link #run} against the journal. After a {@code CancelRequested} the run's own outcome is discarded
     * (G46): see {@link Replay#cancelAndFail}.
     */
    @Override
    public final List<Effect> decide(StepJournal journal, Fact fact, Instant at) {
        var replay = new Replay(journal);
        var effects = replay(journal, replay);
        var cancelReason = journal.cancelRequested();
        if (cancelReason.isEmpty()) {
            return effects;
        }
        return replay.cancelAndFail("cancelled: " + cancelReason.get(), openAtCancel(journal));
    }

    /**
     * The steps the run had scheduled when the cancel was folded (re-running it against the journal as it was then)
     * and that have not closed since.
     */
    private Set<StepId> openAtCancel(StepJournal journal) {
        var before = journal.before(journal.cancelSeq());
        var open = new LinkedHashSet<StepId>();
        for (var effect : replay(before, new Replay(before))) {
            if (effect instanceof Effect.ScheduleActivity schedule && journal.closure(schedule.step()) == null) {
                open.add(schedule.step());
            }
        }
        return open;
    }

    @SuppressWarnings("unchecked")
    private List<Effect> replay(StepJournal journal, Replay replay) {
        RESULT result;
        try {
            result = run((INPUT) journal.input(), replay);
        } catch (StepSuspension suspension) {
            if (suspension != replay.suspension()) {
                throw replay.swallowed(suspension);
            }
            return replay.effects();
        } catch (WorkflowFailedException e) {
            replay.checkNotSuspended(e);
            if (e.isContinueAsNew()) {
                return replay.continueAsNewEffects(e.continueAsNewInput());
            }
            return replay.compensateAndFail(e.getMessage());
        } catch (StepFailedException e) {
            replay.checkNotSuspended(e);
            return replay.compensateAndFail(e.getMessage());
        } catch (RuntimeException | Error e) {
            replay.checkNotSuspended(e);
            throw e;
        } catch (Throwable t) {
            replay.checkNotSuspended(t);
            throw new IllegalStateException("run of " + getClass().getName() + " threw " + t, t);
        }
        replay.checkNotSuspended(null);
        return replay.complete(result);
    }
}
