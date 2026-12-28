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

package dk.trustworks.essentials.examples.webshop.payment.automations.hold_funds_on_order_placed

import dk.trustworks.essentials.types.Amount
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The two questions the hold policy asks of its row after each event it handles. */
class OrderAwaitingHoldTest {

    private val card = "CREDIT_CARD"
    private val invoice = "INVOICE"

    @Test
    fun `A placed and priced card order needs a hold`() {
        val row = placedOrder(card)

        assertThat(row.needsHold(card)).isTrue()
        assertThat(row.needsNoHold(card)).isFalse()
    }

    @Test
    fun `A placed invoice order needs no hold`() {
        val row = placedOrder(invoice)

        assertThat(row.needsHold(card)).isFalse()
        assertThat(row.needsNoHold(card)).isTrue()
    }

    @Test
    fun `A placed invoice order needs no hold even before its total is known`() {
        val row = placedOrder(invoice).copy(total = null)

        assertThat(row.needsNoHold(card)).isTrue()
    }

    @Test
    fun `A card order without a total stays open`() {
        val row = placedOrder(card).copy(total = null)

        assertThat(row.needsHold(card)).isFalse()
        assertThat(row.needsNoHold(card)).isFalse()
    }

    @Test
    fun `A placed order whose payment method is unknown stays open`() {
        val row = placedOrder(paymentMethod = null)

        assertThat(row.needsHold(card)).isFalse()
        assertThat(row.needsNoHold(card)).isFalse()
    }

    @Test
    fun `An order that is not placed is not decided yet`() {
        val cardRow = placedOrder(card).copy(placed = false)
        val invoiceRow = placedOrder(invoice).copy(placed = false)

        assertThat(cardRow.needsHold(card)).isFalse()
        assertThat(invoiceRow.needsNoHold(card)).isFalse()
    }

    @Test
    fun `A row with an outcome is not decided again`() {
        val cardRow = placedOrder(card).copy(outcome = "HELD")
        val invoiceRow = placedOrder(invoice).copy(outcome = "NOT_REQUIRED")

        assertThat(cardRow.needsHold(card)).isFalse()
        assertThat(invoiceRow.needsNoHold(card)).isFalse()
    }

    private fun placedOrder(paymentMethod: String?) =
        OrderAwaitingHold(id = "order-1", total = Amount.of("1999.50"), paymentMethod = paymentMethod, placed = true)
}
