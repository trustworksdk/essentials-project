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

package dk.trustworks.essentials.examples.trading._durable_workflows;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

import java.util.concurrent.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The measuring harness's exchange: an order whose id starts with {@value #GATE_PREFIX} is filled in full right after
 * its submit step commits, as the demo's stub exchange answers a submission with its fill at once. E2's submit activity
 * and the baseline's submit handler both hand the fill over here, so both sides pay the same: one after-commit hop onto
 * a virtual thread, then the side's own way of taking in a signal (a signal transition, a queued message). Orders from
 * the demo's own order flow are filled by the real fills instead ({@link OrderWorkflowFeed}).
 */
@WorkflowGate
@Component
public class GateFills implements DisposableBean {
    public static final String GATE_PREFIX = "GATE-";

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public static boolean selfFilled(String orderId) {
        return orderId.startsWith(GATE_PREFIX);
    }

    /**
     * Runs {@code fill} once the current transaction has committed (at once when none is active)
     */
    public void afterCommit(Runnable fill) {
        requireNonNull(fill, "No fill provided");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    executor.execute(fill);
                }
            });
        } else {
            executor.execute(fill);
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
