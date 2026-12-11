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

import dk.trustworks.essentials.components.eventlog.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.sql.*;
import java.util.Optional;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The account view: each account's cash balance and positions, maintained by a {@link ConsistencyMode#CONTIGUOUS}
 * event-log subscription in the page's own transaction, so the view moves past an event exactly when its row changes.
 * <p>
 * {@code last_event_order} is what step 8 compares with the event orders the apply produced ("read your own writes").
 * A CONTIGUOUS subscription stalls behind a hole in the aggregate type's {@code global_order}: this is the view that a
 * dry-run which appended and then rolled back would stall.
 */
public final class AccountView {
    public static final String SUBSCRIBER = "recon-account-view";

    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private SubscriptionHandle handle;

    public SubscriptionDefinition definition() {
        return SubscriptionDefinition.builder(SUBSCRIBER, Account.AGGREGATE_TYPE.toString())
                                     .consistency(ConsistencyMode.CONTIGUOUS)
                                     .build();
    }

    public synchronized void start(EventLog eventLog) throws SQLException {
        requireNonNull(eventLog, "No eventLog provided");
        if (handle == null) {
            handle = eventLog.subscribe(definition(), PageHandler.perEvent((event, tx) -> apply(event, tx.connection())));
        }
    }

    public synchronized void stop() {
        if (handle != null) {
            handle.stop();
            handle = null;
        }
    }

    public Optional<SubscriptionHandle> handle() {
        return Optional.ofNullable(handle);
    }

    static void apply(StoredEvent event, Connection connection) throws SQLException {
        var type = event.eventType();
        if (type.endsWith(AccountEvent.AccountOpened.class.getName())) {
            var payload = JSON.readTree(event.payload());
            try (var insert = connection.prepareStatement(
                    "INSERT INTO recon_account_view (account_id, cash, last_event_order, last_global_order) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT (account_id) DO NOTHING")) {
                insert.setString(1, event.aggregateId());
                insert.setBigDecimal(2, decimal(payload.get("openingCash")));
                insert.setLong(3, event.eventOrder());
                insert.setLong(4, event.globalOrder());
                insert.executeUpdate();
            }
        } else if (type.endsWith(AccountEvent.AccountAdjusted.class.getName())) {
            var payload = JSON.readTree(event.payload());
            int updated;
            try (var update = connection.prepareStatement(
                    "UPDATE recon_account_view SET cash = cash + ?, last_event_order = ?, last_global_order = ? " +
                    "WHERE account_id = ? AND last_event_order < ?")) {
                update.setBigDecimal(1, decimal(payload.get("cashDelta")));
                update.setLong(2, event.eventOrder());
                update.setLong(3, event.globalOrder());
                update.setString(4, event.aggregateId());
                update.setLong(5, event.eventOrder());
                updated = update.executeUpdate();
            }
            if (updated == 0) return; // already applied
            var deltas = payload.get("positionDeltas");
            if (deltas == null || deltas.isNull()) return;
            try (var upsert = connection.prepareStatement(
                    "INSERT INTO recon_account_view_positions (account_id, instrument, quantity) VALUES (?, ?, ?) " +
                    "ON CONFLICT (account_id, instrument) DO UPDATE SET quantity = recon_account_view_positions.quantity + EXCLUDED.quantity")) {
                for (var entry : deltas.properties()) {
                    upsert.setString(1, event.aggregateId());
                    upsert.setString(2, entry.getKey());
                    upsert.setLong(3, entry.getValue().asLong());
                    upsert.addBatch();
                }
                upsert.executeBatch();
            }
        }
    }

    private static BigDecimal decimal(JsonNode node) {
        return node.isNumber() ? node.decimalValue() : new BigDecimal(node.asString());
    }
}
