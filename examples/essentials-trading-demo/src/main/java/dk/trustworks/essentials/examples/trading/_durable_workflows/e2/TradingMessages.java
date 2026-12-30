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

package dk.trustworks.essentials.examples.trading._durable_workflows.e2;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * E2's requests, results and signals. Business-calendar dates are computed by the caller and passed in the input,
 * because a definition holds no services (it cannot hold a {@code BusinessCalendar}).
 * <p>
 * A copy of the durable-workflows module's E2 specification (its test sources, package
 * {@code dk.trustworks.essentials.components.workflows.examples.trading}), run here by phase 11's performance gate. The
 * module must not depend on the demo, so the two are kept in step by hand: change the specification first.
 */
public final class TradingMessages {
    private TradingMessages() {
    }

    public enum Side {BUY, SELL}

    // Order lifecycle input
    public record PlaceOrder(String orderId, String accountId, String instrument, Side side, long quantity,
                             BigDecimal limitPrice, Instant closesAt, Instant settlesAt) {}

    public record ReserveShares(String accountId, String instrument, long quantity) {}

    public record HoldFunds(String accountId, BigDecimal amount) {}

    public record Reserved(String reservationId) {}

    public record SubmitToExchange(String orderId, String instrument, Side side, long quantity, BigDecimal limitPrice) {}

    public record Submitted(String exchangeOrderId) {}

    // Signals, translated from exchange events
    public record Fill(String fillId, long quantity, BigDecimal price) {}

    public record ReleaseReservation(String reservationId, long unfilledQuantity) {}

    public record RejectLateFill(String fillId) {}

    public record Settle(String orderId, long filledQuantity, BigDecimal notional) {}

    public record Done() {}

    public enum OrderOutcome {SETTLED, EXPIRED_UNFILLED}

    public record OrderResult(OrderOutcome outcome, long filledQuantity) {}

    // Withdrawal
    public record Withdraw(String withdrawalId, String accountId, BigDecimal amount, String iban) {}

    public record HoldForWithdrawal(String accountId, BigDecimal amount) {}

    public record PayOut(String withdrawalId, String iban, BigDecimal amount) {}

    public record PaidOut(String paymentId) {}

    public record BankReturned(String paymentId, String reason) {}

    public record CreditReturn(String accountId, BigDecimal amount) {}

    public enum WithdrawalOutcome {PAID, RETURNED}
}
