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

import dk.trustworks.essentials.examples.webshop.payment.automations.capture_funds_when_packaged.OrderAwaitingCaptureRepository
import dk.trustworks.essentials.examples.webshop.payment.automations.hold_funds_on_order_placed.OrderAwaitingHoldRepository
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration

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
}
