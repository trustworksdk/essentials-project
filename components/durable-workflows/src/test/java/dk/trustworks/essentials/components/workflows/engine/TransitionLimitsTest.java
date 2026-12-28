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
import dk.trustworks.essentials.components.workflows.Fact.*;
import dk.trustworks.essentials.components.workflows.engine.TransitionLoopTest.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;

import static dk.trustworks.essentials.components.workflows.Effects.*;
import static org.assertj.core.api.Assertions.*;

/**
 * G49 limits in the transition loop, and the CANCELLING status (G47).
 */
class TransitionLimitsTest {
    static final Instant    T0 = TransitionLoopTest.T0;
    static final WorkflowId ID = TransitionLoopTest.ID;

    /** at most 2 new activities per transition, payloads of at most 10 characters */
    final TransitionLoop loop = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals(),
                                                   DeterminismVerification.off(), TransitionLimits.of(2, 10, payload -> payload.toString().length()));

    static List<Effect> scheduleN(int n) {
        return IntStream.range(0, n).mapToObj(i -> (Effect) schedule("s" + i, "r" + i)).toList();
    }

    @Test
    void the_defaults_are_1000_activities_and_256_kib() {
        assertThat(TransitionLimits.DEFAULT_MAX_SCHEDULED_PER_TRANSITION).isEqualTo(1000);
        assertThat(TransitionLimits.DEFAULT_MAX_PAYLOAD_BYTES).isEqualTo(256 * 1024);
        assertThatThrownBy(() -> TransitionLimits.of(0, 1, p -> 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void too_many_new_activities_refuse_the_transition_and_nothing_is_appended() {
        var definition = new Scripted((s, f) -> scheduleN(3));
        assertThatThrownBy(() -> loop.start(definition, ID, "in", T0))
                .isInstanceOfSatisfying(WorkflowLimitExceededException.class, e -> assertThat(e.limit()).isEqualTo("maxScheduledPerTransition"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("3 new activities").hasMessageContaining("(2)");
        assertThat(loop.store().load(definition.type().name(), ID)).isEmpty();
    }

    @Test
    void re_issued_activities_do_not_count() {
        var definition = new Scripted((s, f) -> f instanceof Started ? scheduleN(2) : scheduleN(2));
        loop.start(definition, ID, "in", T0);
        var again = loop.transition(definition, ID, new SignalReceived("x"), T0.plusSeconds(1));
        assertThat(again.dropped()).hasSize(2);
    }

    @Test
    void an_oversized_input_signal_request_or_result_is_refused() {
        var definition = new Scripted((s, f) -> switch (f) {
            case SignalReceived(var signal) when signal.equals("req") -> List.of(schedule("a", "0123456789x"));
            case SignalReceived(var signal) when signal.equals("res") -> List.of(complete("0123456789x"));
            default -> List.of();
        });
        assertThatThrownBy(() -> loop.start(definition, ID, "0123456789x", T0)).isInstanceOf(WorkflowLimitExceededException.class)
                                                                                .hasMessageContaining("input").hasMessageContaining("11 bytes");
        loop.start(definition, ID, "in", T0);
        assertThatThrownBy(() -> loop.transition(definition, ID, new SignalReceived("0123456789x"), T0)).isInstanceOf(WorkflowLimitExceededException.class)
                                                                                                         .hasMessageContaining("signal");
        assertThatThrownBy(() -> loop.transition(definition, ID, new SignalReceived("req"), T0))
                .isInstanceOfSatisfying(WorkflowLimitExceededException.class, e -> assertThat(e.limit()).isEqualTo("maxPayloadBytes"))
                .hasMessageContaining("request of step 'a'");
        assertThatThrownBy(() -> loop.transition(definition, ID, new SignalReceived("res"), T0)).hasMessageContaining("result");
        assertThat(loop.store().load(definition.type().name(), ID)).hasSize(1);
    }

    @Test
    void the_in_memory_loop_has_no_limits() {
        var definition = new Scripted((s, f) -> scheduleN(1001));
        assertThat(TransitionLoop.inMemory().start(definition, ID, "x".repeat(300_000), T0).recorded()).hasSize(1001);
    }

    @Test
    void a_failure_within_the_limits_is_recorded_unchanged() {
        var atTheLimits = new Failure("t".repeat(TransitionLimits.MAX_FAILURE_TYPE_LENGTH), "m".repeat(TransitionLimits.MAX_FAILURE_MESSAGE_LENGTH), false);
        assertThat(TransitionLimits.bounded(atTheLimits)).isSameAs(atTheLimits);
        var empty = new Failure(null, null, true);
        assertThat(TransitionLimits.bounded(empty)).isSameAs(empty);
    }

    @Test
    void an_oversized_failure_is_cut_with_a_marker_and_cutting_it_again_changes_nothing() {
        var cut = TransitionLimits.bounded(new Failure("t".repeat(600), "m".repeat(5000), true));
        assertThat(cut.message()).hasSize(TransitionLimits.MAX_FAILURE_MESSAGE_LENGTH).startsWith("mmm").endsWith("m [cut from 5000 characters]");
        assertThat(cut.exceptionType()).hasSize(TransitionLimits.MAX_FAILURE_TYPE_LENGTH).startsWith("ttt").endsWith("t [cut from 600 characters]");
        assertThat(cut.timedOut()).isTrue();
        assertThat(TransitionLimits.bounded(cut)).isSameAs(cut);
    }

    @Test
    void a_cut_never_leaves_half_a_surrogate_pair() {
        var emoji = "\uD83D\uDE00".repeat(4000);
        for (var message : List.of(emoji, "x" + emoji)) {
            var cut = TransitionLimits.bounded(new Failure(null, message, false)).message();
            assertThat(cut.length()).isLessThanOrEqualTo(TransitionLimits.MAX_FAILURE_MESSAGE_LENGTH);
            assertThat(cut.codePoints()).noneMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
        }
    }

    // ------------------------------------------------------------------------------------------------ CANCELLING

    @Test
    void a_recorded_cancel_makes_the_instance_cancelling_which_is_not_stopped() {
        var definition = new Scripted((s, f) -> f instanceof Started ? List.of(schedule("a", "r")) : List.of());
        var unlimited = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals());
        unlimited.start(definition, ID, "in", T0);

        var cancelled = unlimited.transition(definition, ID, new CancelRequested("why"), T0.plusSeconds(1));
        assertThat(cancelled.view().status()).isEqualTo(WorkflowInstanceStatus.CANCELLING);
        assertThat(cancelled.view().isStopped()).isFalse();

        var completed = unlimited.transition(definition, ID, new ActivityCompleted(StepId.of("a"), "done"), T0.plusSeconds(2));
        assertThat(completed.ignored()).isFalse();
        assertThat(completed.view().status()).isEqualTo(WorkflowInstanceStatus.CANCELLING);

        var view = unlimited.terminate(definition.type().name(), ID, "stop", T0.plusSeconds(3), unlimited.store().load(definition.type().name(), ID));
        assertThat(view.status()).isEqualTo(WorkflowInstanceStatus.TERMINATED);
    }

    @Test
    void a_cancel_after_the_instance_stopped_leaves_its_status() {
        var definition = new Scripted((s, f) -> List.of(Effects.fail("no")));
        var unlimited = new TransitionLoop(new InMemoryHistoryStore(), ActivityTypeResolver.anyRequest(), RequestEquality.typeNameAndEquals());
        unlimited.start(definition, ID, "in", T0);
        var cancelled = unlimited.transition(definition, ID, new CancelRequested("late"), T0.plusSeconds(1));
        assertThat(cancelled.ignored()).isTrue();
        assertThat(cancelled.view().status()).isEqualTo(WorkflowInstanceStatus.FAILED);
    }
}
