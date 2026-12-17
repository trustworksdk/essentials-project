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
package dk.trustworks.essentials.components.boot.autoconfigure.workflows;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.Fact.*;
import dk.trustworks.essentials.components.workflows.activity.*;

import java.time.Instant;
import java.util.List;

import static dk.trustworks.essentials.components.workflows.Effects.*;

/** One transactional step, then complete with its result */
public final class GreetingFlow implements WorkflowDefinition<GreetingFlow.Input, GreetingFlow.Input> {
    public record Input(String name) {}

    public record Greet(String name) {}

    @Override
    public WorkflowType type() {
        return WorkflowType.of("GreetingFlow", 1);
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
            case Started _ -> List.of(schedule("greet", new Greet(input.name())));
            case ActivityCompleted(_, var result) -> List.of(complete(result));
            case ActivityFailed(_, var failure) -> List.of(fail(failure.message()));
            default -> List.of();
        };
    }

    /** Second version, registered from a registrar in the tests */
    public static final class V2 implements WorkflowDefinition<Input, Input> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("GreetingFlow", 2);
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
        public List<Effect> decide(Input state, Fact fact, Instant at) {
            return new GreetingFlow().decide(state, fact, at);
        }
    }

    public record DryRun(String name) {}

    /** One rollback-only step, then complete with its result */
    public static final class DryRunFlow implements WorkflowDefinition<Input, Input> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("GreetingDryRunFlow", 1);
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
                case Started _ -> List.of(schedule("dry-run", new DryRun(input.name())));
                case ActivityCompleted(_, var result) -> List.of(complete(result));
                case ActivityFailed(_, var failure) -> List.of(fail(failure.message()));
                default -> List.of();
            };
        }
    }

    /** Rollback-only: writes the same greetings row as {@link GreetActivity}, in a unit of work that is always rolled back */
    @WorkflowActivity(value = "Greeting.DryRun", transactional = true, rollbackOnly = true)
    public static class DryRunActivity implements Activity<DryRun, String> {
        private final org.springframework.jdbc.core.JdbcTemplate jdbc;

        public DryRunActivity(org.springframework.jdbc.core.JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public String execute(DryRun request, ActivityContext ctx) {
            jdbc.update("INSERT INTO greetings (workflow_id, greeting) VALUES (?, ?)", ctx.workflowId().toString(), "dry run " + request.name());
            return "dry run " + request.name();
        }
    }

    /** Transactional: its work commits with the transition that records its result */
    @WorkflowActivity(value = "Greeting.Greet", transactional = true)
    public static class GreetActivity implements Activity<Greet, String> {
        private final org.springframework.jdbc.core.JdbcTemplate jdbc;

        public GreetActivity(org.springframework.jdbc.core.JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public String execute(Greet request, ActivityContext ctx) {
            if (jdbc != null) {
                jdbc.update("INSERT INTO greetings (workflow_id, greeting) VALUES (?, ?)", ctx.workflowId().toString(), "hello " + request.name());
            }
            return "hello " + request.name();
        }
    }
}
