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
import dk.trustworks.essentials.examples.webshop.config.MoneyAttributeConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.hibernate.annotations.ColumnDefault
import org.springframework.data.jpa.repository.JpaRepository

/**
 * The automation's own state: one row per order it is watching, holding the three facts it needs before it can
 * ask the card network for anything.
 *
 * This is the "to-do view" of the automation pattern, and it lives **inside the automation slice** rather than
 * in a view slice of its own. That placement is the whole point: the policy writes this row and reads it back in
 * the same handler, in the same transaction, so there is no window in which the policy has been told about an
 * order that its own state does not know about yet.
 *
 * The first version of this demo did split them - a view slice projected the row, and the policy read it on a
 * separate subscription. It worked most of the time, which is the problem: the two subscriptions have no order
 * relative to each other, so the policy regularly ran before the row existed, threw, and depended on redelivery
 * to recover. On a slower machine the retries ran out first and the message became a dead letter, which is an
 * order that silently never gets charged. Owning the state removed the race rather than tuning it.
 *
 * [outcome] is what makes the whole thing idempotent-by-construction: once an authorization has been recorded,
 * no redelivery of any of these events asks the gateway again.
 */
@Entity
@Table(name = "orders_awaiting_hold")
data class OrderAwaitingHold(
    @Id
    @Column(name = "order_id")
    val id: String,

    @Convert(converter = MoneyAttributeConverter::class)
    @Column(precision = 19, scale = 2)
    var total: Amount? = null,

    var paymentMethod: String? = null,

    var placed: Boolean = false,

    var outcome: String? = null,

    /**
     * Optimistic lock. This row is written from events of three aggregate types (`ShoppingBaskets`, `Orders` and
     * `CreditCardHolds`). Events of different types have no order between them, even for the same order, and when
     * more than one consumer serves the policy's inbox they can be handled at the same time. Each handler reads the
     * whole row, changes it and saves the whole row back, so without a version check the slower one silently puts
     * back the other's old value. With it the slower save fails and the inbox redelivers its event, which then reads
     * the fresh row.
     *
     * As configured, this demo has one consumer per inbox across all its instances (`PostgresqlDurableQueues`). An
     * inbox gets several when the policy overrides `numberOfParallelInboxMessageConsumers()` to more than 1, or when
     * several instances run on queues that keep key order across instances (the shard-owned engine). The version
     * check guards the row in both cases.
     *
     * Nullable so a new row is persisted rather than merged: two handlers that both create the row get a duplicate
     * key, which is redelivered the same way. `@ColumnDefault("0")` and `nullable = false` give rows of an existing
     * database a version when `ddl-auto: update` adds the column.
     */
    @Version
    @ColumnDefault("0")
    @Column(nullable = false)
    var version: Long? = null
) {
    /** A card order that is placed, priced and not yet authorized is work waiting to be done. */
    fun needsHold(cardPaymentMethod: String): Boolean =
        isPlacedWithoutOutcome() && total != null && paymentMethod == cardPaymentMethod

    /** A placed order that pays by another method than card needs no hold. While the method is unknown, the row stays open. */
    fun needsNoHold(cardPaymentMethod: String): Boolean =
        isPlacedWithoutOutcome() && paymentMethod != null && paymentMethod != cardPaymentMethod

    private fun isPlacedWithoutOutcome(): Boolean = placed && outcome == null
}

interface OrderAwaitingHoldRepository : JpaRepository<OrderAwaitingHold, String>
