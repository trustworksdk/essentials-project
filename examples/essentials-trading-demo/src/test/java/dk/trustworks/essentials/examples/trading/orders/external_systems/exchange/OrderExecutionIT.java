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

package dk.trustworks.essentials.examples.trading.orders.external_systems.exchange;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.examples.trading.accounts.views.account_overview.AccountOverview;
import dk.trustworks.essentials.examples.trading.orders.automations.apply_order_to_account.OrderLedgerEventLogReaction;
import dk.trustworks.essentials.examples.trading.orders.types.OrderStatus;
import dk.trustworks.essentials.examples.trading.orders.views.orders.OrderView;
import dk.trustworks.essentials.types.Money;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The real order flow on the {@code OrderExecution} durable workflow ({@code event-log,workflows}, stub exchange): the
 * router and ledger processors are not built, and the workflow submits, cancels, books and releases. The limit budget is
 * shortened here so the unreachable-exchange case ends quickly; the market budget keeps its default.
 */
@Testcontainers
@SpringBootTest(properties = {
        "trading-demo.queue-load.enabled=false",
        "trading-demo.orders.stub-exchange.resting-instruments=RESTING",
        "trading-demo.orders.stub-exchange.unreachable-instruments=DOWN",
        "trading-demo.orders.execution-workflow.submit-initial-backoff=100ms",
        "trading-demo.orders.execution-workflow.submit-max-backoff=200ms",
        "trading-demo.orders.execution-workflow.submit-attempts=3",
        // ACME quoted still at bid 99.95 / ask 100.05, so fill prices are exact
        "trading-demo.market-data.synthetic.instruments.ACME=100.00",
        // A market order needs a current quote to be placed, also on the unreachable instrument
        "trading-demo.market-data.synthetic.instruments.DOWN=100.00",
        "trading-demo.market-data.synthetic.volatility=0",
        "trading-demo.market-data.synthetic.tick-interval=200ms",
        // The default pool (10) is exhausted once the engine consumes beside the demo's processors
        "spring.datasource.hikari.maximum-pool-size=40"
}, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"event-log", "workflows"})
@DirtiesContext // close while this class's container is still up; a cached context outlives it and stalls the next context switch
class OrderExecutionIT {
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("trading-demo-order-execution-it-db")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
    }

    @Autowired
    private TestRestTemplate   restTemplate;
    @Autowired
    private DurableWorkflows   workflows;
    @Autowired
    private ApplicationContext context;

    @Test
    void the_workflow_replaces_the_router_and_the_ledger_processor() {
        assertThat(context.getBeanNamesForType(ExchangeOrderRouterEventLogReaction.class)).isEmpty();
        assertThat(context.getBeanNamesForType(OrderLedgerEventLogReaction.class)).isEmpty();
        assertThat(context.getBeanNamesForType(OrderExecutionFeed.class)).hasSize(1);
    }

    @Test
    void a_filled_buy_is_booked_and_the_rest_of_its_hold_released_by_its_workflow() {
        openFundedAccount("ACC-WF-FILL", "10000");
        assertThat(placeOrder("ACC-WF-FILL", "ORD-WF-FILL-1", "ACME", 10, "101").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // Held 10 x 101 = 1010; filled 10 @ 100.05 = 1000.50; the remaining 9.50 released
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(status("ORD-WF-FILL-1")).isEqualTo(WorkflowInstanceStatus.COMPLETED);
            assertThat(projectedOrder("ACC-WF-FILL", "ORD-WF-FILL-1").status()).isEqualTo(OrderStatus.FILLED);
            var account = overview("ACC-WF-FILL");
            assertMoney(account.pendingCashOut(), "1000.50");
            assertMoney(account.held(), "0");
            assertMoney(account.buyingPower(), "8999.50");
        });
        assertThat(completedSteps("ORD-WF-FILL-1")).contains(OrderExecution.SUBMIT, OrderExecution.RELEASE)
                                                   .anyMatch(step -> step.startsWith(OrderExecution.BOOK_PREFIX));
    }

    @Test
    void a_customer_cancel_of_a_resting_order_cancels_it_and_releases_its_hold() {
        openFundedAccount("ACC-WF-CANCEL", "5000");
        assertThat(placeOrder("ACC-WF-CANCEL", "ORD-WF-CANCEL-1", "RESTING", 10, "100").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(projectedOrder("ACC-WF-CANCEL", "ORD-WF-CANCEL-1").status()).isEqualTo(OrderStatus.OPEN);
            assertMoney(overview("ACC-WF-CANCEL").held(), "1000");
        });

        assertThat(alice().postForEntity("/api/accounts/ACC-WF-CANCEL/orders/ORD-WF-CANCEL-1/cancellation", null, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(status("ORD-WF-CANCEL-1")).isEqualTo(WorkflowInstanceStatus.COMPLETED);
            assertThat(projectedOrder("ACC-WF-CANCEL", "ORD-WF-CANCEL-1").status()).isEqualTo(OrderStatus.CANCELLED);
            var account = overview("ACC-WF-CANCEL");
            assertMoney(account.held(), "0");
            assertMoney(account.buyingPower(), "5000");
        });
        assertThat(completedSteps("ORD-WF-CANCEL-1")).contains(OrderExecution.SUBMIT, OrderExecution.CANCEL, OrderExecution.RELEASE);
    }

    @Test
    void an_unreachable_exchange_shows_submit_retries_then_rejects_the_order_and_releases_its_hold() {
        openFundedAccount("ACC-WF-DOWN", "1000");
        assertThat(placeOrder("ACC-WF-DOWN", "ORD-WF-DOWN-1", "DOWN", 5, "100").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(status("ORD-WF-DOWN-1")).isEqualTo(WorkflowInstanceStatus.COMPLETED);
            var order = projectedOrder("ACC-WF-DOWN", "ORD-WF-DOWN-1");
            assertThat(order.status()).isEqualTo(OrderStatus.REJECTED);
            assertThat(order.reason()).isEqualTo(ExchangeOrderRouter.EXCHANGE_UNAVAILABLE);
            var account = overview("ACC-WF-DOWN");
            assertMoney(account.held(), "0");
            assertMoney(account.buyingPower(), "1000");
        });
        var history = workflows.history(OrderExecution.NAME, WorkflowId.of("ORD-WF-DOWN-1"));
        // 3 attempts: the first two fail and are retried, the third fails the step
        assertThat(history.stream().filter(HistoryEvent.ActivityAttemptFailed.class::isInstance).count()).isGreaterThanOrEqualTo(2);
        assertThat(completedSteps("ORD-WF-DOWN-1")).contains(OrderExecution.REJECT, OrderExecution.RELEASE).doesNotContain(OrderExecution.SUBMIT);
    }

    @Test
    void a_market_order_to_an_unreachable_exchange_is_rejected_on_the_short_market_budget() {
        openFundedAccount("ACC-WF-MKT-DOWN", "1000");
        var placedAt = System.nanoTime();
        assertThat(placeMarketOrder("ACC-WF-MKT-DOWN", "ORD-WF-MKT-DOWN-1", "DOWN", 5).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(status("ORD-WF-MKT-DOWN-1")).isEqualTo(WorkflowInstanceStatus.COMPLETED);
            var order = projectedOrder("ACC-WF-MKT-DOWN", "ORD-WF-MKT-DOWN-1");
            assertThat(order.status()).isEqualTo(OrderStatus.REJECTED);
            assertThat(order.reason()).isEqualTo(ExchangeOrderRouter.EXCHANGE_UNAVAILABLE);
            var account = overview("ACC-WF-MKT-DOWN");
            assertMoney(account.held(), "0");
            assertMoney(account.buyingPower(), "1000");
        });
        // The default market budget: 4 attempts, 0.25 + 0.5 + 1 s of waits, far below the limit budget's minutes
        assertThat(Duration.ofNanos(System.nanoTime() - placedAt)).isLessThan(Duration.ofSeconds(30));
        var history = workflows.history(OrderExecution.NAME, WorkflowId.of("ORD-WF-MKT-DOWN-1"));
        assertThat(history.stream().filter(HistoryEvent.ActivityAttemptFailed.class::isInstance).count()).isGreaterThanOrEqualTo(3);
        assertThat(completedSteps("ORD-WF-MKT-DOWN-1")).contains(OrderExecution.REJECT, OrderExecution.RELEASE).doesNotContain(OrderExecution.SUBMIT);
    }

    private WorkflowInstanceStatus status(String orderId) {
        return workflows.status(OrderExecution.NAME, WorkflowId.of(orderId)).map(WorkflowStatus::status).orElse(null);
    }

    private java.util.List<String> completedSteps(String orderId) {
        return workflows.history(OrderExecution.NAME, WorkflowId.of(orderId)).stream()
                        .filter(HistoryEvent.ActivityCompleted.class::isInstance)
                        .map(e -> ((HistoryEvent.ActivityCompleted) e).step().toString())
                        .toList();
    }

    private TestRestTemplate operator() {
        return restTemplate.withBasicAuth("operator@demo.local", "operator-demo-password");
    }

    private TestRestTemplate alice() {
        return restTemplate.withBasicAuth("alice@demo.local", "alice-demo-password");
    }

    private static Map<String, Object> usd(String amount) {
        return Map.of("amount", new BigDecimal(amount), "currency", "USD");
    }

    private static void assertMoney(Money actual, String expected) {
        assertThat(actual.getAmount().value()).as("%s should be %s", actual, expected).isEqualByComparingTo(new BigDecimal(expected));
    }

    private void openFundedAccount(String accountId, String cash) {
        assertThat(alice().postForEntity("/api/accounts", Map.of("accountId", accountId, "ownerId", "USR-ALICE", "currency", "USD"), Void.class)
                          .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var deposit = operator().postForEntity("/api/admin/accounts/" + accountId + "/deposits",
                                               Map.of("accountId", accountId, "depositId", "DEP-" + accountId, "amount", usd(cash), "businessDate", "2030-01-07"),
                                               String.class);
        assertThat(deposit.getStatusCode()).as("%s", deposit.getBody()).isEqualTo(HttpStatus.OK);
        await().atMost(TIMEOUT).until(() -> alice().getForEntity("/api/accounts/" + accountId + "/orders", String.class).getStatusCode() == HttpStatus.OK);
    }

    private org.springframework.http.ResponseEntity<String> placeOrder(String accountId, String orderId, String instrument, long quantity, String limit) {
        return alice().postForEntity("/api/accounts/" + accountId + "/orders",
                                     Map.of("orderId", orderId, "accountId", accountId, "instrumentId", instrument, "side", "BUY", "type", "LIMIT",
                                            "quantity", quantity, "limitPrice", usd(limit)),
                                     String.class);
    }

    private org.springframework.http.ResponseEntity<String> placeMarketOrder(String accountId, String orderId, String instrument, long quantity) {
        return alice().postForEntity("/api/accounts/" + accountId + "/orders",
                                     Map.of("orderId", orderId, "accountId", accountId, "instrumentId", instrument, "side", "BUY", "type", "MARKET",
                                            "quantity", quantity),
                                     String.class);
    }

    private OrderView projectedOrder(String accountId, String orderId) {
        var order = alice().getForEntity("/api/accounts/" + accountId + "/orders/" + orderId, OrderView.class).getBody();
        assertThat(order).as("order %s not projected yet", orderId).isNotNull();
        return order;
    }

    private AccountOverview overview(String accountId) {
        return alice().getForEntity("/api/accounts/" + accountId, AccountOverview.class).getBody();
    }
}
