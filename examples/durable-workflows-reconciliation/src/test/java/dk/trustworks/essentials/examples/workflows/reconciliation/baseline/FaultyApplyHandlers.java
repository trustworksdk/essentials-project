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

import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;

import java.util.function.BiConsumer;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Test fault point for the baseline: runs the apply step in the delivery's unit of work and, when this delivery applied
 * the chunk, calls {@code applied} before the unit of work commits, so a fault test can park or crash the node there.
 * <p>
 * The override carries {@code @MessageHandler} itself: the handler scan sees the overriding method only.
 */
final class FaultyApplyHandlers extends ReconciliationProcessHandlers {
    private final Wiring                     wiring;
    private final String                     lockProcess;
    private final BiConsumer<String, Long>   applied;

    FaultyApplyHandlers(Wiring wiring, BiConsumer<String, Long> applied) {
        super(wiring);
        this.wiring = wiring;
        PostgresqlUtil.checkIsValidTableOrColumnName(wiring.processHeadTable());
        this.lockProcess = "SELECT aggregate_id FROM " + wiring.processHeadTable() + " WHERE aggregate_id = :id FOR UPDATE";
        this.applied = requireNonNull(applied, "No applied provided");
    }

    @Override
    @MessageHandler
    void on(ApplyChunk m) {
        wiring.unitOfWorkFactory().usingUnitOfWork(uow -> {
            // Take the process lock first (the step takes it again, a no-op), so the count below is stable
            uow.handle().createQuery(lockProcess).bind("id", m.importId()).mapTo(String.class).findOne();
            long before = unapplied(uow.handle(), m);
            super.on(m); // joins this unit of work
            if (unapplied(uow.handle(), m) < before) applied.accept(m.importId(), m.chunk());
        });
    }

    // Every apply of an import takes the process lock, so while it is held only this delivery can change the count
    private static long unapplied(org.jdbi.v3.core.Handle handle, ApplyChunk m) {
        return handle.createQuery("SELECT count(*) FROM recon_staging_commands WHERE workflow_id = :wf AND applied_event_order IS NULL")
                     .bind("wf", m.importId())
                     .mapTo(Long.class)
                     .one();
    }
}
