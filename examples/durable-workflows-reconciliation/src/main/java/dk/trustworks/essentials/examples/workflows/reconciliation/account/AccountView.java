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

import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.AccountEvent.*;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.stereotype.Component;

import java.util.List;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The account view: each account's cash balance and positions, maintained by a {@code CONTIGUOUS} event-log view
 * processor in the page's own transaction, so the view moves past an event exactly when its row changes.
 * Under Spring the page transaction is a Spring transaction, so the {@link JdbcOperations} writes join it.
 * <p>
 * {@code last_event_order} is what step 8 compares with the event orders the apply produced ("read your own writes").
 * A CONTIGUOUS subscription stalls behind a hole in the aggregate type's {@code global_order}: this is the view that a
 * dry-run which appended and then rolled back would stall.
 */
@Component
public class AccountView extends EventLogViewProcessor {
    public static final String SUBSCRIBER = "recon-account-view";

    private final JdbcOperations jdbc;

    public AccountView(EventLogProcessorDependencies dependencies, JdbcOperations jdbc) {
        super(SUBSCRIBER, List.of(Account.AGGREGATE_TYPE.toString()), dependencies);
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
    }

    @MessageHandler
    void on(AccountOpened opened, DeliveredEvent event) {
        jdbc.update("INSERT INTO recon_account_view (account_id, cash, last_event_order, last_global_order) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT (account_id) DO NOTHING",
                    opened.accountId(), opened.openingCash(), event.eventOrder().longValue(), event.globalOrder().longValue());
    }

    @MessageHandler
    void on(AccountAdjusted adjusted, DeliveredEvent event) {
        int updated = jdbc.update("UPDATE recon_account_view SET cash = cash + ?, last_event_order = ?, last_global_order = ? " +
                                  "WHERE account_id = ? AND last_event_order < ?",
                                  adjusted.cashDelta(), event.eventOrder().longValue(), event.globalOrder().longValue(),
                                  adjusted.accountId(), event.eventOrder().longValue());
        if (updated == 0 || adjusted.positionDeltas() == null || adjusted.positionDeltas().isEmpty()) return; // already applied, or cash only
        var rows = adjusted.positionDeltas().entrySet().stream()
                           .map(e -> new Object[]{adjusted.accountId(), e.getKey(), e.getValue()})
                           .toList();
        jdbc.batchUpdate("INSERT INTO recon_account_view_positions (account_id, instrument, quantity) VALUES (?, ?, ?) " +
                         "ON CONFLICT (account_id, instrument) DO UPDATE SET quantity = recon_account_view_positions.quantity + EXCLUDED.quantity",
                         rows);
    }
}
