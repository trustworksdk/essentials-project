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

import com.zaxxer.hikari.HikariDataSource;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.*;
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
import java.util.concurrent.atomic.*;

/**
 * Phase 11's volume profile: why E2 slows down as waiting workflows accumulate. Builds the population of workflows
 * waiting on T+2 in stages ({@code -Dworkflows.profile.stages=25000,25000,50000}, cumulative 25k/50k/100k) and, per
 * stage, logs ({@code PROFILE} lines): the rate, the top statements of {@code pg_stat_statements} with their generic
 * plans, sampled wait events, connection-pool waits, the largest relations, the wf queue's ready and delayed messages
 * and the instances view's lag. Then timer lateness with that population waiting. Opt-in ({@code -Dbenchmark.run=true}).
 */
@EnabledIfSystemProperty(named = "benchmark.run", matches = "true")
@DisabledIfSystemProperty(named = "loadtest.skip", matches = "true")
@Testcontainers
@SpringBootTest(properties = {
        "trading-demo.queue-load.enabled=false",
        "trading-demo.workflows.mode=OFF",
        "spring.datasource.hikari.maximum-pool-size=60"
})
@ActiveProfiles({"event-log", "workflows"})
@DirtiesContext // close while this class's container is still up; a cached context outlives it and stalls the next context switch
class WorkflowVolumeProfileIT {
    private static final Logger log = LoggerFactory.getLogger(WorkflowVolumeProfileIT.class);

