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

package dk.trustworks.essentials.examples.trading._durable_workflows;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.shadow.*;
import dk.trustworks.essentials.components.workflows.upgrade.UpgradeCheck;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The demo's version upgrade end to end, as an operator runs it from the console's Workflows page: orders start on
 * {@link OrderLifecycle} version 1 ({@code trading-demo.workflows.start-version} defaults to 1 although version 2 is
 * registered), the read-only check and an instance's shadow preview report what an upgrade to {@link OrderLifecycleV2}
 * would do without writing anything, and {@code upgradeAll} then does what the check reported. The upgraded orders finish
 * on version 2 under its renamed step and timer: half are filled (the renamed close timer is cancelled, the order
 * settles), half are not (the renamed close timer fires, the reservation is released).
 * <p>
 * Deterministic: the orders are started directly with ids no fill reaches (only {@code GATE-} orders self-fill, and the
 * demo places no orders here), and the check runs only once each order's submit step has completed, so no activity
 * attempt is in flight and nothing lands in {@code retryLater}; until their close each order only waits on its timer.
 */
@Testcontainers
@SpringBootTest(properties = {
        "trading-demo.queue-load.enabled=false",
        "trading-demo.market-data.synthetic.tick-interval=200ms",
        // The default pool (10) is exhausted once the engine consumes beside the demo's processors
        "spring.datasource.hikari.maximum-pool-size=40"
})
@ActiveProfiles({"event-log", "workflows"})
@DirtiesContext // close while this class's container is still up; a cached context outlives it and stalls the next context switch
class OrderLifecycleUpgradeIT {
    static final WorkflowName NAME        = E2OrderProcesses.NAME;
    static final WorkflowType V1          = WorkflowType.of("OrderLifecycle", 1);
    static final int          ORDERS      = 4;
    /** Long enough for the check, the preview and the upgrade to run before any order's close */
    static final Duration     CLOSE_AFTER = Duration.ofSeconds(30);
    static final Duration     SETTLE_AFTER = Duration.ofSeconds(35);
    static final BigDecimal   PRICE       = new BigDecimal("100.00");

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("trading-demo-workflow-upgrade-it-db")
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
    private DurableWorkflows workflows;
    @Autowired
    private E2OrderProcesses processes;

    @Test
    void orders_started_on_version_1_are_checked_previewed_and_upgraded_to_version_2_and_finish_there() {
        assertThat(processes.startType()).isEqualTo(V1);
        var ids = IntStream.range(0, ORDERS).mapToObj(i -> WorkflowId.of("UPG-" + i)).toList();
        var startedAt = Instant.now();
        ids.forEach(id -> processes.start(GateModes.order(id.toString(), "ACC-UPG", "ACME", Side.BUY, 10, PRICE, startedAt, CLOSE_AFTER, SETTLE_AFTER)));
        var closesAt = startedAt.plus(CLOSE_AFTER);

        // each order reserved and submitted, then waiting for fills until its close: no attempt in flight
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> ids.forEach(id -> assertThat(workflows.history(NAME, id))
                .anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(HistoryEvent.ActivityCompleted.class, c -> assertThat((Object) c.step()).isEqualTo(StepId.of("submit"))))));
        ids.forEach(id -> assertThat(workflows.status(NAME, id)).hasValueSatisfying(s -> assertThat((Object) s.type()).isEqualTo(V1)));
        var historySizes = new HashMap<WorkflowId, Integer>();
        ids.forEach(id -> historySizes.put(id, workflows.history(NAME, id).size()));

        // Check upgrade: the dry run lists every order as upgradable (awaited only for the instances view to list them)
        var check = new UpgradeCheck[1];
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            check[0] = workflows.checkUpgradeAll(V1, 2, null, 100);
            assertThat(check[0].wouldUpgrade()).containsAll(ids);
        });
        assertThat(check[0].wouldRefuse()).isEmpty();
        assertThat(check[0].retryLater()).isEmpty();

        // Shadow with version 2: the preview upgrades an in-memory copy and runs it to its close, under the new timer id
        var preview = workflows.shadowUpgrade(NAME, ids.getFirst(), 2)
                               .lenient()
                               .stub(ReleaseReservation.class, r -> new Done())
                               .run();
        assertThat(preview.outcome()).isNotInstanceOf(ShadowOutcome.Diverged.class)
                                     .isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(preview.trace()).extracting(TraceEntry::fact).contains(new Fact.TimerFired(TimerId.of(OrderLifecycleV2.DAY_CLOSE_TIMER)));

        // neither the check nor the preview wrote anything
        ids.forEach(id -> {
            assertThat(workflows.status(NAME, id)).hasValueSatisfying(s -> assertThat((Object) s.type()).isEqualTo(V1));
            assertThat(workflows.history(NAME, id)).hasSize(historySizes.get(id));
        });

        // Upgrade all: does what the check said, before any order's close
        assertThat(Instant.now()).as("the upgrade must run before the orders' close at %s", closesAt).isBefore(closesAt.minusSeconds(5));
        var summary = workflows.upgradeAll(V1, 2, null, 100);
        assertThat(summary.upgraded()).containsExactlyInAnyOrderElementsOf(check[0].wouldUpgrade());
        assertThat(summary.refused()).isEmpty();
        assertThat(summary.retryLater()).isEmpty();
        ids.forEach(id -> assertThat(workflows.status(NAME, id)).hasValueSatisfying(s -> assertThat((Object) s.type()).isEqualTo(WorkflowType.of("OrderLifecycle", 2))));

        // the upgraded orders finish on version 2: the even ones filled and settled, the odd ones expire at their close
        var filled = ids.stream().filter(id -> Integer.parseInt(id.toString().substring(4)) % 2 == 0).toList();
        filled.forEach(id -> processes.fill(id.toString(), new Fill("F-" + id, 10, PRICE)));
        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> ids.forEach(id -> assertThat(workflows.status(NAME, id))
                .hasValueSatisfying(s -> assertThat(s.status()).isEqualTo(WorkflowInstanceStatus.COMPLETED))));
        var closeTimer = TimerId.of(OrderLifecycleV2.DAY_CLOSE_TIMER);
        for (var id : ids) {
            var history = workflows.history(NAME, id);
            if (filled.contains(id)) {
                assertThat(history.getLast()).isInstanceOfSatisfying(HistoryEvent.WorkflowCompleted.class,
                                                                     c -> assertThat((Object) c.result()).isEqualTo(new OrderResult(OrderOutcome.SETTLED, 10)));
                assertThat(history).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(HistoryEvent.TimerCancelled.class, t -> assertThat((Object) t.timer()).isEqualTo(closeTimer)));
            } else {
                assertThat(history.getLast()).isInstanceOfSatisfying(HistoryEvent.WorkflowCompleted.class,
                                                                     c -> assertThat((Object) c.result()).isEqualTo(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
                assertThat(history).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(HistoryEvent.TimerFired.class, t -> assertThat((Object) t.timer()).isEqualTo(closeTimer)));
            }
        }
    }
}
