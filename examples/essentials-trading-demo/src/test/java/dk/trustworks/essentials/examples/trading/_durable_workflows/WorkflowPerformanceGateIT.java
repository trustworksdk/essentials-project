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

import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.GateMeasurements.*;
import dk.trustworks.essentials.examples.trading._durable_workflows.baseline.BaselineOrderProcesses;
import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.E2OrderProcesses;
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

import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 11's performance gate (docs/archive/durable-workflows-implementation-plan.md), measured in the trading demo on
 * the {@code event-log,workflows} profiles: E2 against the hand-written baseline in the same run, with equal burst
 * counts, then timer lateness with {@code workflows.gate.waiting} (200 000) workflows waiting on T+2, and the
 * instances view's lag throughout. Opt-in ({@code -Dbenchmark.run=true}), skipped with {@code -Dloadtest.skip=true}.
 * Sizes: {@code -Dworkflows.gate.burst=5000 -Dworkflows.gate.rounds=2 -Dworkflows.gate.waiting=200000
 * -Dworkflows.gate.probes=2000}. The numbers are logged as {@code GATE ...} lines.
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
class WorkflowPerformanceGateIT {
    private static final Logger log = LoggerFactory.getLogger(WorkflowPerformanceGateIT.class);

    private static final int BURST   = Integer.getInteger("workflows.gate.burst", 5_000);
    private static final int ROUNDS  = Integer.getInteger("workflows.gate.rounds", 2);
    private static final int WAITING = Integer.getInteger("workflows.gate.waiting", 200_000);
    private static final int PROBES  = Integer.getInteger("workflows.gate.probes", 2_000);
    private static final int THREADS = 16;

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4")
            .withDatabaseName("trading-demo-workflows-gate-db")
            .withUsername("test")
            .withPassword("test")
            // Docker's default 64 MB /dev/shm is too small for parallel queries over 200 000 instances
            .withSharedMemorySize(1024L * 1024 * 1024)
            .withCommand("postgres", "-c", "max_connections=200", "-c", "shared_buffers=512MB");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", postgres::getDriverClassName);
    }

    @Autowired
    private GateMeasurements measurements;
    @Autowired
    private DurableQueues    queues;
    @Autowired
    private JdbcTemplate     jdbc;

    @Test
    void e2_meets_the_performance_gate() {
        measurements.installViewLagProbe();
        // Warm-up, discarded: JIT, pools, first-touch of every table
        measurements.burst(StepJournal.Mode.E2, "warm", 500, THREADS, Duration.ofMinutes(10));
        measurements.burst(StepJournal.Mode.BASELINE, "warm", 500, THREADS, Duration.ofMinutes(10));
        measurements.resetViewLag();

        var results = new EnumMap<StepJournal.Mode, List<BurstResult>>(StepJournal.Mode.class);
        for (var round = 0; round < ROUNDS; round++) {
            // Alternate who goes first, so neither side always runs on the other's leftovers
            var order = round % 2 == 0 ? List.of(StepJournal.Mode.E2, StepJournal.Mode.BASELINE) : List.of(StepJournal.Mode.BASELINE, StepJournal.Mode.E2);
            for (var mode : order) {
                results.computeIfAbsent(mode, m -> new ArrayList<>()).add(measurements.burst(mode, "r" + round, BURST, THREADS, Duration.ofMinutes(30)));
            }
        }
        var burstViewLag = measurements.viewLag();
        var e2       = results.get(StepJournal.Mode.E2);
        var baseline = results.get(StepJournal.Mode.BASELINE);
        var e2Rate       = rate(e2);
        var baselineRate = rate(baseline);
        var e2P50 = avg(e2, true);
        var e2P99 = avg(e2, false);
        var baseP50 = avg(baseline, true);
        var baseP99 = avg(baseline, false);
        log.info("GATE bursts of {} x {} rounds: E2 {}", BURST, ROUNDS, e2);
        log.info("GATE bursts of {} x {} rounds: baseline {}", BURST, ROUNDS, baseline);
        log.info("GATE throughput: E2 {} transitions/s, baseline {} steps/s, ratio {}", e2Rate, baselineRate, e2Rate / baselineRate);
        log.info("GATE step-to-step: E2 p50 {} ms p99 {} ms, baseline p50 {} ms p99 {} ms, ratios {} / {}", e2P50, e2P99, baseP50, baseP99,
                 e2P50 / baseP50, e2P99 / baseP99);
        log.info("GATE instances view lag during the bursts: {}", burstViewLag);

        measurements.resetViewLag();
        var lateness = measurements.timerLateness("t", WAITING, THREADS, PROBES, 50, Duration.ofHours(2), Duration.ofSeconds(5), Duration.ofMinutes(90));
        var latenessViewLag = measurements.viewLag();
        log.info("GATE timer lateness with {} waiting on T+2: {}", WAITING, lateness);
        log.info("GATE instances view lag while the population built and the probes ran: {}", latenessViewLag);

        var e2Dead       = queues.getTotalDeadLetterMessagesQueuedFor(EventLogDurableWorkflows.queueName(E2OrderProcesses.NAME));
        var baselineDead = queues.getTotalDeadLetterMessagesQueuedFor(BaselineOrderProcesses.QUEUE_NAME);
        var failed       = jdbc.queryForObject("SELECT count(*) FROM wf_instances WHERE status = 'FAILED'", Long.class);
        log.info("GATE dead letters: E2 {}, baseline {}; failed instances {}", e2Dead, baselineDead, failed);

        assertThat(e2Dead).isZero();
        assertThat(baselineDead).isZero();
        assertThat(failed).isZero();
        assertThat(e2Rate / baselineRate).as("throughput ratio").isGreaterThanOrEqualTo(0.5);
        assertThat(e2P50 / baseP50).as("p50 ratio").isLessThanOrEqualTo(2.0);
        assertThat(e2P99 / baseP99).as("p99 ratio (equal burst counts)").isLessThanOrEqualTo(3.0);
        assertThat(lateness.lateness().p99Ms()).as("timer lateness p99 ms").isLessThanOrEqualTo(1000);
        assertThat(Math.max(burstViewLag.p99Ms(), latenessViewLag.p99Ms())).as("instances view lag p99 ms").isLessThanOrEqualTo(2000);
    }

    private static double rate(List<BurstResult> results) {
        var orders = results.stream().mapToLong(BurstResult::orders).sum();
        var ms     = results.stream().mapToLong(BurstResult::wallMs).sum();
        return GateMeasurements.STEPS_PER_ORDER * orders * 1000.0 / ms;
    }

    private static double avg(List<BurstResult> results, boolean p50) {
        return results.stream().mapToDouble(r -> p50 ? r.stepToStep().p50Ms() : r.stepToStep().p99Ms()).average().orElseThrow();
    }
}
