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
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.E2OrderProcesses;
import dk.trustworks.essentials.examples.trading._durable_workflows.e2.TradingMessages.Side;
import dk.trustworks.essentials.examples.trading.config.TradingDemoSchema;
import org.slf4j.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Phase 11's measurements, read from the database both sides write, never from either side's internals:
 * <ul>
 *     <li>{@link #burst}: {@code n} self-filled orders started at once on one side, run to settlement (start, reserve,
 *     submit, fill, settlement timer, settle: six transitions on E2, six handled messages on the baseline). Throughput
 *     is {@code 6n} over the time from the first start to the last settle step; step-to-step latency is every
 *     start-to-reserve and reserve-to-submit gap (two hops with no external wait between them).</li>
 *     <li>{@link #timerLateness}: a population of E2 orders filled and waiting on their T+2 settlement timer (the
 *     compressed business clock puts T+2 hours away), then probe orders whose settlement is seconds away, started at a
 *     steady rate; lateness is each probe's {@code TimerFired.at - TimerStarted.dueAt} from its history.</li>
 *     <li>{@link #installViewLagProbe}/{@link #viewLag}: a trigger on {@code wf_instances} records, for every row the
 *     instances view writes, {@code clock_timestamp() - updated_at} (the history event's time); measuring only.</li>
 * </ul>
 */
@WorkflowGate
@Component
public class GateMeasurements {
    private static final Logger   log            = LoggerFactory.getLogger(GateMeasurements.class);
    public static final  int      STEPS_PER_ORDER = 6;
    private static final Duration FAR            = Duration.ofHours(3);

    public record Percentiles(long samples, double p50Ms, double p99Ms, double maxMs) {}

    public record BurstResult(StepJournal.Mode mode, int orders, long wallMs, double ordersPerSecond, double stepsPerSecond, Percentiles stepToStep) {}

    public record LatenessResult(int waiting, long populationMs, int probes, Percentiles lateness) {}

    private final GateModes        modes;
    private final JdbcTemplate     jdbc;
    private final DurableWorkflows workflows;

    public GateMeasurements(GateModes modes, JdbcTemplate jdbc, DurableWorkflows workflows) {
        this.modes = requireNonNull(modes, "No modes provided");
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
        this.workflows = requireNonNull(workflows, "No workflows provided");
    }

    public static String prefix(String runId, StepJournal.Mode mode) {
        return GateFills.GATE_PREFIX + runId + "-" + mode + "-";
    }

    public BurstResult burst(StepJournal.Mode mode, String runId, int orders, int threads, Duration timeout) {
        var prefix = prefix(runId, mode);
        var side   = modes.side(mode);
        startAll(orders, threads, i -> side.start(GateModes.order(prefix + i, "ACC-GATE-" + (i % 1000), "ACME", Side.BUY, 10,
                                                                   new BigDecimal("100.00"), FAR, Duration.ofSeconds(1))));
        awaitCount(() -> stepCount(mode, prefix, "settle"), orders, timeout, mode + " burst " + runId);
        var started = startedTable(mode);
        // wf_instances is a view that trails the journal: wait for every start time, or the wall time has no start and the
        // percentiles silently miss samples
        Supplier<Long> startTimes = () -> jdbc.queryForObject("SELECT count(*) FROM " + started + " s WHERE s.id LIKE ?", Long.class, prefix + "%");
        log.info("Gate burst {} {}: {} of {} start times visible when the last order settled", runId, mode, startTimes.get(), orders);
        awaitCount(startTimes, orders, timeout, mode + " start times " + runId);
        var wallMs = jdbc.queryForObject("SELECT extract(epoch FROM (SELECT max(at) FROM " + StepJournal.TABLE + " WHERE mode = ? AND step = 'settle' AND order_id LIKE ?)" +
                                         " - (SELECT min(started_at) FROM " + started + " s WHERE s.id LIKE ?))*1000",
                                         Double.class, mode.name(), prefix + "%", prefix + "%").longValue();
        // 'submit-to-exchange' is OrderLifecycleV2's name for the submit step, journalled when orders start on version 2
        var gaps = percentiles("SELECT ms FROM (" +
                               " SELECT extract(epoch FROM r.at - s.started_at)*1000 AS ms FROM " + StepJournal.TABLE + " r JOIN " + started + " s ON s.id = r.order_id" +
                               "  WHERE r.mode = ? AND r.step = 'reserve' AND r.order_id LIKE ?" +
                               " UNION ALL" +
                               " SELECT extract(epoch FROM b.at - r.at)*1000 FROM " + StepJournal.TABLE + " r JOIN " + StepJournal.TABLE + " b ON b.order_id = r.order_id AND b.mode = r.mode" +
                               "  WHERE r.mode = ? AND r.step = 'reserve' AND b.step IN ('submit', 'submit-to-exchange') AND r.order_id LIKE ?) g",
                               mode.name(), prefix + "%", mode.name(), prefix + "%");
        var seconds = wallMs / 1000.0;
        var result  = new BurstResult(mode, orders, wallMs, orders / seconds, STEPS_PER_ORDER * orders / seconds, gaps);
        log.info("Gate burst {}: {}", runId, result);
        return result;
    }

    public LatenessResult timerLateness(String runId, int waiting, int threads, int probes, int probesPerSecond, Duration waitingSettleAfter,
                                        Duration probeSettleAfter, Duration timeout) {
        var e2         = modes.side(StepJournal.Mode.E2);
        var population = prefix(runId, StepJournal.Mode.E2) + "W-";
        var began      = System.nanoTime();
        startAll(waiting, threads, i -> e2.start(GateModes.order(population + i, "ACC-GATE-" + (i % 1000), "ACME", Side.BUY, 10,
                                                                  new BigDecimal("100.00"), waitingSettleAfter.plus(FAR), waitingSettleAfter)));
        // Waiting on T+2: filled (day-close cancelled), so the earliest pending timer is the settlement
        awaitCount(() -> jdbc.queryForObject("SELECT count(*) FROM wf_instances WHERE workflow_id LIKE ? AND next_timer IS NOT NULL" +
                                             " AND next_timer < started_at + ?::interval", Long.class, population + "%", waitingSettleAfter.plus(FAR).toSeconds() / 2 + waitingSettleAfter.toSeconds() / 2 + " seconds"),
                   waiting, timeout, "population " + runId);
        var populationMs = Duration.ofNanos(System.nanoTime() - began).toMillis();
        log.info("Gate lateness {}: {} workflows waiting on T+2 after {} ms", runId, waiting, populationMs);

        var probePrefix = prefix(runId, StepJournal.Mode.E2) + "P-";
        var interval    = Duration.ofSeconds(1).toNanos() / probesPerSecond;
        var next        = System.nanoTime();
        for (var i = 0; i < probes; i++) {
            e2.start(GateModes.order(probePrefix + i, "ACC-GATE-P", "ACME", Side.BUY, 10, new BigDecimal("100.00"), FAR, probeSettleAfter));
            next += interval;
            var sleep = next - System.nanoTime();
            if (sleep > 0) {
                LockSupport_parkNanos(sleep);
            }
        }
        awaitCount(() -> stepCount(StepJournal.Mode.E2, probePrefix, "settle"), probes, timeout, "probes " + runId);
        var lateness = new ArrayList<Double>(probes);
        for (var i = 0; i < probes; i++) {
            Instant due = null, fired = null;
            for (var event : workflows.history(E2OrderProcesses.NAME, WorkflowId.of(probePrefix + i))) {
                if (event instanceof HistoryEvent.TimerStarted s && s.timer().is("settlement")) due = s.dueAt();
                if (event instanceof HistoryEvent.TimerFired f && f.timer().is("settlement")) fired = f.at();
            }
            if (due != null && fired != null) lateness.add(Duration.between(due, fired).toNanos() / 1e6);
        }
        var result = new LatenessResult(waiting, populationMs, probes, percentiles(lateness));
        log.info("Gate lateness {}: {}", runId, result);
        return result;
    }

    public void installViewLagProbe() {
        TradingDemoSchema.ddl(jdbc, "CREATE TABLE IF NOT EXISTS wfgate_view_lag (lag_ms DOUBLE PRECISION NOT NULL, at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp())");
        TradingDemoSchema.ddl(jdbc, "CREATE OR REPLACE FUNCTION wfgate_view_lag() RETURNS trigger AS $$ BEGIN" +
                                    " INSERT INTO wfgate_view_lag (lag_ms) VALUES (extract(epoch FROM clock_timestamp() - NEW.updated_at)*1000); RETURN NEW; END $$ LANGUAGE plpgsql");
        TradingDemoSchema.ddl(jdbc, "CREATE OR REPLACE TRIGGER wfgate_view_lag AFTER INSERT OR UPDATE ON wf_instances FOR EACH ROW EXECUTE FUNCTION wfgate_view_lag()");
        jdbc.execute("TRUNCATE wfgate_view_lag");
    }

    /** @return the instances view's lag since the last {@link #installViewLagProbe} or {@link #resetViewLag} */
    public Percentiles viewLag() {
        return percentiles("SELECT lag_ms FROM wfgate_view_lag");
    }

    public void resetViewLag() {
        jdbc.execute("TRUNCATE wfgate_view_lag");
    }

    private static void LockSupport_parkNanos(long nanos) {
        java.util.concurrent.locks.LockSupport.parkNanos(nanos);
    }

    private static String startedTable(StepJournal.Mode mode) {
        return mode == StepJournal.Mode.E2
               ? "(SELECT workflow_id AS id, started_at FROM wf_instances)"
               : "(SELECT order_id AS id, started_at FROM wfgate_baseline_orders)";
    }

    private long stepCount(StepJournal.Mode mode, String prefix, String step) {
        return jdbc.queryForObject("SELECT count(*) FROM " + StepJournal.TABLE + " WHERE mode = ? AND step = ? AND order_id LIKE ?", Long.class,
                                   mode.name(), step, prefix + "%");
    }

    private Percentiles percentiles(String sql, Object... args) {
        return percentiles(jdbc.queryForList(sql, Double.class, args));
    }

    private static Percentiles percentiles(List<Double> values) {
        if (values.isEmpty()) return new Percentiles(0, 0, 0, 0);
        var sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return new Percentiles(sorted.length, at(sorted, 0.50), at(sorted, 0.99), sorted[sorted.length - 1]);
    }

    private static double at(double[] sorted, double p) {
        return sorted[(int) Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)];
    }

    private static void startAll(int count, int threads, java.util.function.IntConsumer start) {
        var pool   = Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("wfgate-start-", 0).daemon().factory());
        var failed = new AtomicLong();
        try {
            var futures = new ArrayList<Future<?>>(count);
            for (var i = 0; i < count; i++) {
                var n = i;
                futures.add(pool.submit(() -> {
                    try {
                        start.accept(n);
                    } catch (RuntimeException e) {
                        if (failed.incrementAndGet() <= 5) log.error("Start {} failed", n, e);
                        throw e;
                    }
                }));
            }
            for (var f : futures) f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(failed.get() + " starts failed", e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitCount(Supplier<Long> count, long expected, Duration timeout, String what) {
        var deadline = System.nanoTime() + timeout.toNanos();
        long last    = -1;
        while (true) {
            var now = count.get();
            if (now >= expected) return;
            if (System.nanoTime() > deadline) throw new IllegalStateException(what + ": " + now + " of " + expected + " after " + timeout);
            if (now / 10_000 != last / 10_000) log.info("{}: {} of {}", what, now, expected);
            last = now;
            java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
    }
}
