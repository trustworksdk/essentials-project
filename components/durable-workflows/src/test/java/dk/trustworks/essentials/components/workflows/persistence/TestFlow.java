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
import java.util.concurrent.atomic.AtomicInteger;

import static dk.trustworks.essentials.components.workflows.Effects.*;

/**
 * A small Decider for the engine's integration tests. Steps {@code a} then {@code b}, then completes with
 * {@code "done"}; {@code waitForSignal} waits for a {@link Go} before step {@code a}; {@code timer} instead waits on a
 * timer and completes with {@code "timer"}. A failed step or a cancel fails the workflow.
 */
public final class TestFlow implements WorkflowDefinition<TestFlow.Input, TestFlow.Input> {
    public static final WorkflowName NAME = WorkflowName.of("TestFlow");

    /**
     * @param failTimes     how many attempts of step {@code a} throw before one succeeds
     * @param maxAttempts   step {@code a}'s {@code RetrySchedule.maxAttempts}
     * @param nonRetryable  whether step {@code a}'s failure stops retries at once
     * @param timer         wait this long on timer {@code t}, then complete; null: run the steps
     */
    public record Input(String name, int failTimes, int maxAttempts, boolean nonRetryable, boolean waitForSignal, Duration timer) {
        static Input steps(String name) {
            return new Input(name, 0, 3, false, false, null);
        }
    }

    public record StepA(String name, int failTimes) {}

    public record StepB(String name) {}

    public record Go(String by) {}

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
            case Started _ when input.timer() != null -> List.of(startTimer("t", input.timer()));
            case Started _ when input.waitForSignal() -> List.of();
            case Started _, SignalReceived(Go _) -> List.of(scheduleA(input));
            case TimerFired(var timer) when timer.is("t") -> List.of(complete("timer"));
            case ActivityCompleted(var step, var result) when step.is("a") -> List.of(schedule("b", new StepB(input.name())));
            case ActivityCompleted(var step, var result) when step.is("b") -> List.of(complete("done"));
            case ActivityFailed(var step, var failure) -> List.of(fail("step " + step + " failed: " + failure.message()));
            case CancelRequested(var reason) -> List.of(fail("cancelled: " + reason));
            default -> List.of();
        };
    }

    private static Effect scheduleA(Input input) {
        var retry = new RetrySchedule(Duration.ofMillis(50), 1.0, Duration.ofMillis(50), input.maxAttempts(),
                                      input.nonRetryable() ? Set.of(IllegalStateException.class) : Set.of());
        return schedule("a", new StepA(input.name(), input.failTimes()), ActivityOptions.defaults().withRetry(retry));
    }

    /** Fails {@code failTimes} attempts per workflow, after writing its effect row, so a test sees the write roll back */
    @WorkflowActivity(value = "Test.StepA", transactional = true)
    public static final class StepAActivity implements Activity<StepA, String> {
        static final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();

        @Override
        public String execute(StepA request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, "attempt " + ctx.attempt());
            if (attempts.computeIfAbsent(request.name(), n -> new AtomicInteger()).incrementAndGet() <= request.failTimes()) {
                throw new IllegalStateException("planned failure of attempt " + ctx.attempt());
            }
            return "a:" + request.name();
        }
    }

    @WorkflowActivity(value = "Test.StepB", transactional = true)
    public static final class StepBActivity implements Activity<StepB, String> {
        @Override
        public String execute(StepB request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, "b");
            return "b:" + request.name();
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new TestFlow()).registerActivity(new StepAActivity()).registerActivity(new StepBActivity());
    }
}
