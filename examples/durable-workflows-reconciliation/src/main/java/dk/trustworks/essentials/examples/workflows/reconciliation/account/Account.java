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

package dk.trustworks.essentials.examples.workflows.reconciliation.account;

import dk.trustworks.essentials.components.eventsourced.aggregates.EventHandler;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.modern.AggregateRoot;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;

import java.math.BigDecimal;
import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * A minimal event-sourced account: a cash balance and positions per instrument.
 * <p>
 * Loaded and saved through a {@code StatefulAggregateRepository}, which appends the uncommitted events when the unit
 * of work commits. A rolled-back unit of work therefore never appends, which is what makes the reconciliation's
 * rollback-only dry-run draw no {@code global_order}. Balances may go negative: whether that is acceptable is the
 * reconciliation's check, not the aggregate's rule.
 */
public class Account extends AggregateRoot<String, AccountEvent, Account> {
    public static final AggregateType AGGREGATE_TYPE = AggregateType.of("Accounts");

    private BigDecimal        cash;
    private Map<String, Long> positions;

    /**
     * Used for rehydration
     */
    public Account(String accountId) {
        super(accountId);
    }

    public Account(String accountId, BigDecimal openingCash) {
        this(accountId);
        requireNonNull(openingCash, "No openingCash provided");
        apply(new AccountEvent.AccountOpened(accountId, openingCash));
    }

    public void adjust(BigDecimal cashDelta, Map<String, Long> positionDeltas, String reference) {
        requireNonNull(cashDelta, "No cashDelta provided");
        requireNonNull(positionDeltas, "No positionDeltas provided");
        requireNonNull(reference, "No reference provided");
        apply(new AccountEvent.AccountAdjusted(aggregateId(), cashDelta, Map.copyOf(positionDeltas), reference));
    }

    public BigDecimal cash() {
        return cash;
    }

    public Map<String, Long> positions() {
        return Collections.unmodifiableMap(positions);
    }

    @EventHandler
    private void on(AccountEvent.AccountOpened e) {
        cash = e.openingCash();
        positions = new TreeMap<>();
    }

    @EventHandler
    private void on(AccountEvent.AccountAdjusted e) {
        cash = cash.add(e.cashDelta());
        e.positionDeltas().forEach((instrument, delta) -> {
            long quantity = positions.getOrDefault(instrument, 0L) + delta;
            if (quantity == 0) positions.remove(instrument);
            else positions.put(instrument, quantity);
        });
    }
}
