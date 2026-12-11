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

package dk.trustworks.essentials.components.workflows.persistence;

import java.math.BigDecimal;

/**
 * Application payloads inside the golden documents. Their class names are written into the documents: never rename
 * or move them.
 */
final class GoldenPayloads {
    private GoldenPayloads() {
    }

    record PlaceOrder(String orderId, BigDecimal limitPrice, long quantity) {}

    record Reserve(String accountId, long quantity) {}

    record Reserved(String reservationId) {}

    record Fill(String fillId, long quantity) {}

    enum Outcome {SETTLED, EXPIRED}
}
