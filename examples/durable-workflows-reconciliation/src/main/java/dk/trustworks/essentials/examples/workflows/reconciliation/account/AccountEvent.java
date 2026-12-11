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

import java.math.BigDecimal;
import java.util.Map;

/**
 * The {@link Account} aggregate's events
 */
public sealed interface AccountEvent permits AccountEvent.AccountOpened, AccountEvent.AccountAdjusted {
    String accountId();

    record AccountOpened(String accountId, BigDecimal openingCash) implements AccountEvent {}

    /**
     * A cash and/or position correction, e.g. one reconciliation command
     *
     * @param cashDelta      signed change of the cash balance
     * @param positionDeltas signed change of each instrument's position
     * @param reference      where the correction came from (a workflow id and command number for a reconciliation)
     */
    record AccountAdjusted(String accountId, BigDecimal cashDelta, Map<String, Long> positionDeltas, String reference) implements AccountEvent {}
}
