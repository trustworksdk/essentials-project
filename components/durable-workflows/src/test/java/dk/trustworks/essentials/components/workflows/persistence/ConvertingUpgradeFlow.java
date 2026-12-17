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

import java.time.Instant;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;

/**
 * The upgrade of {@link WorkflowUpgradeIT}'s data cases (design *Versioning* point 3b): version 2 changes the reserve
 * step's request and result types, which only a {@link PayloadConversion} lets a version 1 instance cross, and on
 * {@code Fact.Upgraded} looks up the warehouse a version 1 reservation never recorded.
 * <p>
 * Both versions: start reserves, then wait for a {@link Go} to ship; the ship result completes the instance with it.
 */
public class ConvertingUpgradeFlow implements WorkflowDefinition<ConvertingUpgradeFlow.Order, ConvertingUpgradeFlow.State> {
    public static final WorkflowName NAME = WorkflowName.of("ConvertingUpgradeFlow");

    public record Order(String name) {
    }

    public record ReserveV1(String name) {
    }

    public record ReserveV2(String name, int quantity) {
    }

    public record ReservedV1(String reservationId) {
    }

    /** {@code warehouse} is null for a reservation made by version 1 */
    public record ReservedV2(String reservationId, String warehouse) {
    }

    public record Lookup(String reservationId) {
    }

    public record Ship(String name, String warehouse) {
    }

    public record Go(String by) {
    }

    public record State(String name, ReservedV2 reserved, String warehouse) {
    }

    final int version;

    ConvertingUpgradeFlow(int version) {
        this.version = version;
    }

    // each version is its own (anonymous) class: the registry refuses one class registered for two versions (G87)
    static final ConvertingUpgradeFlow V1 = new ConvertingUpgradeFlow(1) {};
    static final ConvertingUpgradeFlow V2 = new ConvertingUpgradeFlow(2) {};

    static final WorkflowUpgrade V1_TO_V2 = new WorkflowUpgrade() {
        @Override
        public WorkflowType from() {
            return V1.type();
        }

        @Override
        public WorkflowType to() {
            return V2.type();
        }

        @Override
        public StepIdMap stepIds() {
            return StepIdMap.identity();
        }

        @Override
        public PayloadConversion payloads() {
            return PayloadConversion.builder()
                                    .request(ReserveV1.class, v1 -> new ReserveV2(v1.name(), 1))
                                    .result("reserve", ReservedV1.class, v1 -> new ReservedV2(v1.reservationId(), null))
                                    .build();
        }
    };

    @Override
    public WorkflowType type() {
        return WorkflowType.of(NAME.toString(), version);
    }

    @Override
    public Set<Class<?>> signalTypes() {
        return Set.of(Go.class);
    }

    @Override
    public State initialState(Order input) {
        return new State(input.name(), null, null);
    }

    @Override
    public State evolve(State state, Fact fact, Instant at) {
        if (version == 1) {
            return state;
        }
        return switch (fact) {
            case ActivityCompleted(var step, var result) when step.is("reserve") -> new State(state.name(), (ReservedV2) result, state.warehouse());
            case ActivityCompleted(var step, var result) when step.is("lookup-warehouse") -> new State(state.name(), state.reserved(), (String) result);
            default -> state;
        };
    }

    @Override
    public List<Effect> decide(State state, Fact fact, Instant at) {
        return switch (fact) {
            case Started _ -> List.of(version == 1 ? schedule("reserve", new ReserveV1(state.name())) : schedule("reserve", new ReserveV2(state.name(), 1)));
            case Upgraded _ when state.reserved() != null && state.reserved().warehouse() == null ->
                    List.of(schedule("lookup-warehouse", new Lookup(state.reserved().reservationId())));
            case SignalReceived(Go _) -> List.of(schedule("ship", new Ship(state.name(), warehouse(state))));
            case ActivityCompleted(var step, var result) when step.is("ship") -> List.of(complete(result));
            case ActivityFailed(var step, var failure) -> List.of(fail("step " + step + " failed: " + failure.message()));
            default -> List.of();
        };
    }

    private static String warehouse(State state) {
        if (state.warehouse() != null) {
            return state.warehouse();
        }
        return state.reserved() == null ? null : state.reserved().warehouse();
    }

    /** Writes the effect row with the request's class as its detail, so a test sees which request type ran */
    @WorkflowActivity(value = "Convert.ReserveV1", transactional = true)
    public static final class ReserveV1Activity implements Activity<ReserveV1, ReservedV1> {
        @Override
        public ReservedV1 execute(ReserveV1 request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, "v1");
            return new ReservedV1("r:" + request.name());
        }
    }

    @WorkflowActivity(value = "Convert.ReserveV2", transactional = true)
    public static final class ReserveV2Activity implements Activity<ReserveV2, ReservedV2> {
        @Override
        public ReservedV2 execute(ReserveV2 request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, "v2:" + request.quantity());
            return new ReservedV2("r:" + request.name(), "wh-reserved");
        }
    }

    @WorkflowActivity(value = "Convert.Lookup", transactional = true)
    public static final class LookupActivity implements Activity<Lookup, String> {
        @Override
        public String execute(Lookup request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, request.reservationId());
            return "wh-looked-up";
        }
    }

    @WorkflowActivity(value = "Convert.Ship", transactional = true)
    public static final class ShipActivity implements Activity<Ship, String> {
        @Override
        public String execute(Ship request, ActivityContext ctx) {
            AbstractWorkflowIT.writeEffect(ctx, String.valueOf(request.warehouse()));
            return "shipped:" + request.warehouse();
        }
    }

    static WorkflowRegistry registry() {
        return new WorkflowRegistry().registerActivity(new ReserveV1Activity())
                                     .registerActivity(new ReserveV2Activity())
                                     .registerActivity(new LookupActivity())
                                     .registerActivity(new ShipActivity())
                                     .register(V1)
                                     .register(V2)
                                     .registerUpgrade(V1_TO_V2);
    }
}
