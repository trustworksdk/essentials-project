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

package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.test_data.*;
import org.junit.jupiter.api.Test;

import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Gate row I14 through {@link EventReactor}: an event whose reaction always fails is parked
 * with its aggregate's later events behind it; every other event reaches its reaction at least once. Also arm (c) for the
 * periodic path, dispatch on a payload's supertype, and where {@link EventReactor#reset(StartFrom)} resumes (a reset that
 * fails is {@link EventReactorTest}'s).
 */
class EventReactorIT extends AbstractProcessorIT {
    private static final long X = 37;

    @Test
    void f_an_event_whose_reaction_always_fails_is_parked_and_the_rest_delivered() throws Exception {
        arm(Set.of(), -1);
    }

    @Test
    void must_fail_f_PROCESSOR_SWALLOWS_FAILURE() {
        assertThatThrownBy(() -> arm(Set.of(ProcessorMutant.PROCESSOR_SWALLOWS_FAILURE), -1)).isInstanceOf(AssertionError.class);
    }

    @Test
    void c_an_event_that_cannot_be_deserialized_is_parked() throws Exception {
        arm(Set.of(), X);
    }

    @Test
    void f_a_connection_error_the_reaction_throws_is_retried_then_parked_like_any_failure() throws Exception {
        // the reaction's own I/O-classified failure, wrapped, is not the engine's I/O failure retried forever
        arm(Set.of(), -1, () -> new IllegalStateException("calling out failed", new SQLTransientConnectionException("the reaction's own connection", "08006")));
    }

    @Test
    void reset_to_the_first_global_order_delivers_every_event_again_and_leaves_the_reactor_running() throws SQLException {
        appendEvents(-1);
        var received = new CopyOnWriteArrayList<Long>();
        var reactor  = recordingReactor(received);
        reactor.start();
        try {
            awaitTrue("every event delivered", Duration.ofSeconds(10), () -> Set.copyOf(received).size() == EVENTS);
            received.clear();

            assertThat(reactor.reset(StartFrom.globalOrder(1))).isTrue();

            assertThat(reactor.isRunning()).isTrue();
            awaitTrue("every event delivered again", Duration.ofSeconds(10), () -> Set.copyOf(received).size() == EVENTS);
        } finally {
            reactor.stop();
        }
    }

    @Test
    void reset_to_the_head_skips_exactly_the_unhandled_events() throws SQLException {
        appendEvents(-1);
        var received = new CopyOnWriteArrayList<Long>();
        var reactor  = recordingReactor(received);
        reactor.start();
        try {
            awaitTrue("every event delivered", Duration.ofSeconds(10), () -> Set.copyOf(received).size() == EVENTS);
            reactor.stop();
            received.clear();
            appendOne(ORDERS, "o1", new Added("o1", 1));
            appendOne(ORDERS, "o2", new Added("o2", 2));

            assertThat(reactor.reset(StartFrom.head())).isTrue();

            assertThat(reactor.isRunning()).as("a stopped reactor stays stopped").isFalse();
            assertThat(resumePoint(reactor.key())).isEqualTo(EVENTS + 3);
            reactor.start();
            appendOne(ORDERS, "o3", new Added("o3", 3));
            // One too low would deliver EVENTS + 2 before it, one too high would never deliver it
            awaitTrue("the next append delivered", Duration.ofSeconds(10), () -> received.contains(EVENTS + 3L));
            assertThat(received).containsExactly(EVENTS + 3L);
        } finally {
            reactor.stop();
        }
    }

    @Test
    void reset_before_the_first_start_returns_false_and_starts_nothing() throws SQLException {
        var reactor = recordingReactor(new CopyOnWriteArrayList<>());

        assertThat(reactor.reset(StartFrom.head())).isFalse();
        assertThat(reactor.reset(StartFrom.globalOrder(1))).isFalse();

        assertThat(reactor.isRunning()).isFalse();
        assertThat(resumePoint(reactor.key())).as("no progress row was created").isZero();
    }

    private EventReactor recordingReactor(List<Long> received) {
        return EventReactor.builder("order-notifier", ORDERS)
                           .on(OrderEvent.class, event -> received.add(event.globalOrder().longValue()))
                           .errors(errors())
                           .build(eventLog, serializer);
    }

    private void arm(Set<ProcessorMutant> mutants, long unknownAt) throws Exception {
        arm(mutants, unknownAt, () -> new IllegalStateException("always fails"));
    }

    private void arm(Set<ProcessorMutant> mutants, long unknownAt, Supplier<RuntimeException> failure) throws Exception {
        appendEvents(unknownAt);
        var received = ConcurrentHashMap.<Long>newKeySet();
        var reactor = EventReactor.builder("order-notifier", ORDERS)
                                  // dispatched on the payload's interface
                                  .on(OrderEvent.class, event -> {
                                      if (event.globalOrder().longValue() == X) {
                                          throw failure.get();
                                      }
                                      received.add(event.globalOrder().longValue());
                                  })
                                  .errors(errors())
                                  .seams(seams(mutants, Set.of()))
                                  .build(eventLog, serializer);
        reactor.start();
        try {
            var key  = reactor.key();
            var tail = tailOf(X);
            awaitTrue("the head parked and every other event delivered", Duration.ofSeconds(10),
                      () -> received.size() == EVENTS - tail.size() && parked(key).stream().anyMatch(row -> row.globalOrder() == X));
            var rows = parked(key);
            var head = rows.stream().filter(row -> row.globalOrder() == X).findFirst().orElseThrow();
            assertThat(head.attempts()).isEqualTo(errors().retryAttempts() + 1);
            awaitTrue("the held events parked behind the head", Duration.ofSeconds(10),
                      () -> parked(key).stream().map(ParkedRow::globalOrder).toList().containsAll(tail));
            assertThat(received).doesNotContainAnyElementsOf(tail);
            assertThat(reactor.definition().consistency()).isEqualTo(ConsistencyMode.FRESH);
            assertThat(reactor.definition().ownership()).isEqualTo(Ownership.exclusive());
        } finally {
            reactor.stop();
        }
    }
}
