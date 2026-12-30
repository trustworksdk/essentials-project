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

package dk.trustworks.essentials.components.workflows.examples.trading;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.dsl.*;

import java.time.Duration;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;

/**
 * E2's smaller case, in the step DSL: hold funds, pay out through the gateway (an asynchronous activity answered by a
 * webhook), then watch five days for the bank returning the payment. The return is a compensation arriving after
 * "success".
 */
public final class Withdrawal extends StepWorkflow<Withdraw, WithdrawalOutcome> {
    @Override
    public WorkflowType type() {
        return WorkflowType.of("Withdrawal", 1);
    }

    @Override
    protected WithdrawalOutcome run(Withdraw w, StepContext ctx) {
        ctx.step("hold", new HoldForWithdrawal(w.accountId(), w.amount()), Reserved.class);
        var paid = ctx.step("pay-out", new PayOut(w.withdrawalId(), w.iban(), w.amount()), PaidOut.class,
                            ActivityOptions.defaults().withStartToCloseTimeout(Duration.ofDays(1)));
        var returned = ctx.awaitSignal("bank-return", BankReturned.class, Duration.ofDays(5));
        if (returned.isPresent() && returned.get().paymentId().equals(paid.paymentId())) {
            ctx.step("credit-return", new CreditReturn(w.accountId(), w.amount()), Done.class);
            return WithdrawalOutcome.RETURNED;
        }
        return WithdrawalOutcome.PAID;
    }
}
