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
import dk.trustworks.essentials.components.workflows.upgrade.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;

/**
 * The versioned workflow of {@code WorkflowUpgradeIT}. Each instance of this class is one version of
 * {@code UpgradeFlow}, with its own names for the reserve step and the timer:
 * <ul>
 *     <li>{@code Started}: schedule the reserve step (transactional {@link Reserve} or external {@link ReserveExternal},
 *     as the input says), unless the version {@link #dropsReserve}; start the timer when the input has one.</li>
 *     <li>The reserve result: wait for a {@link Go} when the input says so, otherwise schedule {@code ship}. A
 *     {@link #buggy} version asks for the reserve step again with another request, which diverges.</li>
 *     <li>{@link Go}: schedule {@code ship}. The ship result completes with {@code "done"}; the timer firing completes
 *     with {@code "timer:<timer id>"}; a failed step or a cancel fails.</li>
 * </ul>
 */
public class UpgradeFlow implements WorkflowDefinition<UpgradeFlow.Input, UpgradeFlow.Input> {
    public static final WorkflowName NAME = WorkflowName.of("UpgradeFlow");

    /**
     * @param external     the reserve step runs the external {@link ReserveExternalActivity}, else the transactional one
     * @param waitForGo    after the reserve result, wait for a {@link Go} before scheduling {@code ship}
     * @param timer        start the version's timer with this delay; null for none
     */
    public record Input(String name, boolean external, boolean waitForGo, Duration timer) {
    }

    public record Reserve(String name, String prefix) {
    }

    public record ReserveExternal(String name, String prefix) {
    }

    public record Ship(String name) {
    }

    public record Go(String by) {
    }

    final int     version;
    final String  reserveStep;
    final String  timer;
    final String  prefix;
    final boolean buggy;
    final boolean dropsReserve;
    final boolean picky;

    UpgradeFlow(int version, String reserveStep, String timer, String prefix, boolean buggy, boolean dropsReserve, boolean picky) {
        this.version = version;
        this.reserveStep = reserveStep;
        this.timer = timer;
        this.prefix = prefix;
        this.buggy = buggy;
        this.dropsReserve = dropsReserve;
        this.picky = picky;
    }

    /** Version 1: step {@code reserve-stock}, timer {@code deadline} */
    // each version is its own (anonymous) class: the registry refuses one class registered for two versions (G87)
    static final UpgradeFlow V1          = new UpgradeFlow(1, "reserve-stock", "deadline", "reserve:", false, false, false) {};
    /** Version 1 with a bug: the reserve result asks for the reserve step again with another request */
    static final UpgradeFlow V1_BUGGY    = new UpgradeFlow(1, "reserve-stock", "deadline", "reserve:", true, false, false) {};
    /** Version 2: step {@code reserve}, timer {@code deadline-v2} ({@link #V1_TO_V2} renames both) */
    static final UpgradeFlow V2          = new UpgradeFlow(2, "reserve", "deadline-v2", "reserve:", false, false, false) {};
    /** Version 2 with another reserve request: every instance that scheduled the reserve step refuses to replay */
    static final UpgradeFlow V2_OTHER    = new UpgradeFlow(2, "reserve", "deadline-v2", "other:", false, false, false) {};
    /** Version 3: no reserve step at all ({@link #V1_TO_V3} drops it) */
    static final UpgradeFlow V3_NO_STOCK = new UpgradeFlow(3, "reserve-stock", "deadline", "reserve:", false, true, false) {};

    /** Version 2 that asks instances named {@code legacy-...} for another reserve request: those refuse to replay */
    static final UpgradeFlow V2_PICKY    = new UpgradeFlow(2, "reserve", "deadline-v2", "reserve:", false, false, true) {};

    static final StepIdMap RENAME = StepIdMap.builder().rename("reserve-stock", "reserve").rename("deadline", "deadline-v2").build();

    static final WorkflowUpgrade V1_TO_V2 = upgrade(V1, V2, RENAME);
    static final WorkflowUpgrade V1_TO_V3 = upgrade(V1, V3_NO_STOCK, StepIdMap.builder().drop("reserve-stock").build());

    static WorkflowUpgrade upgrade(UpgradeFlow from, UpgradeFlow to, StepIdMap map) {
        return new WorkflowUpgrade() {
            @Override
            public WorkflowType from() {
                return from.type();
            }

            @Override
            public WorkflowType to() {
                return to.type();
            }

            @Override
            public StepIdMap stepIds() {
                return map;
            }
        };
    }

    @Override
    public WorkflowType type() {
        return WorkflowType.of(NAME.toString(), version);
    }

