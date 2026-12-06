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

package dk.trustworks.essentials.examples.perflab;

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues;
import dk.trustworks.essentials.examples.perflab.harness.*;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.postgres.PostgresPlugin;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 5 of {@code docs/archive/classic-queue-improvements.md}: does the classic engine's shared queue table bloat under
 * sustained load with PostgreSQL's default autovacuum settings, and do per-table settings
 * ({@code autovacuum_vacuum_scale_factor = 0} plus a fixed {@code autovacuum_vacuum_threshold}) change that?
 * <p>
 * Each arm runs on a fresh table, back to back, and goes through three phases:
 * <ol>
 *     <li><b>steady</b> - a fixed offered rate ({@code -Dsoak.rate}, default 600/s) well inside consumer capacity,
 *         for {@code -Dsoak.minutes} (default 10);</li>
 *     <li><b>backlog</b> - the handler is slowed so consumer capacity is half the offered rate, for
 *         {@code -Dsoak.backlog-seconds} (default 60), so a backlog builds; this is where dead tuples sit in front of
 *         the claim's index scan;</li>
 *     <li><b>drain</b> - the handler is fast again and the backlog drains while producers keep going, until the
 *         backlog is gone or {@code -Dsoak.drain-max-seconds} (default 180) passes.</li>
 * </ol>
 * Every 5 seconds it samples {@code pg_stat_user_tables} (live/dead tuples, autovacuum count), table and index sizes,
 * enqueue-to-handler latency for the window, and the cost of the claim's row selection (an
 * {@code EXPLAIN (ANALYZE, BUFFERS)} of the unordered claim's inner SELECT without {@code FOR UPDATE}, so it locks
 * nothing): buffers touched and execution time. {@code pg_stat_statements} is not available in the lab image.
 * <p>
 * Arms ({@code -Dsoak.arms}, comma separated, default {@code defaults,tuned}): {@code defaults} (no per-table
 * settings), {@code tuned} (scale factor 0, threshold {@code -Dsoak.vacuum-threshold}, default 1000) and
 * {@code tuned-nodelay} (tuned plus {@code autovacuum_vacuum_cost_delay = 0}) and {@code naptime5s} (no per-table
 * settings, server-wide {@code autovacuum_naptime = 5s} through {@code ALTER SYSTEM}, reset afterwards - a reference
 * for the lever a per-table setting cannot reach: the naptime bounds how often autovacuum even looks at the table).
 * <p>
 * The per-message and size figures are the evidence; latency and throughput are affected by whatever else runs on
 * the Docker host.
 */
@Testcontainers(disabledWithoutDocker = true)
@EnabledIfSystemProperty(named = "benchmark.run", matches = "true")
class ClassicQueueSoakIT {
    private static final Logger log = LoggerFactory.getLogger(ClassicQueueSoakIT.class);

    private static final double     RATE_PER_SECOND   = Double.parseDouble(System.getProperty("soak.rate", "600"));
    private static final int        STEADY_MINUTES    = Integer.parseInt(System.getProperty("soak.minutes", "10"));
    private static final int        BACKLOG_SECONDS   = Integer.parseInt(System.getProperty("soak.backlog-seconds", "60"));
    private static final int        DRAIN_MAX_SECONDS = Integer.parseInt(System.getProperty("soak.drain-max-seconds", "180"));
    private static final int        VACUUM_THRESHOLD  = Integer.parseInt(System.getProperty("soak.vacuum-threshold", "1000"));
    private static final List<String> ARMS            = Arrays.stream(System.getProperty("soak.arms", "defaults,tuned").split(","))
                                                              .map(String::trim).filter(s -> !s.isEmpty()).toList();
    private static final int        PAYLOAD_BYTES     = 200;
    private static final int        PARALLEL_CONSUMERS = 20;
    private static final int        PRODUCER_THREADS  = 4;
    private static final Duration   SAMPLE_INTERVAL   = Duration.ofSeconds(5);
    private static final String     TABLE_PREFIX      = "perflab_classic_soak_";
    private static final QueueName  QUEUE_NAME        = QueueName.of("soak");
    private static final JsonMapper JSON              = JsonMapper.builder().build();

