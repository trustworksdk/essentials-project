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

import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Phase 11 measurement only (temporary, uncommitted): step latency split, statements per step, view capacity, hole-chase plan. */
@EnabledIfSystemProperty(named = "benchmark.run", matches = "true")
@Testcontainers
@SpringBootTest(properties = {"trading-demo.queue-load.enabled=false", "trading-demo.workflows.mode=OFF", "spring.datasource.hikari.maximum-pool-size=60"})
@ActiveProfiles({"event-log", "workflows"})
@DirtiesContext
class WorkflowStepLatencyProfileIT {
    private static final Logger log = LoggerFactory.getLogger(WorkflowStepLatencyProfileIT.class);

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("trading-demo-workflows-measure-db").withUsername("test").withPassword("test")
            .withSharedMemorySize(1024L * 1024 * 1024)
            .withCommand("postgres", "-c", "max_connections=200", "-c", "shared_buffers=512MB",
                         "-c", "shared_preload_libraries=pg_stat_statements", "-c", "pg_stat_statements.track=all");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
    }

    @Autowired GateMeasurements         measurements;
    @Autowired GateModes                modes;
    @Autowired JdbcTemplate             jdbc;
    @Autowired DataSource               dataSource;
    @Autowired EventLogDurableWorkflows workflows;

    @Test
    void measure() throws Exception {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        measurements.installViewLagProbe();
        measurements.burst(StepJournal.Mode.E2, "warm", 500, 16, Duration.ofMinutes(10));
        measurements.burst(StepJournal.Mode.BASELINE, "warm", 500, 16, Duration.ofMinutes(10));
        for (var round = 0; round < 2; round++) {
            for (var mode : round == 0 ? List.of(StepJournal.Mode.E2, StepJournal.Mode.BASELINE) : List.of(StepJournal.Mode.BASELINE, StepJournal.Mode.E2)) {
                jdbc.execute("SELECT pg_stat_statements_reset()");
                var r = measurements.burst(mode, "m" + round, 5_000, 16, Duration.ofMinutes(30));
                log.info("MEASURE burst {} {}: {}", round, mode, r);
                statements("burst " + round + " " + mode, 6 * 5_000);
                if (mode == StepJournal.Mode.E2) hopSplit(GateMeasurements.prefix("m" + round, mode));
            }
        }
        holeChasePlan();
        // Idle 25k population, then rebuild the instances view: pure capacity
        var prefix = GateMeasurements.prefix("cap", StepJournal.Mode.E2) + "W-";
        var e2 = modes.side(StepJournal.Mode.E2);
        var pool = Executors.newFixedThreadPool(16);
        var futures = new ArrayList<Future<?>>();
        for (var i = 0; i < 25_000; i++) {
            var n = i;
            futures.add(pool.submit(() -> e2.start(GateModes.order(prefix + n, "ACC-GATE-" + (n % 1000), "ACME", Side.BUY, 10,
                                                                   new BigDecimal("100.00"), Duration.ofHours(5), Duration.ofHours(2)))));
        }
        for (var f : futures) f.get();
        pool.shutdown();
        while (count("SELECT count(*) FROM " + StepJournal.TABLE + " WHERE mode = 'E2' AND step = 'submit' AND order_id LIKE ?", prefix + "%") < 25_000) Thread.sleep(200);
        Thread.sleep(5_000);
        var view = workflows.instancesView().orElseThrow();
        var events = count("SELECT count(*) FROM el_wf_orderlifecycle_events");
        var streams = count("SELECT count(DISTINCT aggregate_id) FROM el_wf_orderlifecycle_events");
        jdbc.execute("SELECT pg_stat_statements_reset()");
        measurements.resetViewLag();
        var began = System.nanoTime();
        view.rebuild();
        long rows;
        while ((rows = count("SELECT count(*) FROM wf_instances")) < streams) Thread.sleep(100);
        var ms = Duration.ofNanos(System.nanoTime() - began).toMillis();
        var written = count("SELECT count(*) FROM wfgate_view_lag");
        log.info("MEASURE view rebuild: {} events, {} streams, {} rows present, {} row writes in {} ms: {} row writes/s, {} events/s",
                 events, streams, rows, written, ms, written * 1000.0 / ms, events * 1000.0 / ms);
        statements("view rebuild", written);
    }

    private void hopSplit(String prefix) {
        // wait = from the reserve journal row to the submit transition's tx.at (first history event after it);
        // service = from that tx.at to the submit journal row (load, decide, activity start)
        var sql = "WITH h AS (SELECT r.order_id, r.at AS reserve_at, s.at AS submit_at," +
                  " (SELECT min(e.timestamp) FROM el_wf_orderlifecycle_events e WHERE e.aggregate_id = r.order_id AND e.timestamp > r.at) AS next_tx" +
                  " FROM " + StepJournal.TABLE + " r JOIN " + StepJournal.TABLE + " s ON s.order_id = r.order_id AND s.mode = r.mode AND s.step = 'submit'" +
                  " WHERE r.mode = 'E2' AND r.step = 'reserve' AND r.order_id LIKE ?)" +
                  " SELECT percentile_cont(ARRAY[0.5,0.99]) WITHIN GROUP (ORDER BY extract(epoch FROM next_tx - reserve_at)*1000) AS wait," +
                  " percentile_cont(ARRAY[0.5,0.99]) WITHIN GROUP (ORDER BY extract(epoch FROM submit_at - next_tx)*1000) AS service," +
                  " percentile_cont(ARRAY[0.5,0.99]) WITHIN GROUP (ORDER BY extract(epoch FROM submit_at - reserve_at)*1000) AS hop," +
                  " count(*) AS n, count(next_tx) AS with_tx FROM h";
        jdbc.query(sql, rs -> {
            log.info("MEASURE E2 hop reserve->submit (ms p50,p99): wait-to-tx.at {} service {} total {} (n {}, with tx {})",
                     rs.getString("wait"), rs.getString("service"), rs.getString("hop"), rs.getLong("n"), rs.getLong("with_tx"));
        }, prefix + "%");
    }

    private void statements(String label, long steps) {
        jdbc.queryForList("SELECT calls, round(total_exec_time::numeric, 1) AS total_ms, round(mean_exec_time::numeric, 4) AS mean_ms, rows, shared_blks_hit, query" +
                          " FROM pg_stat_statements WHERE query NOT ILIKE '%pg_stat%' ORDER BY total_exec_time DESC LIMIT 18")
            .forEach(row -> log.info("MEASURE stmt [{}] calls/step {} calls {} total {} ms mean {} ms rows {} hit {} :: {}", label,
                                     String.format("%.2f", ((Number) row.get("calls")).doubleValue() / steps), row.get("calls"), row.get("total_ms"),
                                     row.get("mean_ms"), row.get("rows"), row.get("shared_blks_hit"),
                                     String.valueOf(row.get("query")).replaceAll("\\s+", " ").substring(0, Math.min(220, String.valueOf(row.get("query")).replaceAll("\\s+", " ").length()))));
        jdbc.query("SELECT sum(calls), round(sum(total_exec_time)::numeric, 0) FROM pg_stat_statements WHERE query NOT ILIKE '%pg_stat%'",
                   rs -> { log.info("MEASURE stmt [{}] all: calls {} ({} per step) total {} ms", label, rs.getLong(1), String.format("%.2f", rs.getLong(1) / (double) steps), rs.getLong(2)); });
    }

    private void holeChasePlan() {
        try (var c = dataSource.getConnection(); var st = c.createStatement()) {
            var rs = st.executeQuery("SELECT u.queue_id, u.shard, array_agg(u.seq ORDER BY u.seq) FILTER (WHERE true) FROM (SELECT queue_id, shard, seq FROM shard_queue_unordered" +
                                     " WHERE visible_at > now() ORDER BY seq DESC LIMIT 8) u GROUP BY u.queue_id, u.shard LIMIT 1");
            if (!rs.next()) { log.info("MEASURE hole chase: no delayed rows"); return; }
            var q = rs.getShort(1); var shard = rs.getInt(2); var seqs = rs.getArray(3).toString();
            for (var analyzeSql : List.of("EXPLAIN (ANALYZE, BUFFERS) SELECT seq, payload, payload_type FROM shard_queue_unordered WHERE queue_id = " + q + " AND shard = " + shard +
                                          " AND seq = ANY('" + seqs + "'::bigint[]) AND visible_at <= now() AND (lease_until IS NULL OR lease_until <= now())",
                                          "EXPLAIN (ANALYZE, BUFFERS) SELECT seq FROM shard_queue_unordered WHERE queue_id = " + q + " AND shard = " + shard +
                                          " AND seq = ANY('" + seqs + "'::bigint[])")) {
                var plan = new StringBuilder();
                try (var p = st.executeQuery(analyzeSql)) { while (p.next()) plan.append(p.getString(1)).append(" | "); }
                log.info("MEASURE hole chase plan :: {} => {}", analyzeSql, plan);
            }
            jdbc.query("SELECT relname, n_live_tup, n_dead_tup FROM pg_stat_user_tables WHERE relname = 'shard_queue_unordered'",
                       r -> { log.info("MEASURE shard_queue_unordered live {} dead {}", r.getLong(2), r.getLong(3)); });
        } catch (Exception e) {
            log.warn("MEASURE hole chase plan failed", e);
        }
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
