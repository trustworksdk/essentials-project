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

import dk.trustworks.essentials.components.workflows.DurableWorkflows
import dk.trustworks.essentials.components.workflows.WorkflowId
import dk.trustworks.essentials.components.workflows.WorkflowInstanceStatus
import dk.trustworks.essentials.components.workflows.WorkflowName
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent
import dk.trustworks.essentials.examples.webshop.fulfilment.workflow.FulfilmentOutcome
import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration

/**
 * The same scenarios as [WebshopFlowIT], with the order flow run by the durable workflow `OrderFulfilment` (the
 * `workflow` profile) instead of the event processors: same commands in, same read models out. What this class
 * adds is the workflow's own record of each order - its status and its history.
 */
@ActiveProfiles("workflow")
class WebshopWorkflowFlowIT : AbstractWebshopFlowIT() {

    companion object {
        /** Its own database: see [AbstractWebshopFlowIT.registerProperties]. */
        val postgres: PostgreSQLContainer = startPostgres()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = registerProperties(registry, postgres)

        private val ORDER_FULFILMENT = WorkflowName.of("OrderFulfilment")
        private val logger = LoggerFactory.getLogger(WebshopWorkflowFlowIT::class.java)
    }

    @Autowired
    private lateinit var workflows: DurableWorkflows

    @Autowired
    private lateinit var jdbc: JdbcTemplate

    /** Every instance's status and history in the test log, so a scenario that times out shows where its order stopped. */
    @AfterEach
    fun logInstances() {
        jdbc.queryForList("select workflow_id from wf_instance_heads where type_name = 'OrderFulfilment'", String::class.java)
            .forEach { id ->
                val workflowId = WorkflowId.of(id)
                logger.info("OrderFulfilment '{}': {}\n  {}", id, workflows.status(ORDER_FULFILMENT, workflowId).map { it.status() }.orElse(null),
                            workflows.history(ORDER_FULFILMENT, workflowId).joinToString("\n  "))
            }
    }

    /** The hold is a completed step, and the workflow now waits for the warehouse. */
    override fun assertHoldRecordedByTheOrderFlow(orderId: OrderId) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(completedSteps(orderId)).contains("look-up-payment", "place-hold")
            assertThat(workflowStatus(orderId)).isEqualTo(WorkflowInstanceStatus.WAITING_SIGNAL)
        }
    }

    /** No webhook came, so the re-ask timer fired and the workflow asked the gateway - then went on to wait for dispatch. */
    override fun assertLostCallbackChasedByTheOrderFlow(orderId: OrderId) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(completedSteps(orderId)).contains("record-capture-request", "request-capture", "ask-gateway-1")
            assertThat(workflowStatus(orderId)).isEqualTo(WorkflowInstanceStatus.WAITING_SIGNAL)
        }
    }

    /** Completed with its result - and listed by the admin console's Workflows view, which reads the same instance. */
    override fun assertShippedByTheOrderFlow(orderId: OrderId) {
        assertCompletedWith(orderId, FulfilmentOutcome.SHIPPED)
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            mockMvc.perform(get("/api/essentials/admin/v1/workflows/instances/OrderFulfilment/{id}", orderId.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.instance.status").value("COMPLETED"))
        }
    }

    override fun assertDeclinedByTheOrderFlow(orderId: OrderId) = assertCompletedWith(orderId, FulfilmentOutcome.HOLD_DECLINED)

    private fun assertCompletedWith(orderId: OrderId, outcome: FulfilmentOutcome) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(workflowStatus(orderId)).isEqualTo(WorkflowInstanceStatus.COMPLETED)
            assertThat(history(orderId).filterIsInstance<HistoryEvent.WorkflowCompleted>().map { it.result() })
                .containsExactly(outcome)
        }
    }

    private fun workflowStatus(orderId: OrderId): WorkflowInstanceStatus? =
        workflows.status(ORDER_FULFILMENT, WorkflowId.of(orderId)).map { it.status() }.orElse(null)

    private fun history(orderId: OrderId): List<HistoryEvent> = workflows.history(ORDER_FULFILMENT, WorkflowId.of(orderId))

    private fun completedSteps(orderId: OrderId): List<String> =
        history(orderId).filterIsInstance<HistoryEvent.ActivityCompleted>().map { it.step().toString() }
}
