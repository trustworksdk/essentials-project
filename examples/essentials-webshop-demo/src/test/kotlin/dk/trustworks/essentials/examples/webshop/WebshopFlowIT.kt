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

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreUnitOfWorkFactory
import dk.trustworks.essentials.components.foundation.messaging.queue.MessageDeliveryClassifier
import dk.trustworks.essentials.examples.webshop.payment.automations.capture_funds_when_packaged.CaptureFundsWhenPackagedPolicy
import dk.trustworks.essentials.examples.webshop.payment.automations.capture_funds_when_packaged.OrderAwaitingCapture
import dk.trustworks.essentials.examples.webshop.payment.automations.capture_funds_when_packaged.OrderAwaitingCaptureRepository
import dk.trustworks.essentials.examples.webshop.payment.automations.hold_funds_on_order_placed.HoldFundsOnOrderPlacedPolicy
import dk.trustworks.essentials.examples.webshop.payment.automations.hold_funds_on_order_placed.OrderAwaitingHold
import dk.trustworks.essentials.examples.webshop.payment.automations.hold_funds_on_order_placed.OrderAwaitingHoldRepository
import dk.trustworks.essentials.examples.webshop.payment.events.CreditCardHoldPlaced
import dk.trustworks.essentials.examples.webshop.payment.events.FundsCaptured
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.sales.events.OrderPlaced
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.types.Amount
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The order flow on the event processors - `HoldFundsOnOrderPlacedPolicy`, `CaptureFundsWhenPackagedPolicy` and the
 * scheduled `CaptureReconciler` - the default. The scenarios are in [AbstractWebshopFlowIT].
 */
class WebshopFlowIT : AbstractWebshopFlowIT() {

    companion object {
        /** Started in the companion's init, not with `@Container`: see [AbstractWebshopFlowIT.startPostgres]. */
        val postgres: PostgreSQLContainer = startPostgres()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = registerProperties(registry, postgres)
    }

    @Autowired
    private lateinit var awaitingHold: OrderAwaitingHoldRepository

    @Autowired
    private lateinit var awaitingCapture: OrderAwaitingCaptureRepository

    @Autowired
    private lateinit var holdPolicy: HoldFundsOnOrderPlacedPolicy

    @Autowired
    private lateinit var capturePolicy: CaptureFundsWhenPackagedPolicy

    @Autowired
    private lateinit var unitOfWorkFactory: EventStoreUnitOfWorkFactory<*>

    /** The automation's own work item is closed once the outcome is recorded, so nothing is left waiting. */
    override fun assertHoldRecordedByTheOrderFlow(orderId: OrderId) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            val workItem = awaitingHold.findById(orderId.toString())
            assertThat(workItem).isPresent
            assertThat(workItem.get().outcome).isEqualTo("HELD")
        }
    }

    override fun assertLostCallbackChasedByTheOrderFlow(orderId: OrderId) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(awaitingCapture.findById(orderId.toString()).get().outcome).isEqualTo("CAPTURED")
        }
    }

    @Test
    fun `a hold handler that read a stale row fails before it asks the gateway, and its retry keeps both facts`() {
        val orderId = OrderId.random()
        val amount = Amount.of("1999.50")
        awaitingHold.save(OrderAwaitingHold(id = orderId.toString(), total = amount, paymentMethod = "CREDIT_CARD"))

        val conflict = catchThrowable {
            inUnitOfWorkOvertakenBy(
                read = { awaitingHold.findById(orderId.toString()) },
                overtaking = { holdPolicy.on(CreditCardHoldPlaced(orderId, amount, "AUTH-1")) },
                handler = { holdPolicy.on(OrderPlaced(orderId)) }
            )
        }

        assertThat(causesOf(conflict)).hasAtLeastOneElementOfType(OptimisticLockingFailureException::class.java)
        assertThat(MessageDeliveryClassifier.findBuiltInPermanentError(conflict)).isEmpty
        assertThat(recordingPaymentGateway.holdCalls).doesNotContain(orderId)

        unitOfWorkFactory.withUnitOfWork<Unit> { _ -> holdPolicy.on(OrderPlaced(orderId)) }

        val row = awaitingHold.findById(orderId.toString()).get()
        assertThat(row.placed).isTrue()
        assertThat(row.outcome).isEqualTo("HELD")
        assertThat(recordingPaymentGateway.holdCalls).doesNotContain(orderId)
    }

    @Test
    fun `a capture handler that read a stale row fails, and its retry keeps both facts`() {
        val orderId = OrderId.random()
        val amount = Amount.of("1999.50")
        val captured = FundsCaptured(orderId, amount, IdempotencyKey.forOrderCapture(orderId), "CAP-1")
        awaitingCapture.save(OrderAwaitingCapture(id = orderId.toString()))

        val conflict = catchThrowable {
            inUnitOfWorkOvertakenBy(
                read = { awaitingCapture.findById(orderId.toString()) },
                overtaking = { capturePolicy.on(CreditCardHoldPlaced(orderId, amount, "AUTH-1")) },
                handler = { capturePolicy.on(captured) }
            )
        }

        assertThat(causesOf(conflict)).hasAtLeastOneElementOfType(OptimisticLockingFailureException::class.java)
        assertThat(MessageDeliveryClassifier.findBuiltInPermanentError(conflict)).isEmpty

        unitOfWorkFactory.withUnitOfWork<Unit> { _ -> capturePolicy.on(captured) }

        val row = awaitingCapture.findById(orderId.toString()).get()
        assertThat(row.authorizedAmount).isEqualTo(amount)
        assertThat(row.outcome).isEqualTo("CAPTURED")
    }

    /** Neither handler finds a row, so both insert one: the second insert must fail, not replace the first row. */
    @Test
    fun `two handlers creating the same row do not replace each other's row`() {
        val orderId = OrderId.random()

        val conflict = catchThrowable {
            inUnitOfWorkOvertakenBy(
                read = { assertThat(awaitingHold.findById(orderId.toString())).isEmpty },
                overtaking = { awaitingHold.save(OrderAwaitingHold(id = orderId.toString(), outcome = "HELD")) },
                handler = { awaitingHold.saveAndFlush(OrderAwaitingHold(id = orderId.toString(), placed = true)) }
            )
        }

        assertThat(causesOf(conflict)).hasAtLeastOneElementOfType(DataIntegrityViolationException::class.java)
        assertThat(MessageDeliveryClassifier.findBuiltInPermanentError(conflict)).isEmpty
        assertThat(awaitingHold.findById(orderId.toString()).get().outcome).isEqualTo("HELD")
    }

    /**
     * Runs [handler] in a unit of work that has done [read] before [overtaking] commits in another one. Hibernate
     * answers the handler's own `findById` with the entity [read] loaded, so the handler works on the stale row, as it
     * does when two inbox consumers handle events of the same order at the same time.
     */
    private fun inUnitOfWorkOvertakenBy(read: () -> Unit, overtaking: () -> Unit, handler: () -> Unit) {
        unitOfWorkFactory.withUnitOfWork<Unit> { _ ->
            read()
            CompletableFuture.runAsync { unitOfWorkFactory.withUnitOfWork<Unit> { _ -> overtaking() } }
                .get(10, TimeUnit.SECONDS)
            handler()
        }
    }

    private fun causesOf(error: Throwable?): List<Throwable> = generateSequence(error) { it.cause }.toList()
}
