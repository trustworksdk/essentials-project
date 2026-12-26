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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.Fact.*;
import dk.trustworks.essentials.components.workflows.activity.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static dk.trustworks.essentials.components.workflows.Effects.*;

/**
 * A one-step Decider for the external-activity integration tests: step {@code x} runs the external activity
 * {@link ExternalActivity} (or, with {@code async}, the asynchronous {@link AsyncExternalActivity}) with the input's
 * lease, start-to-close timeout and attempts, then completes with its result. A failed step fails the workflow.
 * <p>
 * What an attempt does is set per test, keyed by the input's {@code key}, in {@link #BEHAVIOURS} /
 * {@link #ASYNC_BEHAVIOURS}. The retry schedule waits 50 ms between attempts and never retries an
 * {@code IllegalStateException}.
 */
public final class ExternalFlow implements WorkflowDefinition<ExternalFlow.Input, ExternalFlow.Input> {
    public static final WorkflowName NAME = WorkflowName.of("ExternalFlow");
    public static final StepId       STEP = StepId.of("x");
    /** A step result that keeps the instance running after the step closed, until a signal completes it */
    public static final String       WAIT_FOR_SIGNAL = "wait-for-signal";

    public record Input(String key, boolean async, long leaseMillis, long startToCloseMillis, int maxAttempts) {
    }

    public record Run(String key) {
    }

    public record RunAsync(String key) {
    }

    public record Progress(int done) {
    }

    @FunctionalInterface
    public interface Behaviour {
        String run(Run request, ActivityContext ctx) throws Exception;
    }

    @FunctionalInterface
    public interface AsyncBehaviour {
        void begin(RunAsync request, ActivityContext ctx) throws Exception;
    }

    static final Map<String, Behaviour>      BEHAVIOURS       = new ConcurrentHashMap<>();
    static final Map<String, AsyncBehaviour> ASYNC_BEHAVIOURS = new ConcurrentHashMap<>();

    @Override
    public WorkflowType type() {
        return WorkflowType.of(NAME.toString(), 1);
    }

    @Override
    public Input initialState(Input input) {
        return input;
    }

    @Override
    public Input evolve(Input state, Fact fact, Instant at) {
        return state;
    }

    @Override
    public List<Effect> decide(Input input, Fact fact, Instant at) {
        return switch (fact) {
            case Started _ -> List.of(schedule(STEP.toString(), input.async() ? new RunAsync(input.key()) : new Run(input.key()), options(input)));
            case ActivityCompleted(var step, var result) when WAIT_FOR_SIGNAL.equals(result) -> List.of();
            case ActivityCompleted(var step, var result) -> List.of(complete(result));
            case SignalReceived(var signal) -> List.of(complete(signal));
            case ActivityFailed(var step, var failure) -> List.of(fail("step " + step + " failed: " + failure.message()));
            default -> List.of();
        };
    }

    private static ActivityOptions options(Input input) {
        var retry = new RetrySchedule(Duration.ofMillis(50), 1.0, Duration.ofMillis(50), input.maxAttempts(), Set.of(IllegalStateException.class));
        return ActivityOptions.defaults()
                              .withRetry(retry)
                              .withLeaseDuration(Duration.ofMillis(input.leaseMillis()))
                              .withStartToCloseTimeout(Duration.ofMillis(input.startToCloseMillis()));
    }

    @WorkflowActivity("Test.External")
    public static final class ExternalActivity implements Activity<Run, String> {
        @Override
        public String execute(Run request, ActivityContext ctx) throws Exception {
            return BEHAVIOURS.get(request.key()).run(request, ctx);
        }
    }

    @WorkflowActivity("Test.Async")
    public static final class AsyncExternalActivity implements AsyncActivity<RunAsync> {
        @Override
        public void begin(RunAsync request, ActivityContext ctx) throws Exception {
            ASYNC_BEHAVIOURS.get(request.key()).begin(request, ctx);
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new ExternalFlow()).registerActivity(new ExternalActivity()).registerActivity(new AsyncExternalActivity());
    }
}