    @Container
    static PostgreSQLContainer postgres = LabPostgres.create();

    private HikariDataSource dataSource;

    @BeforeEach
    void setUp() {
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(60);
        dataSource = new HikariDataSource(config);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void classic_queue_table_under_sustained_load_per_autovacuum_arm() throws Exception {
        var settings = autovacuumSettings();
        log.info("Autovacuum server settings: {}", settings);
        var results = new LinkedHashMap<String, Object>();
        var summaries = new LinkedHashMap<String, ArmSummary>();
        for (var arm : ARMS) {
            var samples = runArm(arm);
            var summary = summarize(arm, samples);
            summaries.put(arm, summary);
            results.put(arm, Map.of("summary", summary, "samples", samples));
            report(arm, samples, summary);
            RunResult.writeAll("target/perf-lab-baseline/classic-queue-soak.json", output(settings, results));
        }
        for (var summary : summaries.values()) {
            log.info("SUMMARY {}", summary);
        }
        assertThat(summaries).hasSize(ARMS.size());
    }

    private static Map<String, Object> output(Map<String, String> settings, Map<String, Object> results) {
        var out = new LinkedHashMap<String, Object>();
        out.put("ratePerSecond", RATE_PER_SECOND);
        out.put("steadyMinutes", STEADY_MINUTES);
        out.put("backlogSeconds", BACKLOG_SECONDS);
        out.put("vacuumThreshold", VACUUM_THRESHOLD);
        out.put("parallelConsumers", PARALLEL_CONSUMERS);
        out.put("payloadBytes", PAYLOAD_BYTES);
        out.put("serverAutovacuumSettings", settings);
        out.put("arms", results);
        return out;
    }

    /**
     * One 5-second sample.
     */
    record Sample(String phase,
                  long elapsedMs,
                  long enqueuedInWindow,
                  long handledInWindow,
                  long backlog,
                  long p50Micros,
                  long p99Micros,
                  long liveTuples,
                  long deadTuples,
                  long tableBytes,
                  long totalBytes,
                  long indexBytes,
                  long autovacuumCount,
                  String lastAutovacuum,
                  long claimScanBuffers,
                  double claimScanMillis) {
    }

    record PhaseSummary(long durationMs, long handled, double msgsPerSecond, long p50Micros, long p99Micros, long p999Micros,
                        long maxDeadTuples, long avgDeadTuples, long maxClaimScanBuffers, double avgClaimScanBuffers,
                        double avgClaimScanMillis) {
    }

    record ArmSummary(String arm,
                      long maxDeadTuples,
                      long avgDeadTuples,
                      long totalBytesStart,
                      long totalBytesEndSteady,
                      long totalBytesEnd,
                      long maxTotalBytes,
                      long indexBytesStart,
                      long indexBytesEnd,
                      long autovacuumRuns,
                      Map<String, PhaseSummary> phases) {
    }

    private List<Sample> runArm(String arm) throws Exception {
        var table = TABLE_PREFIX + arm.replace('-', '_');
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + table);
        }
        var jdbi = Jdbi.create(dataSource).installPlugin(new PostgresPlugin());
        var durableQueues = PostgresqlDurableQueues.builder()
                                                   .setUnitOfWorkFactory(new JdbiUnitOfWorkFactory(jdbi))
                                                   .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                                   .setSharedQueueTableName(table)
                                                   .setUseCentralizedMessageFetcher(true)
                                                   .setCentralizedMessageFetcherPollingInterval(Duration.ofMillis(20))
                                                   .build();
        durableQueues.start();
        applyArmSettings(arm, table);

