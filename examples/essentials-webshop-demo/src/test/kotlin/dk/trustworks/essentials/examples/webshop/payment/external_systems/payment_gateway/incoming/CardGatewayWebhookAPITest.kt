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

package dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway.incoming

import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inbox
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.InboxConfig
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.Inboxes
import dk.trustworks.essentials.examples.webshop.payment.config.WebshopPaymentProperties
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.payment.use_cases.record_capture_outcome.RecordCaptureOutcome
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.reactive.command.CommandBus
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * Who may tell this shop that a card was charged: only a caller that sends the shared secret. Everyone else is
 * answered `401`, and nothing they sent reaches the inbox.
 */
class CardGatewayWebhookAPITest {
    private val secret = "the-gateway-secret"
    private val inbox = mock(Inbox::class.java)
    private val mockMvc: MockMvc

    init {
        val inboxes = mock(Inboxes::class.java)
        `when`(inboxes.getOrCreateInbox(any(InboxConfig::class.java), any(CommandBus::class.java))).thenReturn(inbox)
        val properties = WebshopPaymentProperties(webhookSecret = secret)
        val api = CardGatewayWebhookAPI(inboxes, mock(CommandBus::class.java), properties)
        mockMvc = MockMvcBuilders.standaloneSetup(api).build()
    }

    @Test
    fun `a callback without a signature is refused and not stored`() {
        deliver(signature = null).andExpect(status().isUnauthorized)

        verifyNoInteractions(inbox)
    }

    @Test
    fun `a callback with a wrong signature is refused and not stored`() {
        // The last two share a prefix with the secret: a comparison that stops too early would let them in.
        listOf("", "something-else", secret.dropLast(1), secret + "x").forEach {
            deliver(signature = it).andExpect(status().isUnauthorized)
        }

        verifyNoInteractions(inbox)
    }

    @Test
    fun `a callback with the right signature is stored and accepted`() {
        deliver(signature = secret).andExpect(status().isAccepted)

        verify(inbox).addMessageReceived(
            RecordCaptureOutcome(
                id = OrderId.of("order-1"),
                idempotencyKey = IdempotencyKey.of("capture:order-1"),
                gatewayReference = "CAP-1"
            )
        )
    }

    private fun deliver(signature: String?): ResultActions {
        val request = post("/api/payment/webhooks/card-gateway")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"idempotencyKey":"capture:order-1","orderId":"order-1","gatewayReference":"CAP-1"}""")
        signature?.let { request.header(CardGatewayWebhookAPI.SIGNATURE_HEADER, it) }
        return mockMvc.perform(request)
    }
}