    /** {@link Go} is the only signal; the admin API reads only listed signal types (phase 9) */
    @Override
    public Set<Class<?>> signalTypes() {
        return Set.of(Go.class);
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
            case Started _ -> {
                var effects = new ArrayList<Effect>(2);
                if (!dropsReserve) {
                    var requestPrefix = picky && input.name().startsWith("legacy-") ? "other:" : prefix;
                    effects.add(input.external() ? schedule(reserveStep, new ReserveExternal(input.name(), requestPrefix), RETRY)
                                                 : schedule(reserveStep, new Reserve(input.name(), requestPrefix)));
                }
                if (input.timer() != null) {
                    effects.add(startTimer(timer, input.timer()));
                }
                yield effects;
            }
            case ActivityCompleted(var step, var result) when step.is(reserveStep) && buggy -> List.of(schedule(reserveStep, new Reserve(input.name(), "again:")));
            case ActivityCompleted(var step, var result) when step.is(reserveStep) && input.waitForGo() -> List.of();
            case ActivityCompleted(var step, var result) when step.is(reserveStep) -> List.of(schedule("ship", new Ship(input.name())));
            case SignalReceived(Go _) -> List.of(schedule("ship", new Ship(input.name())));
            case ActivityCompleted(var step, var result) when step.is("ship") -> List.of(complete("done"));
            case TimerFired(var fired) -> List.of(complete("timer:" + fired));
            case ActivityFailed(var step, var failure) -> List.of(fail("step " + step + " failed: " + failure.message()));
            case CancelRequested(var reason) -> List.of(fail("cancelled: " + reason));
            default -> List.of();
        };
    }

    static final ActivityOptions RETRY = ActivityOptions.defaults()
                                                        .withRetry(new RetrySchedule(Duration.ofMillis(100), 1.0, Duration.ofMillis(100), 1000, Set.of()));

    /** Writes the effect row under the step id the attempt runs as, with the idempotency key as its detail */
    @WorkflowActivity(value = "Upgrade.Reserve", transactional = true)
    public static final class ReserveActivity implements Activity<Reserve, String> {
        @Override
        public String execute(Reserve request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, ctx.idempotencyKey());
            return "reserved:" + request.name();
        }
    }

    @WorkflowActivity(value = "Upgrade.Ship", transactional = true)
    public static final class ShipActivity implements Activity<Ship, String> {
        @Override
        public String execute(Ship request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, ctx.idempotencyKey());
            return "shipped:" + request.name();
        }
    }

    /** One attempt of the external reserve step, as the activity saw it */
    public record Attempt(String step, int attempt, String idempotencyKey) {
    }

    /**
     * Per instance name: every attempt is recorded; while {@code fail} is set an attempt throws; while {@code block}
     * is set an attempt waits for the latch.
     */
    static final class Control {
        final List<Attempt>  attempts = new CopyOnWriteArrayList<>();
        volatile boolean     fail;
        final CountDownLatch release  = new CountDownLatch(1);
        final CountDownLatch started  = new CountDownLatch(1);
        volatile boolean     block;
    }

    static final Map<String, Control> CONTROLS = new ConcurrentHashMap<>();

    static Control control(String name) {
        return CONTROLS.computeIfAbsent(name, n -> new Control());
    }

    @WorkflowActivity("Upgrade.ReserveExternal")
    public static final class ReserveExternalActivity implements Activity<ReserveExternal, String> {
        @Override
        public String execute(ReserveExternal request, ActivityContext ctx) throws Exception {
            var control = control(request.name());
            control.attempts.add(new Attempt(ctx.stepId().toString(), ctx.attempt(), ctx.idempotencyKey()));
            control.started.countDown();
            if (control.block && !control.release.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("never released");
            }
            if (control.fail) {
                throw new RuntimeException("planned failure of attempt " + ctx.attempt());
            }
            return "reserved:" + request.name();
        }
    }

    static WorkflowRegistry activities(WorkflowRegistry registry) {
        return registry.registerActivity(new ReserveActivity()).registerActivity(new ShipActivity()).registerActivity(new ReserveExternalActivity());
    }

    /** A registry of the given versions with their activities, and every upgrade between two of them */
    static WorkflowRegistry registry(UpgradeFlow... versions) {
        var registry = activities(new WorkflowRegistry());
        var registered = new HashSet<Integer>();
        for (var version : versions) {
            registry.register(version);
            registered.add(version.version);
        }
        if (registered.contains(1) && registered.contains(2)) {
            registry.registerUpgrade(V1_TO_V2);
        }
        if (registered.contains(1) && registered.contains(3)) {
            registry.registerUpgrade(V1_TO_V3);
        }
        return registry;
    }
}