        var handled = new AtomicLong();
        var enqueued = new AtomicLong();
        var handlerSleepMicros = new AtomicLong();
        var windowRecorder = new AtomicReference<>(new LatencyRecorder("window"));
        var phaseRecorder = new AtomicReference<>(new LatencyRecorder("phase"));
        var samples = Collections.synchronizedList(new ArrayList<Sample>());
        var phase = new AtomicReference<>("steady");
        DurableQueueConsumer consumer = null;
        var producers = Executors.newFixedThreadPool(PRODUCER_THREADS);
        var sampler = Executors.newSingleThreadScheduledExecutor();
        var stopProducing = new AtomicBoolean();
        try {
            consumer = durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                                      .setQueueName(QUEUE_NAME)
                                                                      .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3))
                                                                      .setParallelConsumers(PARALLEL_CONSUMERS)
                                                                      .setQueueMessageHandler(message -> {
                                                                          var sleep = handlerSleepMicros.get();
                                                                          if (sleep > 0) {
                                                                              try {
                                                                                  TimeUnit.MICROSECONDS.sleep(sleep);
                                                                              } catch (InterruptedException e) {
                                                                                  Thread.currentThread().interrupt();
                                                                              }
                                                                          }
                                                                          if (message.getPayload() instanceof SoakPayload body) {
                                                                              var now = System.nanoTime();
                                                                              windowRecorder.get().record(body.intendedAtNanos(), body.intendedAtNanos(), now);
                                                                              phaseRecorder.get().record(body.intendedAtNanos(), body.intendedAtNanos(), now);
                                                                          }
                                                                          handled.incrementAndGet();
                                                                      })
                                                                      .build());

            // Fixed schedule shared by all producer threads: operation n is intended at start + n * interval
            var intervalNanos = (long) (1_000_000_000.0d / RATE_PER_SECOND);
            var scheduleStart = System.nanoTime();
            var nextOperation = new AtomicLong();
            for (int i = 0; i < PRODUCER_THREADS; i++) {
                producers.submit(() -> {
                    while (!stopProducing.get()) {
                        var intended = scheduleStart + nextOperation.getAndIncrement() * intervalNanos;
                        var wait = intended - System.nanoTime();
                        if (wait > 0) {
                            try {
                                TimeUnit.NANOSECONDS.sleep(wait);
                            } catch (InterruptedException e) {
                                return;
                            }
                        }
                        if (stopProducing.get()) {
                            return;
                        }
                        try {
                            durableQueues.queueMessage(QUEUE_NAME, Message.of(new SoakPayload(intended, "x".repeat(PAYLOAD_BYTES))));
                            enqueued.incrementAndGet();
                        } catch (RuntimeException e) {
                            log.warn("Enqueue failed", e);
                        }
                    }
                });
            }

            var lastEnqueued = new AtomicLong();
            var lastHandled = new AtomicLong();
            sampler.scheduleAtFixedRate(() -> {
                try {
                    var e = enqueued.get();
                    var h = handled.get();
                    var summary = windowRecorder.getAndSet(new LatencyRecorder("window")).responseTimeSummary();
                    var stats = tableStats(table);
                    var probe = claimProbe(table);
                    samples.add(new Sample(phase.get(),
                                           (System.nanoTime() - scheduleStart) / 1_000_000L,
                                           e - lastEnqueued.getAndSet(e),
                                           h - lastHandled.getAndSet(h),
                                           e - h,
                                           summary.p50Micros(), summary.p99Micros(),
                                           (long) stats[0], (long) stats[1], (long) stats[2], (long) stats[3], (long) stats[4], (long) stats[5],
                                           (String) stats[6],
                                           (long) probe[0], (double) probe[1]));
                } catch (Throwable t) {
                    log.warn("Sampling failed", t);
                }
            }, SAMPLE_INTERVAL.toMillis(), SAMPLE_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);

            var phaseSummaries = new LinkedHashMap<String, LatencyRecorder.Summary>();
            log.info("[{}] steady phase: {} msgs/s for {} min", arm, RATE_PER_SECOND, STEADY_MINUTES);
            Thread.sleep(Duration.ofMinutes(STEADY_MINUTES).toMillis());

            // Consumer capacity = PARALLEL_CONSUMERS / sleep = rate / 2
            var sleepMicros = (long) (PARALLEL_CONSUMERS * 1_000_000.0d / (RATE_PER_SECOND / 2.0d));
            phaseSummaries.put("steady", phaseRecorder.getAndSet(new LatencyRecorder("phase")).responseTimeSummary());
            phase.set("backlog");
            handlerSleepMicros.set(sleepMicros);
            log.info("[{}] backlog phase: handler sleeps {} us for {} s", arm, sleepMicros, BACKLOG_SECONDS);
            Thread.sleep(Duration.ofSeconds(BACKLOG_SECONDS).toMillis());

            phaseSummaries.put("backlog", phaseRecorder.getAndSet(new LatencyRecorder("phase")).responseTimeSummary());
            phase.set("drain");
            handlerSleepMicros.set(0);
            log.info("[{}] drain phase, backlog {}", arm, enqueued.get() - handled.get());
            var drainDeadline = System.nanoTime() + Duration.ofSeconds(DRAIN_MAX_SECONDS).toNanos();
            var drainedFor = 0;
            while (System.nanoTime() < drainDeadline) {
                Thread.sleep(1_000);
                if (enqueued.get() - handled.get() < RATE_PER_SECOND / 2) {
                    // Keep going a little after the backlog is gone so the drain phase captures recovery
                    if (++drainedFor >= 30) {
                        break;
                    }
                }
            }
            phaseSummaries.put("drain", phaseRecorder.getAndSet(new LatencyRecorder("phase")).responseTimeSummary());
            stopProducing.set(true);
            sampler.shutdown();
            sampler.awaitTermination(30, TimeUnit.SECONDS);
            producers.shutdown();
            producers.awaitTermination(30, TimeUnit.SECONDS);

            synchronized (samples) {
                var copy = new ArrayList<>(samples);
                latencyByPhase.put(arm, phaseSummaries);
                return copy;
            }
        } finally {
            stopProducing.set(true);
            sampler.shutdownNow();
            producers.shutdownNow();
            if (consumer != null) {
                consumer.stop();
            }
            durableQueues.stop();
            Thread.sleep(2_000);
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + table);
                if (arm.equals("naptime5s")) {
                    statement.execute("ALTER SYSTEM RESET autovacuum_naptime");
                    statement.execute("SELECT pg_reload_conf()");
                }
            }
        }
    }

    private final Map<String, Map<String, LatencyRecorder.Summary>> latencyByPhase = new ConcurrentHashMap<>();

    private void applyArmSettings(String arm, String table) throws SQLException {
        var sql = switch (arm) {
            case "defaults" -> null;
            case "naptime5s" -> "ALTER SYSTEM SET autovacuum_naptime = '5s'";
            case "tuned" -> "ALTER TABLE " + table + " SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = " + VACUUM_THRESHOLD + ")";
            case "tuned-nodelay" -> "ALTER TABLE " + table + " SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = " + VACUUM_THRESHOLD
                    + ", autovacuum_vacuum_cost_delay = 0)";
            default -> throw new IllegalArgumentException("Unknown arm " + arm);
        };
        if (sql != null) {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute(sql);
                if (arm.equals("naptime5s")) {
                    statement.execute("SELECT pg_reload_conf()");
                }
            }
            log.info("[{}] {}", arm, sql);
        }
    }

    /**
     * @return live tuples, dead tuples, heap bytes, total bytes, index bytes, autovacuum count, last autovacuum
     */
    private Object[] tableStats(String table) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT n_live_tup, n_dead_tup, pg_relation_size(relid), pg_total_relation_size(relid), pg_indexes_size(relid),"
                     + " autovacuum_count, coalesce(last_autovacuum::text, '') FROM pg_stat_user_tables WHERE relname = ?")) {
            statement.setString(1, table);
            try (var rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return new Object[]{0L, 0L, 0L, 0L, 0L, 0L, ""};
                }
                return new Object[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getString(7)};
            }
        }
    }

    /**
     * The unordered claim's row selection, without FOR UPDATE so it locks nothing.
     *
     * @return shared buffers touched (hit + read), execution time in ms
     */
    private Object[] claimProbe(String table) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(
                     "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT id FROM " + table + " q WHERE queue_name = ?"
                     + " AND is_dead_letter_message = FALSE AND is_being_delivered = FALSE AND next_delivery_ts <= now()"
                     + " AND key IS NULL ORDER BY next_delivery_ts LIMIT 20")) {
            statement.setString(1, QUEUE_NAME.toString());
            try (var rs = statement.executeQuery()) {
                rs.next();
                JsonNode root = JSON.readTree(rs.getString(1)).get(0);
                var plan = root.get("Plan");
                var buffers = plan.path("Shared Hit Blocks").asLong() + plan.path("Shared Read Blocks").asLong();
                return new Object[]{buffers, root.path("Execution Time").asDouble()};
            }
        }
    }

    private Map<String, String> autovacuumSettings() throws SQLException {
        var settings = new LinkedHashMap<String, String>();
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT name, setting FROM pg_settings WHERE name LIKE 'autovacuum%' OR name IN ('server_version', 'vacuum_cost_limit', 'shared_buffers') ORDER BY name")) {
            while (rs.next()) {
                settings.put(rs.getString(1), rs.getString(2));
            }
        }
        return settings;
    }

    private ArmSummary summarize(String arm, List<Sample> samples) {
        var first = samples.getFirst();
        var last = samples.getLast();
        var lastSteady = samples.stream().filter(s -> s.phase().equals("steady")).reduce((a, b) -> b).orElse(first);
        var phases = new LinkedHashMap<String, PhaseSummary>();
        var latency = latencyByPhase.getOrDefault(arm, Map.of());
        for (var phaseName : List.of("steady", "backlog", "drain")) {
            var inPhase = samples.stream().filter(s -> s.phase().equals(phaseName)).toList();
            if (inPhase.isEmpty()) {
                continue;
            }
            var handled = inPhase.stream().mapToLong(Sample::handledInWindow).sum();
            var durationMs = inPhase.size() * SAMPLE_INTERVAL.toMillis();
            var l = latency.get(phaseName);
            phases.put(phaseName, new PhaseSummary(durationMs,
                                                   handled,
                                                   handled * 1000.0d / durationMs,
                                                   l == null ? -1 : l.p50Micros(),
                                                   l == null ? -1 : l.p99Micros(),
                                                   l == null ? -1 : l.p999Micros(),
                                                   inPhase.stream().mapToLong(Sample::deadTuples).max().orElse(0),
                                                   (long) inPhase.stream().mapToLong(Sample::deadTuples).average().orElse(0),
                                                   inPhase.stream().mapToLong(Sample::claimScanBuffers).max().orElse(0),
                                                   inPhase.stream().mapToLong(Sample::claimScanBuffers).average().orElse(0),
                                                   inPhase.stream().mapToDouble(Sample::claimScanMillis).average().orElse(0)));
        }
        return new ArmSummary(arm,
                              samples.stream().mapToLong(Sample::deadTuples).max().orElse(0),
                              (long) samples.stream().mapToLong(Sample::deadTuples).average().orElse(0),
                              first.totalBytes(),
                              lastSteady.totalBytes(),
                              last.totalBytes(),
                              samples.stream().mapToLong(Sample::totalBytes).max().orElse(0),
                              first.indexBytes(),
                              last.indexBytes(),
                              last.autovacuumCount() - first.autovacuumCount(),
                              phases);
    }

    private void report(String arm, List<Sample> samples, ArmSummary summary) {
        log.info("");
        log.info("===== CLASSIC QUEUE SOAK: {} =====", arm);
        log.info(String.format("%-8s %7s %6s %6s %7s %8s %8s %8s %8s %9s %8s %4s %7s %7s",
                               "phase", "t s", "enq", "hdl", "backlog", "p50 us", "p99 us", "live", "dead", "total KB", "idx KB", "av", "clmBuf", "clm ms"));
        for (var s : samples) {
            log.info(String.format("%-8s %7d %6d %6d %7d %8d %8d %8d %8d %9d %8d %4d %7d %7.3f",
                                   s.phase(), s.elapsedMs() / 1000, s.enqueuedInWindow(), s.handledInWindow(), s.backlog(),
                                   s.p50Micros(), s.p99Micros(), s.liveTuples(), s.deadTuples(), s.totalBytes() / 1024, s.indexBytes() / 1024,
                                   s.autovacuumCount(), s.claimScanBuffers(), s.claimScanMillis()));
        }
        log.info("{}", summary);
        log.info("=========================================");
    }

    public record SoakPayload(long intendedAtNanos, String payload) {
    }
}
