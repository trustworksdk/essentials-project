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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.examples.trading.OrderLifecycle;
import dk.trustworks.essentials.components.workflows.shadow.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static dk.trustworks.essentials.components.workflows.examples.trading.TradingMessages.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Phase 8 (C): {@code shadow(type, id)} from a live E2 order on PostgreSQL. The shadow reads the instance's history
 * and writes nothing: every table of the schema (the history's event table, the queue table, the leases, the heads
 * and the instances view) is the same after the shadow run as before it.
 */
class LiveShadowIT extends AbstractWorkflowIT {
    static final WorkflowName ORDER_LIFECYCLE = WorkflowName.of("OrderLifecycle");

    /** Version 2 of E2 that calls step 'reserve' 'hold', with no upgrade from version 1 */
    static final class RenamedReserve implements WorkflowDefinition<PlaceOrder, OrderLifecycle.State> {
        private final OrderLifecycle v1 = new OrderLifecycle();

        @Override
        public WorkflowType type() {
            return WorkflowType.of("OrderLifecycle", 2);
        }

        @Override
        public OrderLifecycle.State initialState(PlaceOrder input) {
            return v1.initialState(input);
        }

        @Override
        public OrderLifecycle.State evolve(OrderLifecycle.State state, Fact fact, Instant at) {
            return v1.evolve(state, fact, at);
        }

        @Override
        public List<Effect> decide(OrderLifecycle.State state, Fact fact, Instant at) {
            return v1.decide(state, fact, at).stream()
                     .map(e -> e instanceof Effect.ScheduleActivity s && s.step().is("reserve") ? new Effect.ScheduleActivity(StepId.of("hold"), s.request(), s.options()) : e)
                     .toList();
        }
    }

    private WorkflowId waitingOrder() {
        startWorkflows(TradingActivities.register(new WorkflowRegistry().register(new OrderLifecycle())));
        var id = WorkflowId.of("o-" + UUID.randomUUID());
        var now = Instant.now();
        workflows.start(OrderLifecycle.class, id, new PlaceOrder(id.toString(), "a-1", "NOVO-B", Side.BUY, 100, new BigDecimal("10.00"),
                                                                 now.plus(Duration.ofMinutes(30)), now.plus(Duration.ofDays(2))));
        await().atMost(Duration.ofSeconds(20)).until(() -> effects(id).contains("submit"));
        awaitStatus(ORDER_LIFECYCLE, id, WorkflowInstanceStatus.WAITING_TIMER);
        return id;
    }

    /** md5 of every row of every table in the schema, per table */
    private Map<String, String> database() {
        return jdbi.withHandle(h -> {
            var tables = h.createQuery("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name")
                          .mapTo(String.class).list();
            var rows = new TreeMap<String, String>();
            for (var table : tables) {
                rows.put(table, h.createQuery("SELECT count(*) || ':' || coalesce(md5(string_agg(t::text, ',' ORDER BY t::text)), '') FROM \"" + table + "\" t")
                                 .mapTo(String.class).one());
            }
            return rows;
        });
    }

    /** The database once the engine and the instances view have settled */
    private Map<String, String> settledDatabase() {
        var previous = new Map[]{database()};
        await().atMost(Duration.ofSeconds(20)).pollDelay(Duration.ofMillis(500)).pollInterval(Duration.ofMillis(500)).until(() -> {
            var now = database();
            var same = now.equals(previous[0]);
            previous[0] = now;
            return same;
        });
        @SuppressWarnings("unchecked") Map<String, String> settled = previous[0];
        return settled;
    }

