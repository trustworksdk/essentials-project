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

package dk.trustworks.essentials.examples.webshop

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore
import dk.trustworks.essentials.examples.webshop.payment.config.PaymentAggregateTypes
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptureRequested
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.CaptureAccepted
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.HoldResult
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.InMemoryPaymentGateway
import dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.PaymentGateway
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.payment.views.captures_awaiting_outcome.CaptureAwaitingOutcomeViewRepository
import dk.trustworks.essentials.examples.webshop.sales.config.SalesAggregateTypes
import dk.trustworks.essentials.examples.webshop.sales.events.ItemAddedToShoppingBasket
import dk.trustworks.essentials.examples.webshop.sales.types.Address
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.examples.webshop.sales.types.PaymentMethod
import dk.trustworks.essentials.examples.webshop.sales.types.ProductId
import dk.trustworks.essentials.examples.webshop.sales.types.ShippingMethod
import dk.trustworks.essentials.examples.webshop.sales.types.ShoppingBasketId
import dk.trustworks.essentials.examples.webshop.sales.use_cases.add_item_to_shopping_basket.AddItemToShoppingBasket
import dk.trustworks.essentials.examples.webshop.sales.use_cases.add_payment_details_to_order.AddPaymentDetailsToOrder
import dk.trustworks.essentials.examples.webshop.sales.use_cases.add_product.AddProduct
import dk.trustworks.essentials.examples.webshop.sales.use_cases.add_shipping_details_to_order.AddShippingDetailsToOrder
import dk.trustworks.essentials.examples.webshop.sales.use_cases.cancel_order.CancelOrder
import dk.trustworks.essentials.examples.webshop.sales.use_cases.change_product_price.ChangeProductPrice
import dk.trustworks.essentials.examples.webshop.sales.use_cases.place_order.PlaceOrder
import dk.trustworks.essentials.examples.webshop.sales.use_cases.request_checkout.RequestCheckOut
import dk.trustworks.essentials.examples.webshop.sales.views.order_summary.OrderSummaryAPI
import dk.trustworks.essentials.examples.webshop.sales.views.order_summary.OrderSummaryViewRepository
import dk.trustworks.essentials.examples.webshop.sales.views.products_for_sale.ProductsForSaleViewRepository
import dk.trustworks.essentials.examples.webshop.shipping.types.TrackingNumber
import dk.trustworks.essentials.examples.webshop.shipping.use_cases.package_order.PackageOrder
import dk.trustworks.essentials.examples.webshop.shipping.use_cases.ship_order.ShipOrder
import dk.trustworks.essentials.examples.webshop.shipping.views.orders_ready_for_packaging.OrderReadyForPackagingViewRepository
import dk.trustworks.essentials.reactive.command.CommandBus
import dk.trustworks.essentials.types.Amount
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The whole flow, through the command bus and back out of the read models: catalogue, basket, checkout, order
 * details, placement, the payment hold the `payment` context decides on by itself, the packaging list `shipping`
 * projects from `sales`' events, and dispatch.
 *
 * Every assertion about a read model is wrapped in [await] rather than asserted straight after the command,
 * because every projection here runs on its own subscription. A test that asserts a projection synchronously is
 * asserting a race, and it will pass on a fast machine until it does not.
 *
 * The scenarios run twice, once per version of the order flow after placement: [WebshopFlowIT] on the event
 * processors (the default), [WebshopWorkflowFlowIT] on the durable workflow `OrderFulfilment` (the `workflow`
 * profile). Both must produce the same read models from the same commands; each subclass adds only the assertions
 * about its own bookkeeping (the policies' state rows, or the workflow's history).
 *
 * Kafka is deliberately *not* asserted here - the publisher is exercised in the flow, and what leaves the topic
 * is the sibling examples' territory. Keeping one broker-free integration test makes this suite runnable with
 * one container.
 */
