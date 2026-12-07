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

package dk.trustworks.essentials.components.eventsourced.aggregates.snapshot;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.EventOrder;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DelayedAddAndDeleteAggregateSnapshotDelegateTest {
    private static final AggregateType    TYPE   = AggregateType.of("Orders");
    private static final List<EventOrder> ORDERS = List.of(EventOrder.of(1));

    private final AggregateSnapshotRepository delegate = mock(AggregateSnapshotRepository.class);

    @Test
    void delayed_operations_run_on_the_given_executor_not_the_callers_thread() {
        var queued     = new ArrayList<Runnable>();
        var repository = DelayedAddAndDeleteAggregateSnapshotDelegate.delegateTo(delegate, queued::add);

        repository.deleteSnapshots(TYPE, "order-1", Object.class, ORDERS);

        verifyNoInteractions(delegate);
        assertThat(queued).hasSize(1);
        queued.getFirst().run();
        verify(delegate).deleteSnapshots(TYPE, "order-1", Object.class, ORDERS);
    }

    @Test
    void the_default_executor_runs_on_its_own_named_daemon_threads() throws Exception {
        var thread = new CompletableFuture<Thread>();
        doAnswer(invocation -> thread.complete(Thread.currentThread())).when(delegate).deleteSnapshots(any(), any(), any(), anyList());

        DelayedAddAndDeleteAggregateSnapshotDelegate.delegateTo(delegate).deleteSnapshots(TYPE, "order-1", Object.class, ORDERS);

        var ran = thread.get(10, TimeUnit.SECONDS);
        assertThat(ran.getName()).startsWith("delayed-aggregate-snapshot-");
        assertThat(ran.isDaemon()).isTrue();
    }

    @Test
    void a_failing_delayed_operation_never_reaches_the_caller() {
        doThrow(new IllegalStateException("database down")).when(delegate).deleteSnapshots(any(), any(), any(), anyList());
        var repository = DelayedAddAndDeleteAggregateSnapshotDelegate.delegateTo(delegate, Runnable::run);

        assertThatCode(() -> repository.deleteSnapshots(TYPE, "order-1", Object.class, ORDERS)).doesNotThrowAnyException();
        verify(delegate).deleteSnapshots(TYPE, "order-1", Object.class, ORDERS);
    }

    @Test
    void an_operation_the_executor_rejects_is_skipped_without_failing_the_caller() {
        var repository = DelayedAddAndDeleteAggregateSnapshotDelegate.delegateTo(delegate, work -> {
            throw new RejectedExecutionException("shut down");
        });

        assertThatCode(() -> repository.deleteSnapshots(TYPE, "order-1", Object.class, ORDERS)).doesNotThrowAnyException();
        verifyNoInteractions(delegate);
    }
}
