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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptorChain;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.operations.AppendToStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.RollbackOnlyAppendRefusedException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * G50 without a database: a fake unit-of-work factory that keeps the current unit of work per thread.
 */
class RollbackOnlyActivitiesTest {
    final ThreadLocal<EventStoreUnitOfWork> current    = new ThreadLocal<>();
    final AtomicInteger                     rollbacks  = new AtomicInteger();
    final AtomicInteger                     proceeded  = new AtomicInteger();

    @SuppressWarnings("unchecked")
    final EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> factory = (EventStoreUnitOfWorkFactory<EventStoreUnitOfWork>) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{EventStoreUnitOfWorkFactory.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getOrCreateNewUnitOfWork" -> {
                    var uow = (EventStoreUnitOfWork) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{EventStoreUnitOfWork.class},
                                                                            (p, m, a) -> switch (m.getName()) {
                                                                                case "rollback" -> {
                                                                                    rollbacks.incrementAndGet();
                                                                                    current.remove();
                                                                                    yield null;
                                                                                }
                                                                                case "hashCode" -> System.identityHashCode(p);
                                                                                case "equals" -> p == a[0];
                                                                                default -> null;
                                                                            });
                    current.set(uow);
                    yield uow;
                }
                case "getCurrentUnitOfWork" -> Optional.ofNullable(current.get());
                default -> throw new UnsupportedOperationException(method.getName());
            });

    final RollbackOnlyActivities rollbackOnly = new RollbackOnlyActivities(factory);

    AggregateEventStream<String> append() {
        EventStoreInterceptorChain<AppendToStream<String>, AggregateEventStream<String>> chain = new EventStoreInterceptorChain<>() {
            public AggregateEventStream<String> proceed() {
                proceeded.incrementAndGet();
                return null;
            }

            public AppendToStream<String> operation() {
                return null;
            }

            public dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore eventStore() {
                return null;
            }
        };
        return rollbackOnly.intercept(new AppendToStream<>(AggregateType.of("Orders"), "o-1", List.of("e")), chain);
    }

    @Test
    void the_activity_runs_in_its_own_unit_of_work_on_another_thread_which_is_rolled_back() {
        var caller = Thread.currentThread();
        var result = rollbackOnly.run("DryRun", Optional.empty(), () -> {
            assertThat(Thread.currentThread()).isNotSameAs(caller);
            assertThat(current.get()).isNotNull();
            return "preview";
        });
        assertThat(result).isEqualTo(new RollbackOnlyActivities.Result("preview", null));
        assertThat(rollbacks).hasValue(1);
    }

    @Test
    void an_append_inside_is_refused_before_it_proceeds_even_when_the_activity_swallows_it() {
        var result = rollbackOnly.run("DryRun", Optional.empty(), () -> {
            try {
                append();
            } catch (RollbackOnlyAppendRefusedException swallowed) {
                // the attempt still fails
            }
            return "preview";
        });
        assertThat(result.result()).isNull();
        assertThat(result.failure()).isInstanceOf(RollbackOnlyAppendRefusedException.class).hasMessageContaining("DryRun").hasMessageContaining("Orders")
                                    .hasMessageContaining("global_order");
        assertThat(proceeded).hasValue(0);
        assertThat(rollbacks).hasValue(1);
        assertThat(ActivityAttempts.isNonRetryable(RetrySchedule.defaults(), result.failure())).isTrue();
    }

    @Test
    void an_exception_of_the_activity_is_its_failure_and_appends_elsewhere_proceed() {
        var result = rollbackOnly.run("DryRun", Optional.empty(), () -> {
            throw new IllegalStateException("bad data");
        });
        assertThat(result.failure()).isInstanceOf(IllegalStateException.class);
        assertThat(rollbacks).hasValue(1);

        append();                                                               // no rollback-only unit of work on this thread
        factory.getOrCreateNewUnitOfWork();
        append();                                                               // a normal unit of work
        assertThat(proceeded).hasValue(2);
    }

    @Test
    void an_error_of_the_activity_is_rethrown_to_the_transition_thread() {
        assertThatThrownBy(() -> rollbackOnly.run("DryRun", Optional.empty(), () -> {
            throw new AssertionError("boom");
        })).isInstanceOf(AssertionError.class);
    }

    @Test
    void a_limit_breach_is_non_retryable() {
        var limit = new WorkflowLimitExceededException("maxPayloadBytes", "too big");
        assertThat(limit).isInstanceOf(IllegalArgumentException.class);
        assertThat(ActivityAttempts.isNonRetryable(new RetrySchedule(Duration.ofSeconds(1), 2.0, Duration.ofSeconds(5), 3, Set.of()), limit)).isTrue();
    }
}