/*
 * A real servlet container, not a mock one: the capture outcome arrives over HTTP at this application's own
 * webhook endpoint, so the simulated gateway needs a port to call back on. `local.server.port` is what it
 * resolves the callback URL from.
 */
@SpringBootTest(
    classes = [WebshopDemoApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@AutoConfigureMockMvc
@Import(AbstractWebshopFlowIT.RecordingPaymentGatewayConfiguration::class)
abstract class AbstractWebshopFlowIT {

    companion object {
        /** Pinned, in step with `EssentialsTestContainers.POSTGRES_IMAGE` - a floating tag changes the database major underneath the suite. */
        private const val POSTGRES_IMAGE = "postgres:18.4"

        /**
         * One container for the whole class, as `.claude/rules/testing.md` requires - but started here
         * explicitly rather than through `@Testcontainers` + `@Container`.
         *
         * That idiom does not survive a Kotlin `companion object` on Testcontainers 2.0.5: with `@Container`
         * and with `@field:Container` alike, the container is stopped once the first test method finishes, and
         * every later test in the class then talks to a database that no longer exists. It surfaces as
         * `FATAL: terminating connection due to unexpected postmaster exit`, which points at nothing. Both
         * forms were tried here before settling on this one; a Java IT in this repository keeps the
         * annotations, where they work as documented.
         *
         * Ryuk still removes the container when the JVM exits, so nothing leaks.
         */
        fun startPostgres(): PostgreSQLContainer = PostgreSQLContainer(POSTGRES_IMAGE)
            .withDatabaseName("webshop")
            .withUsername("test")
            .withPassword("test")
            .also { it.start() }

        /**
         * The properties both versions run with. Each subclass starts its own container and calls this from its own
         * `@DynamicPropertySource`: the two versions must never share a database, or the second would find the first
         * one's orders in the event log and act on them.
         */
        fun registerProperties(registry: DynamicPropertyRegistry, postgres: PostgreSQLContainer) {
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("spring.jpa.hibernate.ddl-auto") { "create-drop" }
            // The inboxes behind the automations poll the durable queue; without these the defaults apply
            // and a redelivery waits seconds, which is a slow test, not a broken system, but it makes the suite
            // time-dependent. The event log's own subscriptions are woken at commit and need no tuning.
            registry.add("essentials.durable-queues.max-polling-interval") { "200ms" }
            registry.add("essentials.durable-queues.polling-delay-interval-increment-factor") { "0.2" }
            // No broker in this test: the publisher's send fails and the Inbox retries it, which must not make
            // the flow itself fail. That is the point of publishing from a subscription rather than inline.
            registry.add("spring.kafka.bootstrap-servers") { "localhost:1" }
            // The reconciler's real defaults are tens of seconds, which is right for a demo and far too slow
            // for a test. The behaviour under test is what it does when it runs, not how long it waits first.
            registry.add("webshop-demo.payment.reconcile-captures-after") { "1s" }
            registry.add("webshop-demo.payment.reconcile-interval") { "500ms" }
        }
    }

    /** What was true at the moment the capture policy made its blocking gateway call. */
    data class CaptureCall(
        val unitOfWorkActive: Boolean,
        val springTransactionActive: Boolean,
        val requestVisibleToAnotherTransaction: Boolean
    )

    /**
     * The real simulated gateway, with a window onto its caller.
     *
     * `CaptureFundsWhenPackagedPolicy` claims two things about the moment it calls [requestCapture]: that no
     * transaction - and so no pooled connection - is held for the duration of the call, and that the
     * `FundsCaptureRequested` it answers is already committed. Neither is visible from the outcome, which is the
     * same whether or not they hold, so this records both at the call itself.
     */
    class RecordingPaymentGateway(
        private val delegate: InMemoryPaymentGateway,
        private val eventStore: EventStore
    ) : PaymentGateway by delegate {
        val captureCalls = ConcurrentHashMap<OrderId, CaptureCall>()

        /** The orders a hold was asked for. */
        val holdCalls: MutableSet<OrderId> = ConcurrentHashMap.newKeySet()

        override fun placeHold(orderId: OrderId, amount: Amount): HoldResult {
            holdCalls.add(orderId)
            return delegate.placeHold(orderId, amount)
        }

        override fun requestCapture(idempotencyKey: IdempotencyKey, orderId: OrderId, amount: Amount): CaptureAccepted {
            val unitOfWorkActive = eventStore.unitOfWorkFactory.currentUnitOfWork.isPresent
            // Only meaningful when no UnitOfWork is active: with one, this would join it and see its own
            // uncommitted writes. The assertion on unitOfWorkActive comes first for that reason.
            val requestVisible = eventStore.unitOfWorkFactory.withUnitOfWork<Boolean> { _ ->
                eventStore.fetchStream(PaymentAggregateTypes.CREDIT_CARD_HOLDS, orderId)
                    .map { stream -> stream.eventList().any { it.event().deserialize<Any>() is FundsCaptureRequested } }
                    .orElse(false)
            }
            captureCalls[orderId] = CaptureCall(
                unitOfWorkActive = unitOfWorkActive,
                springTransactionActive = TransactionSynchronizationManager.isActualTransactionActive(),
                requestVisibleToAnotherTransaction = requestVisible
            )
            return delegate.requestCapture(idempotencyKey, orderId, amount)
        }
    }

    @TestConfiguration
    class RecordingPaymentGatewayConfiguration {
        @Bean
        @Primary
        fun recordingPaymentGateway(delegate: InMemoryPaymentGateway, eventStore: EventStore) =
            RecordingPaymentGateway(delegate, eventStore)
    }

    @Autowired
    protected lateinit var recordingPaymentGateway: RecordingPaymentGateway

    @Autowired
    protected lateinit var commandBus: CommandBus

    @Autowired
    protected lateinit var eventStore: EventStore

    @Autowired
    protected lateinit var productsForSale: ProductsForSaleViewRepository

    @Autowired
    protected lateinit var orderSummaries: OrderSummaryViewRepository

    @Autowired
    protected lateinit var packagingList: OrderReadyForPackagingViewRepository

    @Autowired
    protected lateinit var pendingCaptures: CaptureAwaitingOutcomeViewRepository

    @Autowired
    protected lateinit var mockMvc: MockMvc

    @Test
    fun `a product is bought, paid for and shipped`() {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()
        val orderId = OrderId.random()
        val price = Amount.of("1999.50")
        val address = Address("Vestergade 1", "8000", "Aarhus", "DK")

        commandBus.send<Any?, AddProduct>(AddProduct(productId, "Espresso machine", price))

        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(productsForSale.findById(productId.toString())).isPresent
        }

        commandBus.send<Any?, AddItemToShoppingBasket>(AddItemToShoppingBasket(basketId, productId, price))
        commandBus.send<Any?, AddItemToShoppingBasket>(AddItemToShoppingBasket(basketId, productId, price))
        commandBus.send<Any?, RequestCheckOut>(RequestCheckOut(basketId, orderId))

        // The total is the basket's own fold over its own events: two units at 1999.50.
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            // Exact equality on purpose, scale included: this is the regression test for
            // MoneyAttributeConverter. The framework's AmountAttributeConverter stores an Amount as a
            // floating-point double, and under it this assertion failed with "but was: 3999.0". A numeric
            // column round-trips the scale, so money read back from a view equals money put in.
            assertThat(summary.get().total).isEqualTo(Amount.of("3999.00"))
        }

        commandBus.send<Any?, AddShippingDetailsToOrder>(
            AddShippingDetailsToOrder(orderId, address, ShippingMethod.STANDARD)
        )
        commandBus.send<Any?, AddPaymentDetailsToOrder>(
            AddPaymentDetailsToOrder(orderId, address, PaymentMethod.CREDIT_CARD)
        )
        commandBus.send<Any?, PlaceOrder>(PlaceOrder(orderId))

        // Nobody told `payment` to do this: it subscribed to OrderPlaced, read its own to-do view for the
        // total, called the gateway and sent its own command.
        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            // Everything inside untilAsserted has to fail as an *assertion*: Awaitility retries AssertionErrors
            // and aborts on anything else, so an `orElseThrow()` here would end the wait on the first miss
            // rather than poll until the projection catches up.
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().placed).isTrue()
            assertThat(summary.get().paymentStatus).isEqualTo("HELD")
        }
        assertHoldRecordedByTheOrderFlow(orderId)

        // ... and nobody told `shipping` either: the order is on its packaging list because it projected
        // `sales`' events into one.
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(packagingList.findByReadyToPackTrue()).anyMatch { it.id == orderId.toString() }
        }

        packOrderAndAwaitSettlement(orderId)

        commandBus.send<Any?, ShipOrder>(ShipOrder(orderId, TrackingNumber.of("TRACK-12345")))

        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().shippingStatus).isEqualTo("SHIPPED: TRACK-12345")
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(packagingList.findByReadyToPackTrue()).noneMatch { it.id == orderId.toString() }
        }
        assertShippedByTheOrderFlow(orderId)

        assertShippedOrderListedInOrderHistory(orderId)
    }

    @Test
    fun `an order above the authorization limit is rejected, and the rejection is recorded`() {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()
        val orderId = OrderId.random()
        val price = Amount.of("25000.00")
        val address = Address("Vestergade 1", "8000", "Aarhus", "DK")

        commandBus.send<Any?, AddProduct>(AddProduct(productId, "Commercial roaster", price))
        commandBus.send<Any?, AddItemToShoppingBasket>(AddItemToShoppingBasket(basketId, productId, price))
        commandBus.send<Any?, RequestCheckOut>(RequestCheckOut(basketId, orderId))
        commandBus.send<Any?, AddShippingDetailsToOrder>(
            AddShippingDetailsToOrder(orderId, address, ShippingMethod.STANDARD)
        )
        commandBus.send<Any?, AddPaymentDetailsToOrder>(
            AddPaymentDetailsToOrder(orderId, address, PaymentMethod.CREDIT_CARD)
        )
        commandBus.send<Any?, PlaceOrder>(PlaceOrder(orderId))

        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().paymentStatus).isEqualTo("REJECTED")
            // The gateway's own words reach the screen, so "REJECTED" explains itself.
            assertThat(summary.get().paymentDeclineReason).contains("exceeds the authorization limit")
        }

        // `shipping` never asked `payment` anything, but its work list knows not to pack this one: the decline
        // is projected onto the row, and the row is what the warehouse screen guards on. `PackageOrderDecider`
        // could not make this call - it sees the `ShippingOrders` stream and nothing else.
        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            val workItem = packagingList.findById(orderId.toString())
            assertThat(workItem).isPresent
            assertThat(workItem.get().readyToPack).isTrue()
            assertThat(workItem.get().paymentDeclineReason).isNotNull()
        }

        commandBus.send<Any?, CancelOrder>(CancelOrder(orderId, "Payment was declined by the card issuer"))

        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().cancelled).isTrue()
            assertThat(summary.get().cancellationReason).isEqualTo("Payment was declined by the card issuer")
        }
        // `sales` cancelled it; `shipping` decided on its own what that meant for its work list.
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(packagingList.findById(orderId.toString())).isEmpty()
        }
        assertDeclinedByTheOrderFlow(orderId)
    }

    @Test
    fun `an invoice order needs no hold and still reaches the warehouse`() {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()
        val orderId = OrderId.random()
        val price = Amount.of("125.95")
        val address = Address("Vestergade 1", "8000", "Aarhus", "DK")

        commandBus.send<Any?, AddProduct>(AddProduct(productId, "Coffee beans", price))
        commandBus.send<Any?, AddItemToShoppingBasket>(AddItemToShoppingBasket(basketId, productId, price))
        commandBus.send<Any?, RequestCheckOut>(RequestCheckOut(basketId, orderId))
        commandBus.send<Any?, AddShippingDetailsToOrder>(
            AddShippingDetailsToOrder(orderId, address, ShippingMethod.PICKUP_POINT)
        )
        commandBus.send<Any?, AddPaymentDetailsToOrder>(
            AddPaymentDetailsToOrder(orderId, address, PaymentMethod.INVOICE)
        )
        commandBus.send<Any?, PlaceOrder>(PlaceOrder(orderId))

        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            assertThat(packagingList.findByReadyToPackTrue()).anyMatch { it.id == orderId.toString() }
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().paymentStatus).isEqualTo("NOT_REQUIRED")
        }
    }

    /**
     * A refused command has to reach the caller as a refusal, not as a 500.
     *
     * This is the half the shop page depends on: it prints the reason it gets back, and when the reason was an
     * anonymous 500 the page could only guess - which is how "add to basket" on a checked-out basket came to be
     * logged as an event that never happened.
     */
    @Test
    fun `a refused command answers 409 with the reason, not 500`() {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()
        val orderId = OrderId.random()
        val price = Amount.of("125.95")

        commandBus.send<Any?, AddProduct>(AddProduct(productId, "Coffee beans", price))
        commandBus.send<Any?, AddItemToShoppingBasket>(AddItemToShoppingBasket(basketId, productId, price))
        commandBus.send<Any?, RequestCheckOut>(RequestCheckOut(basketId, orderId))

        mockMvc.perform(
            post("/api/shopping-baskets/{basketId}/items", basketId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"product":"$productId"}""")
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error").value("ShoppingBasketAlreadyCheckedOutException"))
            .andExpect(jsonPath("$.message").value("Shopping basket '$basketId' has already been checked out"))
    }

    /**
     * The shopper chooses the product, never the price. The request carries an extra `price` here, as a tampered
     * one would, and the basket still records what the product costs now, after a price change.
     */
    @Test
    fun `a basket item is recorded at the current product price, whatever price the request carries`() {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()

        commandBus.send<Any?, AddProduct>(AddProduct(productId, "Laptop", Amount.of("1999.00")))
        commandBus.send<Any?, ChangeProductPrice>(ChangeProductPrice(productId, Amount.of("1899.00")))

        mockMvc.perform(
            post("/api/shopping-baskets/{basketId}/items", basketId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"product":"$productId","price":"1.00"}""")
        )
            .andExpect(status().isCreated)

        assertThat(basketEvents(basketId))
            .containsExactly(ItemAddedToShoppingBasket(basketId, productId, Amount.of("1899.00")))
    }

    @Test
    fun `an item whose product was never added is refused, and nothing goes into the basket`() {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()

        mockMvc.perform(
            post("/api/shopping-baskets/{basketId}/items", basketId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"product":"$productId","price":"1.00"}""")
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error").value("ProductIsNotForSaleException"))
            .andExpect(jsonPath("$.message").value("Product '$productId' is not for sale"))

        assertThat(basketEvents(basketId)).isEmpty()
    }

    /**
     * The case that justifies capturing at dispatch rather than at checkout: the bank authorizes the money and
     * then refuses to settle it, *after* the warehouse has packed the parcel.
     *
     * Nothing compensates, because nothing irreversible happened. The order stays packed, the work item goes
     * back to blocked, and the parcel does not leave - which is only possible because the capture was left
     * until the last step that could still be stopped.
     */
    @Test
    fun `a capture that fails after packing blocks dispatch instead of unwinding a shipment`() {
        val orderId = OrderId.random()
        // Authorized (under the 10000 hold limit) but not settleable (over the 5000 capture limit).
        val price = Amount.of("6000.00")

        placeCardOrder("Grinder", price, orderId)

        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().paymentStatus).isEqualTo("HELD")
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            assertThat(packagingList.findByReadyToPackTrue()).anyMatch { it.id == orderId.toString() }
        }

        commandBus.send<Any?, PackageOrder>(PackageOrder(orderId))

        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().paymentStatus).isEqualTo("CAPTURE_FAILED")
            assertThat(summary.get().paymentDeclineReason).contains("refused to settle")
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val workItem = packagingList.findById(orderId.toString())
            assertThat(workItem).isPresent
            assertThat(workItem.get().packaged).isTrue()
            assertThat(workItem.get().paymentSettled).isFalse()
            assertThat(workItem.get().captureFailureReason).isNotNull()
        }
        // `ShipOrder` itself still only knows about its own stream - the guard is the work item's state, which
        // is what the warehouse screen renders. The decider would happily ship an unpaid parcel if asked.
        assertThat(packagingList.findById(orderId.toString()).get().paymentSettled).isFalse()
    }

    /**
     * The webhook that never arrives.
     *
     * The gateway settles the charge and drops the callback, so nothing will ever tell this application what
     * happened - no retry, no redelivery, no dead letter, because no message was ever sent. The only thing that
     * resolves it is the reconciler noticing a request with no answer and *asking*. A timeout is not a failure;
     * it is an unknown, and an unknown has to be chased.
     */
    @Test
    fun `a lost capture callback is resolved by asking the gateway instead of assuming`() {
        val orderId = OrderId.random()
        // Cents of 13: this gateway settles the charge and deliberately never calls back. See WebshopPaymentProperties.
        val price = Amount.of("1234.13")

        placeCardOrder("Kettle", price, orderId)

        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            assertThat(packagingList.findByReadyToPackTrue()).anyMatch { it.id == orderId.toString() }
        }
        commandBus.send<Any?, PackageOrder>(PackageOrder(orderId))

        // First it becomes an unknown: we asked, and there is a row saying so.
        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            assertThat(pendingCaptures.findById(orderId.toString())).isPresent
        }

        // Then the reconciler asks the gateway directly, and the money turns out to have moved after all.
        await().atMost(Duration.ofSeconds(30)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().paymentStatus).isEqualTo("CAPTURED")
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(pendingCaptures.findById(orderId.toString())).isEmpty()
        }
        assertLostCallbackChasedByTheOrderFlow(orderId)
    }

    /** The version's own record that the card hold was placed and nothing is left waiting for it. */
    protected abstract fun assertHoldRecordedByTheOrderFlow(orderId: OrderId)

    /** The version's own record that the unanswered capture was chased and settled. */
    protected abstract fun assertLostCallbackChasedByTheOrderFlow(orderId: OrderId)

    /** The version's own record of a shipped order. The processors keep none once the money is settled. */
    protected open fun assertShippedByTheOrderFlow(orderId: OrderId) {}

    /** The version's own record of a declined, then cancelled order. */
    protected open fun assertDeclinedByTheOrderFlow(orderId: OrderId) {}

    /** The events on the basket's own stream: written before the request is answered, so there is nothing to await. */
    private fun basketEvents(basketId: ShoppingBasketId): List<Any> =
        eventStore.unitOfWorkFactory.withUnitOfWork<List<Any>> { _ ->
            eventStore.fetchStream(SalesAggregateTypes.SHOPPING_BASKETS, basketId)
                .map { stream -> stream.eventList().map { it.event().deserialize<Any>() } }
                .orElse(emptyList())
        }

    /** Adds a product, buys one unit of it in a new basket, and places the card order as [orderId]. */
    private fun placeCardOrder(productName: String, price: Amount, orderId: OrderId) {
        val productId = ProductId.random()
        val basketId = ShoppingBasketId.random()
        val address = Address("Vestergade 1", "8000", "Aarhus", "DK")

        commandBus.send<Any?, AddProduct>(AddProduct(productId, productName, price))
        commandBus.send<Any?, AddItemToShoppingBasket>(AddItemToShoppingBasket(basketId, productId, price))
        commandBus.send<Any?, RequestCheckOut>(RequestCheckOut(basketId, orderId))
        commandBus.send<Any?, AddShippingDetailsToOrder>(
            AddShippingDetailsToOrder(orderId, address, ShippingMethod.STANDARD)
        )
        commandBus.send<Any?, AddPaymentDetailsToOrder>(
            AddPaymentDetailsToOrder(orderId, address, PaymentMethod.CREDIT_CARD)
        )
        commandBus.send<Any?, PlaceOrder>(PlaceOrder(orderId))
    }

    /** Packs an order whose card hold is placed, and waits until the capture that packing triggers is settled. */
    private fun packOrderAndAwaitSettlement(orderId: OrderId) {
        commandBus.send<Any?, PackageOrder>(PackageOrder(orderId))

        // The work item survives its first step. It used to be deleted here, which took the dispatch action off
        // the warehouse screen with it and left `ShipOrder` reachable only from a test like this one.
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val workItem = packagingList.findById(orderId.toString())
            assertThat(workItem).isPresent
            assertThat(workItem.get().packaged).isTrue()
            assertThat(workItem.get().paymentDeclineReason).isNull()
        }

        // Packing is what charges the card: the automation records the request, calls the gateway, and the
        // gateway answers later on the webhook - twice, as real ones do. Nothing here tells it to; `payment`
        // subscribed to `shipping`'s packaging event and decided for itself.
        await().atMost(Duration.ofSeconds(20)).untilAsserted {
            val summary = orderSummaries.findById(orderId.toString())
            assertThat(summary).isPresent
            assertThat(summary.get().paymentStatus).isEqualTo("CAPTURED")
        }
        // The capture handler is UnitOfWorkMode.NONE: its request was committed before the gateway was called, and
        // nothing - no UnitOfWork, no Spring transaction, no pooled connection - was held while the call blocked.
        assertThat(recordingPaymentGateway.captureCalls[orderId])
            .isEqualTo(
                CaptureCall(
                    unitOfWorkActive = false,
                    springTransactionActive = false,
                    requestVisibleToAnotherTransaction = true
                )
            )
        // Settled, so the parcel may leave - and the unknown-outcome list is empty again.
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val workItem = packagingList.findById(orderId.toString())
            assertThat(workItem).isPresent
            assertThat(workItem.get().paymentSettled).isTrue()
            assertThat(pendingCaptures.findById(orderId.toString())).isEmpty()
        }
    }

    /** The order history over HTTP: the order just shipped is listed first, and the page size is honoured up to its maximum. */
    private fun assertShippedOrderListedInOrderHistory(orderId: OrderId) {
        // The order-history panel asks the same read model without an id, so a shipped order is still listed -
        // it left the warehouse's work list, not the business's record of what happened. It is also the most
        // recently touched order, so it is on the first page.
        mockMvc.perform(get("/api/orders"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.orders[?(@.orderId=='" + orderId + "')].shippingStatus").value("SHIPPED: TRACK-12345"))

        // Paging is done in SQL, so a page carries only its own rows while still counting the whole set.
        mockMvc.perform(get("/api/orders").param("page", "0").param("size", "1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.orders.length()").value(1))
            .andExpect(jsonPath("$.size").value(1))
            .andExpect(jsonPath("$.orders[0].orderId").value(orderId.toString()))

        // A size nobody should be able to ask for comes back clamped rather than honoured.
        mockMvc.perform(get("/api/orders").param("size", "100000"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.size").value(OrderSummaryAPI.MAX_PAGE_SIZE))
    }
}
