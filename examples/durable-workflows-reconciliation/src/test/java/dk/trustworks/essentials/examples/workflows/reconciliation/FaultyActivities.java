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

package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.eventlog.processor.EventLogAggregateEventStreamConfiguration;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import org.jdbi.v3.core.Jdbi;

import java.util.Optional;

import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Test subclasses of the activities that call the {@link ReconciliationFaults} points: each runs the real activity
 * ({@code super}) and then the fault point, so the activities themselves carry no test seam. They are registered with
 * their superclass's {@link WorkflowActivity} annotation (see {@link #register}).
 */
final class FaultyActivities {
    private FaultyActivities() {
    }

    /**
     * Registers {@code activity} with the annotation and request type of {@code activityClass}, the main-code class it extends
     */
    static void register(WorkflowRegistry registry, Object activity, Class<?> activityClass, Class<?> requestType) {
        registry.registerActivity(activity, activityClass.getAnnotation(WorkflowActivity.class), requestType);
    }

    static final class FaultyParseFileActivity extends ParseFileActivity {
        private final ReconciliationFaults faults;

        FaultyParseFileActivity(Jdbi jdbi, ReconciliationFaults faults) {
            super(jdbi);
            this.faults = requireNonNull(faults, "No faults provided");
        }

        @Override
        public Parsed execute(ParseFile request, ActivityContext ctx) throws Exception {
            faults.parseStarted(ctx.workflowId(), ctx.lastCheckpoint(ParseCheckpoint.class).map(ParseCheckpoint::lineOffset).orElse(0L));
            return super.execute(request, new CheckpointObservingContext(ctx, faults));
        }
    }

    static final class FaultyPreviewChunkActivity extends PreviewChunkActivity {
        private final ReconciliationFaults faults;

        FaultyPreviewChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                                   EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory, ReconciliationFaults faults) {
            super(accounts, unitOfWorkFactory);
            this.faults = requireNonNull(faults, "No faults provided");
        }

        @Override
        public ChunkPreview execute(PreviewChunk request, ActivityContext ctx) {
            var preview = super.execute(request, ctx);
            faults.previewed(ctx.workflowId(), request.chunk());
            return preview;
        }
    }

    static final class FaultyApplyChunkActivity extends ApplyChunkActivity {
        private final EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory;
        private final ReconciliationFaults                                         faults;

        FaultyApplyChunkActivity(StatefulAggregateRepository<String, AccountEvent, Account> accounts,
                                 EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory,
                                 ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore, ReconciliationFaults faults) {
            super(accounts, unitOfWorkFactory, eventStore);
            this.unitOfWorkFactory = unitOfWorkFactory;
            this.faults = requireNonNull(faults, "No faults provided");
        }

        @Override
        public ChunkApplied execute(ApplyChunk request, ActivityContext ctx) {
            var result = super.execute(request, ctx);
            // Only an apply that changed something, while its unit of work is still open
            if (!result.drifted()) faults.applied(ctx.workflowId(), request.chunk(), unitOfWorkFactory.getRequiredUnitOfWork());
            return result;
        }
    }

    /**
     * Passes every call through, and reports each parse checkpoint to the faults after its heartbeat
     */
    private record CheckpointObservingContext(ActivityContext delegate, ReconciliationFaults faults) implements ActivityContext {
        @Override
        public WorkflowType workflowType() {
            return delegate.workflowType();
        }

        @Override
        public WorkflowId workflowId() {
            return delegate.workflowId();
        }

        @Override
        public StepId stepId() {
            return delegate.stepId();
        }

        @Override
        public int attempt() {
            return delegate.attempt();
        }

        @Override
        public String idempotencyKey() {
            return delegate.idempotencyKey();
        }

        @Override
        public ActivityToken token() {
            return delegate.token();
        }

        @Override
        public void heartbeat(Object checkpoint) {
            delegate.heartbeat(checkpoint);
            if (checkpoint instanceof ParseCheckpoint parsed) faults.parseCheckpointed(delegate.workflowId(), parsed.lineOffset());
        }

        @Override
        public <T> Optional<T> lastCheckpoint(Class<T> checkpointType) {
            return delegate.lastCheckpoint(checkpointType);
        }
    }
}
