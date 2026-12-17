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

import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;

/**
 * One side of the gate: E2 on the durable workflows engine ({@code e2.E2OrderProcesses}) or the hand-written
 * reactor-plus-queue baseline ({@code baseline.BaselineOrderProcesses}). Both run the same steps for an order and record
 * them in {@link StepJournal}; {@link GateModes} picks the side a new order starts on.
 */
public interface OrderProcesses {
    StepJournal.Mode mode();

    /**
     * Starts the order's process, joining the caller's transaction when there is one
     */
    void start(PlaceOrder order);

    /**
     * Hands a fill of an order this side started to its process
     */
    void fill(String orderId, Fill fill);

    /**
     * @return whether this side started the order
     */
    boolean owns(String orderId);
}
