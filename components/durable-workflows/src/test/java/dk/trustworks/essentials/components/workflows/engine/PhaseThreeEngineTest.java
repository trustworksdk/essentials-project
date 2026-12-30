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

package dk.trustworks.essentials.components.workflows.engine;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.persistence.WorkflowJson;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static org.assertj.core.api.Assertions.*;

/**
 * What phase 3 added to the engine: JSON request equality (G4), termination (G1), attempts in the view.
 */
class PhaseThreeEngineTest {
    static final Instant AT = Instant.parse("2026-12-14T09:00:00Z");

    record Charge(String account, java.math.BigDecimal amount) {}

    record OtherCharge(String account, java.math.BigDecimal amount) {}

    /** No equals(): {@code Objects.equals} would call two equal requests different */
    static final class Opaque {
        public final String value;

        Opaque(String value) {
            this.value = value;
        }
    }

    record WithOpaque(Opaque opaque) {}

    @Test
    void json_request_equality_compares_type_name_and_json() {
        var equality = RequestEquality.json(WorkflowJson.mapper());
        assertThat(equality.equal(new Charge("a", new java.math.BigDecimal("1.0")), new Charge("a", new java.math.BigDecimal("1.0")))).isTrue();
        assertThat(equality.equal(new Charge("a", java.math.BigDecimal.ONE), new Charge("b", java.math.BigDecimal.ONE))).isFalse();
        assertThat(equality.equal(new Charge("a", java.math.BigDecimal.ONE), new OtherCharge("a", java.math.BigDecimal.ONE))).isFalse();
        assertThat(equality.equal(new WithOpaque(new Opaque("x")), new WithOpaque(new Opaque("x")))).isTrue();
        assertThat(RequestEquality.typeNameAndEquals().equal(new WithOpaque(new Opaque("x")), new WithOpaque(new Opaque("x")))).isFalse();
        assertThat(equality.equal(null, null)).isTrue();
        assertThat(equality.equal(null, new Charge("a", java.math.BigDecimal.ONE))).isFalse();
    }

    static final class TimerFlow implements WorkflowDefinition<String, String> {
        @Override
        public WorkflowType type() {
            return WorkflowType.of("TimerFlow", 1);
        }

        @Override
        public String initialState(String input) {
            return input;
        }

        @Override
        public String evolve(String state, Fact fact, Instant at) {
            return state;
        }

        @Override
        public List<Effect> decide(String state, Fact fact, Instant at) {
            return fact instanceof Fact.Started ? List.of(startTimer("t", Duration.ofHours(1)), schedule("a", new Charge("x", java.math.BigDecimal.ONE)))
                                                : List.of(complete("done"));
        }
    }

    @Test
    void terminate_stops_the_instance_drops_its_timers_and_ignores_later_facts() {
        var loop = TransitionLoop.inMemory();
        var id = WorkflowId.of("w-1");
        var name = WorkflowName.of("TimerFlow");
        loop.start(new TimerFlow(), id, "in", AT);
        assertThatThrownBy(() -> loop.terminate(name, WorkflowId.of("unknown"), "x", AT, List.of())).isInstanceOf(IllegalStateException.class);

        var view = loop.terminate(name, id, "operator", AT.plusSeconds(1), loop.store().load(name, id));
        assertThat(view.status()).isEqualTo(WorkflowInstanceStatus.TERMINATED);
        assertThat(view.stopReason()).contains("operator");
        assertThat(view.pendingTimers()).isEmpty();
        assertThat(view.isStopped()).isTrue();

        var later = loop.transition(new TimerFlow(), id, new Fact.TimerFired(TimerId.of("t")), AT.plusSeconds(2));
        assertThat(later.ignored()).isTrue();
        assertThatThrownBy(() -> loop.terminate(name, id, "again", AT, loop.store().load(name, id))).isInstanceOf(IllegalStateException.class)
                                                                                                   .hasMessageContaining("TERMINATED");
    }

    @Test
    void the_view_counts_failed_attempts_and_timestamps() {
        var step = StepId.of("a");
        var view = HistoryView.of(List.of(new WorkflowStarted(WorkflowType.of("X", 1), "in", AT),
                                          new ActivityScheduled(step, "T", "req", ActivityOptions.defaults(), AT),
                                          new ActivityStarted(step, 1, "node", AT.plusSeconds(60), AT),
                                          new ActivityAttemptFailed(step, 1, Failure.of(new IllegalStateException("x")), AT.plusSeconds(1), AT.plusMillis(5))));
        assertThat(view.currentAttempt(step)).isEqualTo(2);
        assertThat(view.currentAttempt(StepId.of("b"))).isEqualTo(1);
        assertThat(view.isOpen(step)).isTrue();
        assertThat(view.startedAt()).contains(AT);
        assertThat(view.lastTransitionAt()).contains(AT.plusMillis(5));

        var continued = HistoryView.of(List.of(new WorkflowStarted(WorkflowType.of("X", 1), "in", AT), new WorkflowContinuedAsNew("next", 1, AT)));
        assertThat(continued.isStopped()).isTrue();
    }
}
