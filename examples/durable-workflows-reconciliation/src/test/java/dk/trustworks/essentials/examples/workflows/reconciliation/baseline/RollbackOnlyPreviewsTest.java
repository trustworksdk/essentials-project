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

package dk.trustworks.essentials.examples.workflows.reconciliation.baseline;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The baseline's dry run without a database: whatever happens on its virtual thread reaches the caller. The timeout turns
 * a caller that is never answered into a failure.
 */
@Timeout(5)
class RollbackOnlyPreviewsTest {
    final EventStoreManagedUnitOfWorkFactory factory    = mock(EventStoreManagedUnitOfWorkFactory.class);
    final EventStoreUnitOfWork               unitOfWork = mock(EventStoreUnitOfWork.class);
    final RollbackOnlyPreviews               previews   = new RollbackOnlyPreviews(factory);

    @Test
    void a_unit_of_work_that_cannot_be_opened_fails_the_dry_run() {
        var noConnection = new IllegalStateException("no connection");
        when(factory.getOrCreateNewUnitOfWork()).thenThrow(noConnection);

        assertThatThrownBy(() -> previews.run(handle -> "preview")).isSameAs(noConnection);
    }

    @Test
    void the_result_is_returned_after_the_rollback() {
        when(factory.getOrCreateNewUnitOfWork()).thenReturn(unitOfWork);

        assertThat(previews.<String>run(handle -> "preview")).isEqualTo("preview");
        verify(unitOfWork).rollback();
    }

    @Test
    void a_failing_dry_run_is_rolled_back_and_its_exception_rethrown() {
        when(factory.getOrCreateNewUnitOfWork()).thenReturn(unitOfWork);
        var badData = new IllegalStateException("bad data");

        assertThatThrownBy(() -> previews.run(handle -> {
            throw badData;
        })).isSameAs(badData);
        verify(unitOfWork).rollback();
    }

    @Test
    void a_failing_rollback_fails_the_dry_run() {
        when(factory.getOrCreateNewUnitOfWork()).thenReturn(unitOfWork);
        var rollbackFailed = new IllegalStateException("rollback failed");
        doThrow(rollbackFailed).when(unitOfWork).rollback();

        assertThatThrownBy(() -> previews.run(handle -> "preview")).isSameAs(rollbackFailed);
    }

    @Test
    void interrupting_the_caller_interrupts_the_dry_run() throws Exception {
        when(factory.getOrCreateNewUnitOfWork()).thenReturn(unitOfWork);
        var dryRunInterrupted = new CompletableFuture<Boolean>();

        Thread.currentThread().interrupt();
        assertThatThrownBy(() -> previews.run(handle -> {
            try {
                return new CountDownLatch(1).await(4, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return dryRunInterrupted.complete(true);
            }
        })).isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(InterruptedException.class);

        assertThat(Thread.interrupted()).as("the caller's interrupt flag is kept").isTrue();
        assertThat(dryRunInterrupted.get(2, TimeUnit.SECONDS)).isTrue();
    }
}
