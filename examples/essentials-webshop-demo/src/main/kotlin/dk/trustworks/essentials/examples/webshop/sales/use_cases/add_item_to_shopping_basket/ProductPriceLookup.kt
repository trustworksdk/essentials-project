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

package dk.trustworks.essentials.examples.webshop.sales.use_cases.add_item_to_shopping_basket

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore
import dk.trustworks.essentials.examples.webshop.sales.config.SalesAggregateTypes
import dk.trustworks.essentials.examples.webshop.sales.events.HasProductPrice
import dk.trustworks.essentials.examples.webshop.sales.types.ProductId
import dk.trustworks.essentials.types.Amount
import org.springframework.stereotype.Service

/**
 * What a product costs right now, read from the `Products` stream.
 *
 * A decider sees only its own stream, and the basket's stream does not know what a product costs. So the price is
 * looked up before the command is sent, and the decider stays a pure function.
 *
 * It reads the events rather than the `products_for_sale` read model for two reasons: that table is internal to its
 * view slice, and it is a moment behind - a price change is in the stream as soon as it is committed.
 */
@Service
class ProductPriceLookup(private val eventStore: EventStore) {

    /**
     * @throws dk.trustworks.essentials.components.foundation.transaction.UnitOfWorkException caused by a
     * [ProductIsNotForSaleException] when the product has never been added. It is thrown inside the UnitOfWork so
     * that it arrives wrapped like a decider's refusal, which is the form `DomainRefusalExceptionHandler` answers
     * with a 409.
     */
    fun currentPriceOf(productId: ProductId): Amount =
        eventStore.unitOfWorkFactory.withUnitOfWork<Amount> { _ ->
            eventStore.fetchStream(SalesAggregateTypes.PRODUCTS, productId)
                .map { stream -> stream.eventList().map { it.event().deserialize<Any>() } }
                .orElse(emptyList())
                .filterIsInstance<HasProductPrice>()
                .lastOrNull()
                ?.price
                ?: throw ProductIsNotForSaleException(productId)
        }
}
