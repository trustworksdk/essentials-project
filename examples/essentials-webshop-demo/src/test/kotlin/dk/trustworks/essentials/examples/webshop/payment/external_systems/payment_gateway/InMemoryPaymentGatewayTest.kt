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

package dk.trustworks.essentials.examples.webshop.payment.external_systems.payment_gateway

import com.sun.net.httpserver.HttpServer
import dk.trustworks.essentials.examples.webshop.payment.config.WebshopPaymentProperties
import dk.trustworks.essentials.examples.webshop.payment.types.IdempotencyKey
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.types.Amount
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class InMemoryPaymentGatewayTest {

    private val amount = Amount.of("1999.50")

    /** The body of every callback the gateway delivered, in delivery order. */
    private val callbackBodies = LinkedBlockingQueue<String>()

    private lateinit var webhookEndpoint: HttpServer
    private lateinit var gateway: InMemoryPaymentGateway

    @BeforeEach
    fun startWebhookEndpoint() {
        webhookEndpoint = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        webhookEndpoint.createContext("/") { exchange ->
            callbackBodies.add(exchange.requestBody.readAllBytes().decodeToString())
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        webhookEndpoint.start()

        val port = webhookEndpoint.address.port
        gateway = InMemoryPaymentGateway(
            WebshopPaymentProperties(
                captureRequestLatency = Duration.ZERO,
                webhookDelay = Duration.ZERO,
                duplicateWebhook = false,
                webhookBaseUrl = "http://${webhookEndpoint.address.address.hostAddress}:$port"
            ),
            port
        )
    }

    @AfterEach
    fun stopWebhookEndpoint() {
        webhookEndpoint.stop(0)
    }

    @Test
    fun `Concurrent requests under the same key create one charge`() {
        val concurrentRequests = 8
        val orders = List(200) { OrderId.random() }
        val startTogether = CyclicBarrier(concurrentRequests)

        Executors.newFixedThreadPool(concurrentRequests).use { callers ->
            orders.forEach { orderId ->
                val key = IdempotencyKey.forOrderCapture(orderId)
                val accepted = callers.invokeAll(List(concurrentRequests) {
                    Callable {
                        startTogether.await()
                        gateway.requestCapture(key, orderId, amount)
                    }
                }).map { it.get() }

                assertThat(accepted.distinct()).`as`("every caller is answered for the same charge").hasSize(1)
            }
        }

        // The gateway delivers callbacks one at a time, in the order they were scheduled. So once this last order's
        // callback is here, any second callback for an earlier order is here too.
        val lastOrder = OrderId.random()
        gateway.requestCapture(IdempotencyKey.forOrderCapture(lastOrder), lastOrder, amount)
        val delivered = callbacksUpTo(lastOrder)

        assertThat(orders).allSatisfy { orderId ->
            assertThat(delivered.filter { orderId.toString() in it })
                .`as`("callbacks for order '%s'", orderId)
                .hasSize(1)
        }
    }

    private fun callbacksUpTo(lastOrder: OrderId): List<String> {
        val delivered = mutableListOf<String>()
        do {
            val body = checkNotNull(callbackBodies.poll(10, TimeUnit.SECONDS)) { "No callback for order '$lastOrder'" }
            delivered += body
        } while (lastOrder.toString() !in body)
        return delivered
    }
}