    private static final String QUEUE = "wf:OrderLifecycle";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("trading-demo-workflows-profile-db")
            .withUsername("test")
            .withPassword("test")
            .withSharedMemorySize(1024L * 1024 * 1024)
            .withCommand("postgres", "-c", "max_connections=200", "-c", "shared_buffers=512MB",
                         "-c", "shared_preload_libraries=pg_stat_statements", "-c", "pg_stat_statements.track=all",
                         "-c", "track_io_timing=on");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
    }

    @Autowired
    private GateModes        modes;
    @Autowired
    private GateMeasurements measurements;
    @Autowired
    private JdbcTemplate     jdbc;
    @Autowired
    private DataSource       dataSource;
    @Autowired
    private dk.trustworks.essentials.components.boot.autoconfigure.queue.shardowned.ShardOwnedQueueFactory queues;

    @Test
    void profile_the_population_build() throws Exception {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        measurements.installViewLagProbe();
        var hikari = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        var stages = Arrays.stream(System.getProperty("workflows.profile.stages", "25000,25000,50000").split(",")).mapToInt(Integer::parseInt).toArray();
        var e2     = modes.side(StepJournal.Mode.E2);
        var total  = 0;
        for (var stage = 0; stage < stages.length; stage++) {
            final var st = stage;
            var from = total;
            var size = stages[stage];
            total += size;
            jdbc.execute("SELECT pg_stat_statements_reset()");
            measurements.resetViewLag();
            var waits    = new ConcurrentHashMap<String, LongAdder>();
            var awaiting = new LongAdder();
            var active   = new LongAdder();
            var samples  = new AtomicLong();
            var running  = new AtomicBoolean(true);
            var sampler = Thread.ofPlatform().daemon().start(() -> {
                while (running.get()) {
                    try {
                        jdbc.query("SELECT coalesce(wait_event_type, 'CPU') || ':' || coalesce(wait_event, '-') FROM pg_stat_activity" +
                                   " WHERE state = 'active' AND pid <> pg_backend_pid() AND backend_type = 'client backend'",
                                   rs -> { waits.computeIfAbsent(rs.getString(1), k -> new LongAdder()).increment(); });
                        awaiting.add(hikari.getThreadsAwaitingConnection());
                        active.add(hikari.getActiveConnections());
                        samples.incrementAndGet();
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        log.warn("sampler: {}", e.toString());
                    }
                }
            });
            var prefix = GateMeasurements.prefix("v", StepJournal.Mode.E2) + "W-";
            var began  = System.nanoTime();
            var pool   = Executors.newFixedThreadPool(16);
            var futures = new ArrayList<Future<?>>();
            for (var i = from; i < total; i++) {
                var n = i;
                futures.add(pool.submit(() -> e2.start(GateModes.order(prefix + n, "ACC-GATE-" + (n % 1000), "ACME", Side.BUY, 10,
                                                                       new BigDecimal("100.00"), Duration.ofHours(5), Duration.ofHours(2)))));
            }
            for (var f : futures) f.get();
            pool.shutdown();
            var startedMs = Duration.ofNanos(System.nanoTime() - began).toMillis();
            // Done when every submit ran and no message of the engine's queue is ready (the fill signals are transitions too)
            while (count("SELECT count(*) FROM " + StepJournal.TABLE + " WHERE mode = 'E2' AND step = 'submit' AND order_id LIKE ?", prefix + "%") < total
                   || readyMessages() > 0) {
                Thread.sleep(200);
            }
            var stageMs = Duration.ofNanos(System.nanoTime() - began).toMillis();
            running.set(false);
            sampler.interrupt();
            sampler.join();
            var n = Math.max(1, samples.get());
            log.info("PROFILE stage {} -> {} waiting: {} orders in {} ms (starts returned after {} ms): {} orders/s, {} transitions/s (start, reserve, submit, fill)",
                     stage, total, size, stageMs, startedMs, size * 1000.0 / stageMs, 4 * size * 1000.0 / stageMs);
            log.info("PROFILE stage {} pool: awaiting connection avg {}, active avg {} (of 60), {} samples", stage, awaiting.sum() / (double) n, active.sum() / (double) n, n);
            var histogram = new TreeMap<Long, List<String>>(Comparator.reverseOrder());
            waits.forEach((k, v) -> histogram.computeIfAbsent(v.sum(), x -> new ArrayList<>()).add(k));
            log.info("PROFILE stage {} wait events (active backends per sample, avg): {}", stage,
                     histogram.entrySet().stream().limit(12).map(e -> e.getValue() + "=" + String.format("%.2f", e.getKey() / (double) n)).toList());
            log.info("PROFILE stage {} wf queue: ready {}, delayed {}; view lag {}", stage, readyMessages(),
                     count("SELECT count(*) FROM shard_queue_unordered u JOIN shard_queue_registry r USING (queue_id) WHERE r.queue_name = ? AND u.visible_at > now()", QUEUE),
                     measurements.viewLag());
            try {
            jdbc.query("SELECT c.relname, pg_size_pretty(pg_total_relation_size(c.oid)), coalesce(s.n_live_tup, 0), coalesce(s.n_dead_tup, 0)" +
                       " FROM pg_class c LEFT JOIN pg_stat_user_tables s ON s.relid = c.oid WHERE c.relkind = 'r' AND c.relnamespace = 'public'::regnamespace" +
                       " ORDER BY pg_total_relation_size(c.oid) DESC LIMIT 12",
                       rs -> { log.info("PROFILE stage {} table {} {} live {} dead {}", st, rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)); });
            } catch (RuntimeException e) {
                log.warn("PROFILE stage {} table sizes failed: {}", stage, e.toString());
            }
            var top = jdbc.queryForList("SELECT queryid, calls, round(total_exec_time::numeric, 0) AS total_ms, round(mean_exec_time::numeric, 3) AS mean_ms," +
                                        " rows, shared_blks_hit, shared_blks_read, query FROM pg_stat_statements" +
                                        " WHERE query NOT ILIKE '%pg_stat%' ORDER BY total_exec_time DESC LIMIT 15");
            for (var row : top) {
                log.info("PROFILE stage {} stmt calls {} total {} ms mean {} ms rows {} hit {} read {} :: {}", stage, row.get("calls"), row.get("total_ms"),
                         row.get("mean_ms"), row.get("rows"), row.get("shared_blks_hit"), row.get("shared_blks_read"),
                         String.valueOf(row.get("query")).replaceAll("\\s+", " "));
            }
            for (var row : top.subList(0, Math.min(6, top.size()))) {
                var query = String.valueOf(row.get("query"));
                if (!query.trim().toUpperCase().startsWith("SELECT") && !query.trim().toUpperCase().startsWith("UPDATE")
                    && !query.trim().toUpperCase().startsWith("DELETE") && !query.trim().toUpperCase().startsWith("WITH")) continue;
                try {
                    var plan = String.join(" | ", jdbc.queryForList("EXPLAIN (GENERIC_PLAN) " + query, String.class));
                    log.info("PROFILE stage {} plan of {} :: {}", stage, row.get("queryid"), plan);
                } catch (RuntimeException e) {
                    log.info("PROFILE stage {} no plan for {}: {}", stage, row.get("queryid"), e.getMessage());
                }
            }
        }
        measurements.resetViewLag();
        // Cause 2 check: a probe delivered by the head sweep instead of the hole chase or the next-visible wake was
        // waiting for a backed-off sweep. Compare the sweep recoveries during the probes with the late probes.
        var engineQueue = queues.queue(QUEUE);
        var before      = engineQueue.statistics();
        var lateness = measurements.timerLateness("vp", 0, 16, 1000, 50, Duration.ofHours(2), Duration.ofSeconds(5), Duration.ofMinutes(30));
        log.info("PROFILE timer lateness with {} waiting: {}; view lag meanwhile {}", total, lateness, measurements.viewLag());
        var after = engineQueue.statistics();
        log.info("PROFILE during the probes: delivered {}, sweep recoveries {}, retries dispatched {}",
                 after.delivered() - before.delivered(), after.sweepRecoveries() - before.sweepRecoveries(),
                 after.retriesDispatched() - before.retriesDispatched());
    }

    private long readyMessages() {
        return count("SELECT count(*) FROM shard_queue_unordered u JOIN shard_queue_registry r USING (queue_id) WHERE r.queue_name = ? AND u.visible_at <= now()", QUEUE);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
