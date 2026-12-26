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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Which side a new order starts on ({@code trading-demo.workflows.mode}: {@code E2}, {@code BASELINE} or {@code OFF};
 * switchable at run time through {@link #switchTo}), and the compressed business clock that dates its input.
 * <p>
 * <b>Business clock.</b> E2 takes the business-day close and the T+2 settlement as instants in its input (a definition
 * holds no calendar). Real T+2 is two days away, so the gate compresses the calendar as the demo's simulators do (a
 * simulated business day per real minute by default): the close is {@code trading-demo.workflows.day-close-after}
 * after the order, the settlement {@code trading-demo.workflows.settlement-after}. Only the input is compressed; the
 * engine's timers run on the real clock, so a timer's lateness is measured in real time.
 */
@WorkflowGate
@Component
public class GateModes {
    public enum Mode {E2, BASELINE, OFF}

    private final Map<StepJournal.Mode, OrderProcesses> sides = new EnumMap<>(StepJournal.Mode.class);
    private final AtomicReference<Mode>                 mode;
    private final Duration                              dayCloseAfter;
    private final Duration                              settlementAfter;

    public GateModes(List<OrderProcesses> sides,
                     @Value("${trading-demo.workflows.mode:E2}") Mode mode,
                     @Value("${trading-demo.workflows.day-close-after:PT1M}") Duration dayCloseAfter,
                     @Value("${trading-demo.workflows.settlement-after:PT2M}") Duration settlementAfter) {
        requireNonNull(sides, "No sides provided").forEach(side -> this.sides.put(side.mode(), side));
        this.mode = new AtomicReference<>(requireNonNull(mode, "No mode provided"));
        this.dayCloseAfter = requireNonNull(dayCloseAfter, "No dayCloseAfter provided");
        this.settlementAfter = requireNonNull(settlementAfter, "No settlementAfter provided");
    }

    public Mode mode() {
        return mode.get();
    }

    public void switchTo(Mode mode) {
        this.mode.set(requireNonNull(mode, "No mode provided"));
    }

    public OrderProcesses side(StepJournal.Mode mode) {
        return requireNonNull(sides.get(mode), "No side " + mode);
    }

    /** @return the side new orders start on, empty when {@link Mode#OFF} */
    public Optional<OrderProcesses> current() {
        return switch (mode.get()) {
            case E2 -> Optional.of(side(StepJournal.Mode.E2));
            case BASELINE -> Optional.of(side(StepJournal.Mode.BASELINE));
            case OFF -> Optional.empty();
        };
    }

    /**
     * E2's input for an order placed at {@code placedAt}, dated by the compressed business clock. The same arguments
     * always give an equal input, so a start repeated for the same placement (an inbox redelivery) is the same start,
     * which the engine takes as a no-op instead of refusing it as a different input.
     */
    public PlaceOrder order(String orderId, String accountId, String instrument, Side side, long quantity, java.math.BigDecimal limitPrice,
                            Instant placedAt) {
        return order(orderId, accountId, instrument, side, quantity, limitPrice, placedAt, dayCloseAfter, settlementAfter);
    }

    /** E2's input for an order placed now: only for a start that is never repeated, as {@link GateMeasurements}' own */
    public static PlaceOrder order(String orderId, String accountId, String instrument, Side side, long quantity, java.math.BigDecimal limitPrice,
                                   Duration closeAfter, Duration settleAfter) {
        return order(orderId, accountId, instrument, side, quantity, limitPrice, Instant.now(), closeAfter, settleAfter);
    }

    public static PlaceOrder order(String orderId, String accountId, String instrument, Side side, long quantity, java.math.BigDecimal limitPrice,
                                   Instant placedAt, Duration closeAfter, Duration settleAfter) {
        requireNonNull(placedAt, "No placedAt provided");
        return new PlaceOrder(orderId, accountId, instrument, side, quantity, limitPrice, placedAt.plus(closeAfter), placedAt.plus(settleAfter));
    }
}