    @Test
    void a_waiting_order_whose_exchange_never_fills_completes_in_shadow_and_the_real_instance_is_untouched() {
        var id = waitingOrder();
        var before = settledDatabase();
        assertThat(before).containsKeys(DurableWorkflowsSchemaContributor.ACTIVITY_LEASES_TABLE, DurableWorkflowsSchemaContributor.INSTANCES_TABLE,
                                        DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE, "durable_queues");
        assertThat(before.keySet()).anyMatch(t -> t.toLowerCase().contains("wf_orderlifecycle"));
        var historyBefore = history(ORDER_LIFECYCLE, id);

        var result = workflows.shadow(ORDER_LIFECYCLE, id)
                              .stub(ReleaseReservation.class, r -> new Done())
                              .run();

        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new OrderResult(OrderOutcome.EXPIRED_UNFILLED, 0)));
        assertThat(result.replayed()).isEqualTo(3); // started, reserve's result, submit's result
        assertThat(result.trace()).anyMatch(t -> t.fact() instanceof Fact.TimerFired f && f.timer().is("day-close"));
        assertThat(database()).isEqualTo(before);
        assertThat(history(ORDER_LIFECYCLE, id)).isEqualTo(historyBefore);
        assertThat(workflows.status(ORDER_LIFECYCLE, id).orElseThrow().status()).isEqualTo(WorkflowInstanceStatus.WAITING_TIMER);
        assertThat(effects(id)).containsExactly("reserve", "submit");
    }

    @Test
    void the_same_order_shadowed_against_a_version_that_renames_a_step_without_an_upgrade_diverges() {
        var id = waitingOrder();
        var before = settledDatabase();

        var result = workflows.shadow(new RenamedReserve(), id).lenient().run();

        assertThat(result.outcome()).isInstanceOfSatisfying(ShadowOutcome.Diverged.class,
                                                            d -> assertThat(d.reason()).contains("version 2").contains("'hold'"));
        // the version the instance runs replays without a divergence
        assertThat(workflows.shadow(OrderLifecycle.class, id).lenient().run().outcome()).isNotInstanceOf(ShadowOutcome.Diverged.class);
        assertThat(workflows.shadow(ORDER_LIFECYCLE, id, 1).lenient().run().outcome()).isNotInstanceOf(ShadowOutcome.Diverged.class);
        assertThatThrownBy(() -> workflows.shadow(ORDER_LIFECYCLE, id, 2)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("version 2");
        assertThat(database()).isEqualTo(before);
    }

    @Test
    void shadowing_an_instance_that_continued_as_new_uses_its_current_generation() {
        startWorkflows(ContinueAsNewIT.registry());
        var id = WorkflowId.of("poll-shadow");
        workflows.start(ContinueAsNewIT.PollFlow.class, id, new ContinueAsNewIT.Round(0, 1, true));
        awaitStatus(ContinueAsNewIT.NAME, id, WorkflowInstanceStatus.WAITING_SIGNAL);
        workflows.signal(ContinueAsNewIT.NAME, id, new ContinueAsNewIT.Go("test"));
        await().atMost(Duration.ofSeconds(20)).until(() -> workflows.status(ContinueAsNewIT.NAME, id)
                                                                     .map(s -> s.generation() == 1 && s.status() == WorkflowInstanceStatus.WAITING_SIGNAL)
                                                                     .orElse(false));
        var before = settledDatabase();

        var result = workflows.shadow(ContinueAsNewIT.NAME, id)
                              .stub(ContinueAsNewIT.Poll.class, ContinueAsNewIT.Poll::round)
                              .signal(Duration.ofSeconds(1), new ContinueAsNewIT.Go("shadow"))
                              .run();

        assertThat(result.trace().getFirst().fact()).isEqualTo(new Fact.Started(new ContinueAsNewIT.Round(1, 1, true)));
        assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed("polled 1"));
        assertThat(database()).isEqualTo(before);
    }

    @Test
    void a_terminated_order_is_shadowed_read_only_up_to_its_termination() {
        var id = waitingOrder();
        workflows.terminate(ORDER_LIFECYCLE, id, "operator");
        awaitStatus(ORDER_LIFECYCLE, id, WorkflowInstanceStatus.TERMINATED);
        var before = settledDatabase();

        var result = workflows.shadow(ORDER_LIFECYCLE, id).run();

        assertThat(result.outcome()).isInstanceOf(ShadowOutcome.Terminated.class);
        assertThat(result.replayed()).isEqualTo(result.trace().size());
        assertThat(database()).isEqualTo(before);
    }

    @Test
    void an_unknown_instance_is_refused() {
        startWorkflows(TradingActivities.register(new WorkflowRegistry().register(new OrderLifecycle())));

        assertThatThrownBy(() -> workflows.shadow(ORDER_LIFECYCLE, WorkflowId.of("no-such-order")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OrderLifecycle/no-such-order")
                .hasMessageContaining("does not exist");
    }
}
