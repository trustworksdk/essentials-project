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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.dsl.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * A step workflow for the phase 5 integration tests (compensation, cancel, limits, rollback-only activities). The
 * input's {@code scenario} picks what {@link #run} does; per-test hooks are keyed by the input's {@code key}.
 */
public final class PhaseFiveFlow extends StepWorkflow<PhaseFiveFlow.Input, String> {
    public static final WorkflowName  NAME   = WorkflowName.of("PhaseFiveFlow");
    public static final AggregateType PROBES = AggregateType.of("Probes");

    public record Input(String key, String scenario) {
    }

    /** Writes an effect row and returns {@code "did <label>"} */
    public record Do(String key, String label) {
    }

    /** A compensation: writes an effect row and returns {@code "undid <label>"} */
    public record Undo(String key, String label) {
    }

    /** Writes an effect row, then always throws */
    public record Boom(String key) {
    }

    /** An external step that waits on {@link #RELEASE} */
    public record Blocked(String key) {
    }

    /** Writes an effect row and returns a result of {@code size} characters */
    public record Big(String key, int size) {
    }

    /** An asynchronous step the test completes */
    public record Later(String key) {
    }

    /** Rollback-only: writes an effect row and returns {@code "dry-run ok"} */
    public record DryRun(String key) {
    }

    /** Rollback-only: tries to append to {@link #PROBES}, swallows the refusal and returns */
    public record DryAppend(String key) {
    }

    public record Probe(String where) {
    }

    static final Map<String, CountDownLatch>   RUNNING     = new ConcurrentHashMap<>();
    static final Map<String, CountDownLatch>   RELEASE     = new ConcurrentHashMap<>();
    static final Map<String, CountDownLatch>   BEGUN       = new ConcurrentHashMap<>();
    static final Map<String, String>           OBSERVED    = new ConcurrentHashMap<>();
    static final Map<String, Throwable>        SWALLOWED   = new ConcurrentHashMap<>();
    static volatile EventStore                 EVENT_STORE;

    static final Duration WAIT = Duration.ofSeconds(20);

    @Override
    public WorkflowType type() {
        return WorkflowType.of(NAME.toString(), 1);
    }

    @Override
    protected String run(Input input, StepContext ctx) {
        var key = input.key();
        return switch (input.scenario()) {
            case "failAndCompensate" -> {
                ctx.step("a", new Do(key, "a"), String.class, r -> new Undo(key, "a"));
                ctx.step("b", new Do(key, "b"), String.class, r -> new Undo(key, "b"));
                throw ctx.failAndCompensate("out of stock");
            }
            case "exhausted" -> {
                ctx.step("a", new Do(key, "a"), String.class, r -> new Undo(key, "a"));
                var retry = new RetrySchedule(Duration.ofMillis(10), 1.0, Duration.ofMillis(10), 2, Set.of());
                yield ctx.step("pay", new Boom(key), String.class, ActivityOptions.defaults().withRetry(retry));
            }
            case "cancelOpen" -> {
                ctx.step("a", new Do(key, "a"), String.class, r -> new Undo(key, "a"));
                ctx.step("wait", new Blocked(key), String.class, r -> new Undo(key, "wait"));
                yield ctx.step("after", new Do(key, "after"), String.class);
            }
            case "cancelWaiting" -> {
                ctx.awaitSignal("go", String.class);
                yield ctx.step("a", new Do(key, "a"), String.class);
            }
            case "fanOutOnStart" -> fanOut(key, ctx);
            case "fanOutAfterStep" -> {
                ctx.step("a", new Do(key, "a"), String.class);
                yield fanOut(key, ctx);
            }
            case "bigResult" -> ctx.step("big", new Big(key, 500), String.class);
            case "asyncCompletion" -> ctx.step("later", new Later(key), String.class);
            case "dryRun" -> ctx.step("dry", new DryRun(key), String.class);
            case "dryAppend" -> ctx.step("dry", new DryAppend(key), String.class);
            default -> throw new IllegalArgumentException("Unknown scenario " + input.scenario());
        };
    }

    private static String fanOut(String key, StepContext ctx) {
        var f1 = ctx.async("f1", new Do(key, "f1"), String.class);
        var f2 = ctx.async("f2", new Do(key, "f2"), String.class);
        var f3 = ctx.async("f3", new Do(key, "f3"), String.class);
        ctx.all(f1, f2, f3);
        return "fanned out";
    }

    private static void await(Map<String, CountDownLatch> latches, String key) throws InterruptedException {
        if (!latches.computeIfAbsent(key, k -> new CountDownLatch(1)).await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
            throw new AssertionError("latch not released in time");
        }
    }

    @WorkflowActivity(value = "PhaseFive.Do", transactional = true)
    public static final class DoActivity implements Activity<Do, String> {
        @Override
        public String execute(Do request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.label());
            return "did " + request.label();
        }
    }

    @WorkflowActivity(value = "PhaseFive.Undo", transactional = true)
    public static final class UndoActivity implements Activity<Undo, String> {
        @Override
        public String execute(Undo request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.label());
            return "undid " + request.label();
        }
    }

    @WorkflowActivity(value = "PhaseFive.Boom", transactional = true)
    public static final class BoomActivity implements Activity<Boom, String> {
        @Override
        public String execute(Boom request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, "attempt " + ctx.attempt());
            throw new IllegalStateException("boom on attempt " + ctx.attempt());
        }
    }

    @WorkflowActivity("PhaseFive.Blocked")
    public static final class BlockedActivity implements Activity<Blocked, String> {
        @Override
        public String execute(Blocked request, ActivityContext ctx) throws Exception {
            RUNNING.computeIfAbsent(request.key(), k -> new CountDownLatch(1)).countDown();
            await(RELEASE, request.key());
            return "released";
        }
    }

    @WorkflowActivity(value = "PhaseFive.Big", transactional = true)
    public static final class BigActivity implements Activity<Big, String> {
        @Override
        public String execute(Big request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, "big");
            return "x".repeat(request.size());
        }
    }

    @WorkflowActivity("PhaseFive.Later")
    public static final class LaterActivity implements AsyncActivity<Later> {
        @Override
        public void begin(Later request, ActivityContext ctx) {
            BEGUN.computeIfAbsent(request.key(), k -> new CountDownLatch(1)).countDown();
        }
    }

    @WorkflowActivity(value = "PhaseFive.DryRun", transactional = true, rollbackOnly = true)
    public static final class DryRunActivity implements Activity<DryRun, String> {
        @Override
        public String execute(DryRun request, ActivityContext ctx) {
            OBSERVED.put(request.key(), Thread.currentThread().getName());
            AbstractWorkflowIT.writeEffect(ctx, "dry");
            return "dry-run ok";
        }
    }

    @WorkflowActivity(value = "PhaseFive.DryAppend", transactional = true, rollbackOnly = true)
    public static final class DryAppendActivity implements Activity<DryAppend, String> {
        @Override
        public String execute(DryAppend request, ActivityContext ctx) {
            try {
                EVENT_STORE.appendToStream(PROBES, "p-inside", new Probe("inside"));
            } catch (RuntimeException e) {
                SWALLOWED.put(request.key(), e);
            }
            return "swallowed the refusal";
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().register(new PhaseFiveFlow())
                                     .registerActivity(new DoActivity())
                                     .registerActivity(new UndoActivity())
                                     .registerActivity(new BoomActivity())
                                     .registerActivity(new BlockedActivity())
                                     .registerActivity(new BigActivity())
                                     .registerActivity(new LaterActivity())
                                     .registerActivity(new DryRunActivity())
                                     .registerActivity(new DryAppendActivity());
    }
}
