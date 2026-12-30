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

package dk.trustworks.essentials.examples.webshop.fulfilment.workflow

import dk.trustworks.essentials.components.workflows.shadow.ShadowOutcome
import dk.trustworks.essentials.components.workflows.shadow.ShadowRun
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.types.Amount
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * [OrderFulfilment] as a specification: every path of the flow as a shadow run - the definition's own code against
 * an in-memory history, activities stubbed, signals delivered on a virtual clock. No database, no Spring, no gateway;
 * the whole suite runs in milliseconds, timers included.
 */
class OrderFulfilmentShadowTest {

    private val orderId = OrderId.of("order-1")
    private val reAskAfter = Duration.ofSeconds(15)
    private val total = Amount.of("1999.50")

    /** The kind of every request a stub answered, in order. */
    private val asked = mutableListOf<String>()

    private fun order(byCard: Boolean = true, authorized: Boolean = true): ShadowRun =
        ShadowRun.of(OrderFulfilment())
            .input(FulfilOrder(orderId, reAskAfter))
            .strict()
            .stub(LookUpPaymentTerms::class.java) { asked += "look-up"; PaymentTerms(total, byCard) }
            .stub(PlaceHold::class.java) { asked += "hold"; HoldAnswer(authorized) }
            .stub(RecordCaptureRequest::class.java) { asked += "record-request"; Done() }
            .stub(RequestCapture::class.java) { asked += "request-capture"; Done("CAP-1") }
            .stub(AskGatewayAboutCapture::class.java) { asked += "ask-gateway"; Done("PENDING") }

    private val packed = WarehouseDecision.Packed(orderId)
    private val captured = CaptureSettled.Captured(orderId, "CAP-1")
    private val shipped = Shipped(orderId, "TRACK-1")

    @Test
    fun `a card order is held, captured once packed, and shipped`() {
        val result = order()
            .signal(Duration.ofHours(1), packed)
            .signal(Duration.ofHours(1).plusSeconds(2), captured)
            .signal(Duration.ofHours(2), shipped)
            .run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Completed(FulfilmentOutcome.SHIPPED))
        assertThat(asked).containsExactly("look-up", "hold", "record-request", "request-capture")
    }

    @Test
    fun `a declined hold ends the flow before the warehouse is waited for`() {
        val result = order(authorized = false).run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Completed(FulfilmentOutcome.HOLD_DECLINED))
        assertThat(asked).containsExactly("look-up", "hold")
    }

    @Test
    fun `an invoice order needs no hold and no capture`() {
        val result = order(byCard = false)
            .signal(Duration.ofHours(1), packed)
            .signal(Duration.ofHours(2), shipped)
            .run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Completed(FulfilmentOutcome.SHIPPED))
        assertThat(asked).containsExactly("look-up")
    }

    @Test
    fun `an order cancelled before packing takes no money`() {
        val result = order()
            .signal(Duration.ofHours(1), WarehouseDecision.Cancelled(orderId, "customer changed their mind"))
            .run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Completed(FulfilmentOutcome.CANCELLED))
        assertThat(asked).containsExactly("look-up", "hold")
    }

    @Test
    fun `a capture refused after packing ends the flow without shipping`() {
        val result = order()
            .signal(Duration.ofHours(1), packed)
            .signal(Duration.ofHours(1).plusSeconds(2), CaptureSettled.Failed(orderId, "refused to settle"))
            .run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Completed(FulfilmentOutcome.CAPTURE_FAILED))
    }

    @Test
    fun `a lost webhook is chased by asking the gateway until an outcome is recorded`() {
        // The outcome arrives 40 s after packing: after the first two re-asks (at 15 s and 30 s), before the third.
        val result = order()
            .signal(Duration.ofHours(1), packed)
            .signal(Duration.ofHours(1).plusSeconds(40), captured)
            .signal(Duration.ofHours(2), shipped)
            .run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Completed(FulfilmentOutcome.SHIPPED))
        assertThat(asked).containsExactly("look-up", "hold", "record-request", "request-capture", "ask-gateway", "ask-gateway")
    }

    @Test
    fun `a capture nobody ever answers fails the workflow after the last re-ask`() {
        val result = order()
            .signal(Duration.ofHours(1), packed)
            .run()

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Failed::class.java)
        assertThat((result.outcome() as ShadowOutcome.Failed).reason()).contains("after 20 re-asks")
        assertThat(asked.count { it == "ask-gateway" }).isEqualTo(20)
    }

    @Test
    fun `a packed order waits for the warehouse to ship it`() {
        val result = order()
            .signal(Duration.ofHours(1), packed)
            .signal(Duration.ofHours(1).plusSeconds(2), captured)
            .run()

        assertThat(result.outcome()).isEqualTo(ShadowOutcome.Waiting())
    }

    /** Phase 8's equivalence check, on this flow: history snapshots change neither the outcome nor the trace. */
    @Test
    fun `snapshots change no scenario`() {
        val scenarios: List<() -> ShadowRun> = listOf(
            { order().signal(Duration.ofHours(1), packed).signal(Duration.ofHours(1).plusSeconds(40), captured).signal(Duration.ofHours(2), shipped) },
            { order(byCard = false).signal(Duration.ofHours(1), packed).signal(Duration.ofHours(2), shipped) },
            { order().signal(Duration.ofHours(1), WarehouseDecision.Cancelled(orderId, "changed their mind")) }
        )
        for (scenario in scenarios) {
            val full = scenario().run()
            for (every in intArrayOf(1, 2, 3, 5, 8)) {
                val snapshotted = scenario().snapshotEvery(every).run()
                assertThat(snapshotted.outcome()).`as`("snapshot every %d", every).isEqualTo(full.outcome())
                assertThat(snapshotted.trace()).`as`("snapshot every %d", every).isEqualTo(full.trace())
            }
        }
    }
}
