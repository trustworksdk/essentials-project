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
package dk.trustworks.essentials.examples.trading._demo_harness.load_driver;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * The phase 6 load driver (design {@code docs/design/phase-6-realistic-load.md}): simulated customers trading and
 * moving money through the brokerage's public HTTP API, in logged-in sessions, from a JVM of its own (Q-1, Q-2). Not
 * part of the application: a plain {@code main}, no Spring, started by {@code run-load.sh}.
 * <p>
 * A run registers and funds the customer population it needs (once - later runs reuse it), then for
 * {@code business-days} closes of the exchange's calendar places orders at a steady rate and at a burst rate in the
 * first part of each business day (§3), with account reads before each order and a stream of deposits and withdrawals.
 * Customers act only inside a business day of the exchange's calendar ({@code GET /api/calendar}), from its local
 * midnight to its cutoff, so every trade is dated the day it is placed: no weekend or holiday trading. Orders go in only
 * during the exchange's trading session ({@code session}, 09:30-16:00 New York since D32; outside it the exchange
 * rejects them {@code MARKET_CLOSED}), and the open burst starts at the session's open; deposits and withdrawals run
 * through the whole business day.
 * The customers active in a business day are drawn afresh at each close. Then it waits for every order and payment to
 * reach its outcome, for one more close so reconciliation has run, and reports: its own request latencies and outcomes,
 * and what the brokerage recorded ({@code GET /api/admin/load-report}), reconciliation cases and missing statements.
 * <p>
 * The load is open-loop: actions start at the configured rates whatever the brokerage's latency, as customers do; an
 * action that would exceed {@code max-in-flight} is skipped and counted ({@code skipped:driver-saturated}), so a
 * saturated driver shows in the report instead of quietly lowering the rate. Inside a fault window and for 30 s after
 * it, skips are counted apart ({@code skipped:driver-saturated-in-fault-window}): actions waiting out the fault are its
 * cost, not a driver too small for the load.
 */
public final class LoadDriver {
    static final String PASSWORD = "load-driver-password";
    static final String IBAN     = "GB82WEST12345698765432";

    private record Customer(int n, String accountId, BrokerageHttp.Session session) {
    }

    /**
     * A business day's open burst, on the driver's clock: from the open to {@code burst-fraction} of a business day later,
     * and when its session closed ({@code null} until the driver saw it close).
     */
    record Burst(Instant open, Instant end, Instant sessionClose) {
        Burst(Instant open, Instant end) {
            this(open, end, null);
        }

        Burst closedAt(Instant sessionClose) {
            return new Burst(open, end, sessionClose);
        }
    }

    /**
     * A reading of the exchange's virtual clock: its simulated time, its speed (simulated seconds per real second) and
     * when, on the driver's clock, it was read.
     */
    record ClockReading(Instant now, double speed, Instant readAt) {
    }

    /**
     * How a burst recovered: {@code seconds} after its end the first booked bucket inside its session came in under 10 s
     * ({@code null} when none did), whether that counts as recovered, and whether it counts only because its session
     * closed with no booked bucket over 10 s after its end.
     */
    record BurstRecovery(Long seconds, boolean recovered, boolean bySessionClose) {
    }

    private final LoadDriverSettings       settings;
    private final StepStats                stats     = new StepStats();
    private final BrokerageHttp            http;
    private final SimulatorFaults          faults;
    private final List<Customer>           customers = new ArrayList<>();
    private final ConcurrentMap<String, double[]> quotes = new ConcurrentHashMap<>();
    private final AtomicLong               orderSequence   = new AtomicLong();
    private final AtomicLong               paymentSequence = new AtomicLong();
    private final Semaphore                inFlight;
    private final ExecutorService          actions   = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, Thread.ofPlatform().daemon().name("load-driver-", 0).factory());
    private volatile List<Customer>        activeToday = List.of();
    private long                           closeCursor;
    private volatile LocalDate             lastClosed;
    private final Map<LocalDate, Instant>  cutoffs   = new HashMap<>();
    private ZoneId                         calendarZone;
    private Instant                        clockReading;
    private long                           clockReadAt;
    private double                         clockSpeed;
    private final List<Burst>              bursts    = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> storeSamples = new CopyOnWriteArrayList<>();
    private final List<Map.Entry<Instant, JsonNode>> queueSamples = new CopyOnWriteArrayList<>();
    private volatile Instant               faultOpened; // a fault window (F-2, F-4), on the driver's clock
    private volatile Instant               faultClosed;
    private volatile Instant               targetDown;  // F-4: when the restarted simulator stopped answering
    private volatile Instant               quotesBack;  // F-4 on the exchange: every instrument quoted again after it
    private volatile ClockReading          clockBeforeStop;   // F-4 on the exchange: its clock, last read while it answered
    private volatile ClockReading          clockAfterRestart; // F-4 on the exchange: its clock, first read after it came back

    LoadDriver(LoadDriverSettings settings) {
        this.settings = settings;
        this.http = new BrokerageHttp(stats, settings.operatorUser(), settings.operatorPassword().value());
        this.inFlight = new Semaphore(settings.maxInFlight());
        this.faults = new SimulatorFaults(http, List.of(settings.exchangeUrl(), settings.gatewayUrl()));
    }

    public static void main(String[] args) throws Exception {
        var settings = LoadDriverSettings.fromArguments(args);
        var passed   = new LoadDriver(settings).run();
        System.exit(passed ? 0 : 1);
    }

    boolean run() throws Exception {
        log("run %s: %s", settings.runToken(), settings);
        var dayMillis = realBusinessDayMillis();
        log("the exchange's business day lasts %.1f real seconds", dayMillis / 1000.0);
        loadCalendar();
        setUpPopulation();
        skipToTheLatestClose();
        sampleStores("start");
        switch (settings.fault()) {
            case DELIVERY_FAULTS -> {
                // From the first order on, so every flow's deliveries are damaged; cleared only after the drain
                faults.applyDeliveryFaults(SimulatorFaults.deliveryFaultPolicy(Math.abs((long) settings.runToken().hashCode())));
                log("fault F-1: delivery faults on every webhook subscription of both simulators");
            }
            case WEBHOOK_OUTAGE -> faults.findSubscriptions(); // before the window, so a failure to reach the simulators stops the run early
            case NONE, INSTANCE_KILL, SIMULATOR_RESTART, RECONCILIATION_BREAKS -> {
            }
        }
        scheduler.scheduleAtFixedRate(this::refreshQuotes, 0, 1, TimeUnit.SECONDS);
        if (settings.queueSampleMillis() > 0) {
            scheduler.scheduleAtFixedRate(this::sampleQueues, 0, settings.queueSampleMillis(), TimeUnit.MILLISECONDS);
        }
        chooseActiveCustomers();

        var started     = System.nanoTime();
        var closes      = 0;
        var dayStarted  = -1L;
        var lastTick    = System.nanoTime();
        var lastPoll    = 0L;
        var wasOpen     = tradingOpen();
        var faultLoggedClosed = false;
        var orderCredit = 0.0;
        var payCredit   = 0.0;
        while (closes < settings.businessDays()) {
            Thread.sleep(50);
            var now = System.nanoTime();
            if (now - lastPoll > 1_000_000_000L) {
                lastPoll = now;
                var newCloses = pollCloses();
                if (newCloses > 0) {
                    var every = settings.storeSampleEveryDays();
                    if (every > 0 && closes / every < (closes + newCloses) / every && closes + newCloses < settings.businessDays()) {
                        var label = "close " + (closes + newCloses);
                        actions.submit(() -> sampleStores(label)); // off the pacing loop, so the rate does not stall on it
                    }
                    closes += newCloses;
                    chooseActiveCustomers();
                    log("close %d of %d; %s", closes, settings.businessDays(), progress());
                }
                if (now - clockReadAt > 5_000_000_000L) {
                    readClock();
                }
            }
            var businessDay = tradingOpen();
            var open        = businessDay && inSession();
            if (open && !wasOpen) {
                dayStarted = now; // the session opens: the burst begins
                var opened = Instant.now();
                bursts.add(new Burst(opened, opened.plusMillis((long) (settings.burstFraction() * dayMillis))));
                if (faultOpened == null && closes == settings.faultAtDay() - 1) {
                    switch (settings.fault()) {
                        case WEBHOOK_OUTAGE -> openWebhookOutage();
                        case SIMULATOR_RESTART -> openSimulatorRestart();
                        case INSTANCE_KILL -> {
                            faultOpened = Instant.now();
                            log("fault window open (F-3 instance %d): kill it now; %s", settings.faultInstance(), progress());
                            watchOutage("instance " + settings.faultInstance(), settings.baseUrls().get(settings.faultInstance() - 1) + "/actuator/health", false);
                        }
                        case NONE, DELIVERY_FAULTS, RECONCILIATION_BREAKS -> {
                            // no window: these faults run for the whole run or not at all
                        }
                    }
                }
            }
            if (faultClosed != null && !faultLoggedClosed && Instant.now().isAfter(faultClosed)) {
                faultLoggedClosed = true;
                log("fault window closed (%s); %s", settings.fault(), progress());
            }
            if (wasOpen && !open && !bursts.isEmpty()) {
                // The session closed: the burst it opened is judged only by what was booked before this
                var last = bursts.size() - 1;
                if (bursts.get(last).sessionClose() == null) {
                    bursts.set(last, bursts.get(last).closedAt(Instant.now()));
                }
            }
            wasOpen = open;
            var inBurst = dayStarted >= 0 && (now - dayStarted) / 1e6 < settings.burstFraction() * dayMillis;
            var seconds = (now - lastTick) / 1e9;
            lastTick = now;
            if (!businessDay) {
                continue;
            }
            payCredit += settings.paymentsPerSecond() * seconds;
            if (open) {
                orderCredit += (inBurst ? settings.burstOrdersPerSecond() : settings.ordersPerSecond()) * seconds;
            } else {
                orderCredit = 0; // nothing builds up while the market is closed
            }
            for (; orderCredit >= 1; orderCredit--) {
                start(this::orderAction);
            }
            for (; payCredit >= 1; payCredit--) {
                start(this::paymentAction);
            }
        }
        var loadSeconds = (System.nanoTime() - started) / 1e9;
        log("load done after %.0f s; waiting for in-flight actions", loadSeconds);
        if (!inFlight.tryAcquire(settings.maxInFlight(), 60, TimeUnit.SECONDS)) {
            log("in-flight actions did not finish within 60 s");
        }
        scheduler.shutdownNow();

        var report = drain();
        log("waiting for one more close, so reconciliation has run");
        pollCloses(); // closes during the drain do not count: the next one must come after every outcome
        waitForCloses(1, Duration.ofMillis(dayMillis * 3));
        Thread.sleep(10_000);
        report = serverReport();
        sampleStores("end");
        var openCases = http.json(http.operatorGet("REPORT", base() + "/api/admin/reconciliation/cases?state=OPEN"));
        var missing   = http.json(http.operatorGet("REPORT", base() + "/api/admin/reconciliation/missing-statements"));
        Map<String, Object> faultEvidence = null;
        ReconciliationBreaks.Result breaks = null;
        switch (settings.fault()) {
            case DELIVERY_FAULTS -> {
                faults.clearDeliveryFaults();
                faultEvidence = faults.evidence();
            }
            case WEBHOOK_OUTAGE -> faultEvidence = webhookOutageEvidence(report);
            case INSTANCE_KILL, SIMULATOR_RESTART -> faultEvidence = restartEvidence(report);
            case RECONCILIATION_BREAKS -> {
                breaks = new ReconciliationBreaks(http, base(), settings.exchangeUrl(), settings.gatewayUrl()).compare(lastClosed);
                faultEvidence = breaks.evidence();
            }
            case NONE -> {
            }
        }
        return report(report, openCases, missing, faultEvidence, breaks, loadSeconds);
    }

    // ---- the exchange's calendar and clock

    private void loadCalendar() {
        readClock();
        var today    = clockReading.atZone(ZoneOffset.UTC).toLocalDate();
        var calendar = http.plainGet("SETUP", settings.exchangeUrl() + "/api/calendar?from=" + today.minusDays(7) + "&to=" + today.plusDays(400));
        if (!calendar.ok()) {
            throw new IllegalStateException("Cannot read the exchange's calendar: " + calendar);
        }
        var json = http.json(calendar);
        calendarZone = ZoneId.of(json.path("timeZone").asString());
        for (var day : json.path("businessDays")) {
            cutoffs.put(LocalDate.parse(day.path("date").asString()), Instant.parse(day.path("cutoffAt").asString()));
        }
        log("calendar: %d business days, cutoff %s %s", cutoffs.size(), json.path("cutoff").asString(), calendarZone);
    }

    private void readClock() {
        var answer = http.plainGet("EXCHANGE_CLOCK", settings.exchangeUrl() + "/api/clock");
        if (!answer.ok()) {
            return; // the exchange is restarting (F-4): keep extrapolating the last reading
        }
        var clock = http.json(answer);
        clockReading = Instant.parse(clock.path("now").asString());
        clockSpeed = clock.path("speed").asDouble(1);
        clockReadAt = System.nanoTime();
    }

    /**
     * One reading of the exchange's clock ({@code GET /api/clock}), or {@code null} when it does not answer.
     */
    private ClockReading exchangeClock() {
        try {
            var answer = http.plainGet("EXCHANGE_CLOCK", settings.exchangeUrl() + "/api/clock");
            if (!answer.ok()) {
                return null;
            }
            var clock = http.json(answer);
            return new ClockReading(Instant.parse(clock.path("now").asString()), clock.path("speed").asDouble(1), Instant.now());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The first simulated instant from {@code simNow} on at which the market is open - inside a business day before its
     * cutoff and, unless {@code session} is {@code none}, inside the session's hours: {@code simNow} itself when it is
     * open then, {@code null} when the calendar has no open within two weeks.
     */
    static Instant nextTradingOpen(Instant simNow, ZoneId zone, Map<LocalDate, Instant> cutoffs, String session) {
        var today = simNow.atZone(zone).toLocalDate();
        for (var day = today; !day.isAfter(today.plusDays(14)); day = day.plusDays(1)) {
            var cutoff = cutoffs.get(day);
            if (cutoff == null) {
                continue;
            }
            Instant opens;
            Instant closes;
            if (session.equals("none")) {
                opens = day.atStartOfDay(zone).toInstant();
                closes = cutoff;
            } else {
                var hours      = session.split("-");
                var sessionEnd = day.atTime(LocalTime.parse(hours[1])).atZone(zone).toInstant();
                opens = day.atTime(LocalTime.parse(hours[0])).atZone(zone).toInstant();
                closes = sessionEnd.isBefore(cutoff) ? sessionEnd : cutoff;
            }
            if (simNow.isBefore(closes) && opens.isBefore(closes)) {
                return simNow.isAfter(opens) ? simNow : opens;
            }
        }
        return null;
    }

    /**
     * F-4 on the exchange: from when, on the driver's clock, its quotes can be expected again - the later of when it
     * answered again and when its market next opens ({@code nextOpen}, simulated), converted with the clock reading taken
     * after the restart. A restarted exchange simulator resumes its clock from its last stored event, so it can come back
     * at an earlier simulated time, with its market closed - and a closed market quotes nothing new before it opens.
     * Without a reading after the restart: when it answered again.
     */
    static Instant quotesDueFrom(Instant answeredAt, ClockReading after, Instant nextOpen) {
        if (after == null || nextOpen == null || !nextOpen.isAfter(after.now())) {
            return answeredAt;
        }
        var opensAt = after.readAt().plusNanos((long) (Duration.between(after.now(), nextOpen).toNanos() / after.speed()));
        return opensAt.isAfter(answeredAt) ? opensAt : answeredAt;
    }

    /**
     * Whether the exchange's clock is inside a business day, between its local midnight and its cutoff.
     */
    private boolean tradingOpen() {
        var now    = clockReading.plusNanos((long) ((System.nanoTime() - clockReadAt) * clockSpeed));
        var cutoff = cutoffs.get(now.atZone(calendarZone).toLocalDate());
        return cutoff != null && now.isBefore(cutoff);
    }

    /**
     * Whether the exchange's clock is inside its trading session (always, with {@code --session=none}).
     */
    private boolean inSession() {
        if (settings.session().equals("none")) {
            return true;
        }
        var hours = settings.session().split("-");
        var now   = clockReading.plusNanos((long) ((System.nanoTime() - clockReadAt) * clockSpeed)).atZone(calendarZone).toLocalTime();
        return !now.isBefore(LocalTime.parse(hours[0])) && now.isBefore(LocalTime.parse(hours[1]));
    }

    // ---- setup

    private long realBusinessDayMillis() {
        var clock = http.plainGet("SETUP", settings.exchangeUrl() + "/api/clock");
        if (!clock.ok()) {
            throw new IllegalStateException("Cannot read the exchange's clock: " + clock);
        }
        var json = http.json(clock);
        if (!json.path("running").asBoolean(false)) {
            throw new IllegalStateException("The exchange's clock is not running: " + clock.body());
        }
        return (long) (86_400_000 / json.path("speed").asDouble(1));
    }

    private void setUpPopulation() throws InterruptedException {
        var pool     = Executors.newFixedThreadPool(settings.setupThreads());
        var created  = new AtomicInteger();
        var failures = new ConcurrentLinkedQueue<String>();
        for (var n = 0; n < settings.population(); n++) {
            var customer = new Customer(n, "LDA-" + n, http.new Session(settings.baseUrls().get(n % settings.baseUrls().size()), "lda-" + n + "@load.local", PASSWORD));
            customers.add(customer);
            pool.execute(() -> {
                try {
                    if (setUp(customer)) {
                        created.incrementAndGet();
                    }
                } catch (RuntimeException e) {
                    failures.add(customer.accountId() + ": " + e.getMessage());
                }
            });
        }
        pool.shutdown();
        pool.awaitTermination(30, TimeUnit.MINUTES);
        if (!failures.isEmpty()) {
            throw new IllegalStateException(failures.size() + " customers could not be set up, e.g. " + failures.peek());
        }
        log("population of %d ready (%d new)", settings.population(), created.get());
    }

    /**
     * @return whether the customer was new
     */
    private boolean setUp(Customer customer) {
        var userId = "USR-LDA-" + customer.n();
        var registered = http.operatorPost("SETUP", base() + "/api/admin/users",
                                           Map.of("userId", userId, "email", "lda-" + customer.n() + "@load.local", "displayName", "Load customer " + customer.n(),
                                                  "roles", List.of("CUSTOMER"), "password", PASSWORD));
        if (!registered.ok() && registered.status() != 409) {
            throw new IllegalStateException("register: " + registered);
        }
        if (customer.session().get("SETUP", "/api/accounts/" + customer.accountId()).ok()) {
            return false;
        }
        var opened = customer.session().post("SETUP", "/api/accounts", Map.of("accountId", customer.accountId(), "ownerId", userId, "currency", "USD"));
        if (!opened.ok()) {
            throw new IllegalStateException("open account: " + opened);
        }
        // The account's owner is a projection, so the first calls on a new account may be refused for a moment
        retry("link bank account", () -> customer.session().put("SETUP", "/api/accounts/" + customer.accountId() + "/bank-account",
                                                                 Map.of("accountId", customer.accountId(), "bankAccount", Map.of("iban", IBAN, "holderName", "Load customer " + customer.n()))));
        var seed = "SEED-" + customer.accountId();
        retry("seed deposit", () -> http.operatorPost("SETUP", base() + "/api/admin/accounts/" + customer.accountId() + "/deposits",
                                                     Map.of("accountId", customer.accountId(), "depositId", seed, "amount", usd(BigDecimal.valueOf(settings.seedCash())),
                                                            "businessDate", "2030-01-07")));
        retry("seed clearance", () -> http.operatorPost("SETUP", base() + "/api/admin/accounts/" + customer.accountId() + "/deposit-clearances",
                                                       Map.of("accountId", customer.accountId(), "depositId", seed)));
        retry("account readable", () -> customer.session().get("SETUP", "/api/accounts/" + customer.accountId()));
        return true;
    }

    private static void retry(String what, java.util.function.Supplier<BrokerageHttp.Response> call) {
        BrokerageHttp.Response last = null;
        for (var attempt = 0; attempt < 60; attempt++) {
            last = call.get();
            if (last.ok()) {
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(what + ": interrupted");
            }
        }
        throw new IllegalStateException(what + ": " + last);
    }

    // ---- the exchange's business days

    private void skipToTheLatestClose() {
        while (pollCloses() > 0) {
            // read the log to its end; only closes from now on count
        }
    }

    /**
     * @return the closes the exchange has logged since the last call
     */
    private int pollCloses() {
        var closes = 0;
        while (true) {
            var page = http.plainGet("EXCHANGE_LOG", settings.exchangeUrl() + "/api/events?eventType=BusinessDayClosed&limit=1000&after=" + closeCursor);
            if (!page.ok()) {
                return closes;
            }
            var events = http.json(page);
            if (!events.isArray() || events.isEmpty()) {
                return closes;
            }
            for (var event : events) {
                closeCursor = Math.max(closeCursor, event.path("sequence").asLong());
                var date = event.path("payload").path("businessDate").asString(null);
                if (date != null && (lastClosed == null || LocalDate.parse(date).isAfter(lastClosed))) {
                    lastClosed = LocalDate.parse(date);
                }
                closes++;
            }
        }
    }

    private void waitForCloses(int count, Duration timeout) throws InterruptedException {
        var deadline = System.nanoTime() + timeout.toNanos();
        var seen     = 0;
        while (seen < count && System.nanoTime() < deadline) {
            Thread.sleep(1000);
            seen += pollCloses();
        }
    }

    private void chooseActiveCustomers() {
        var shuffled = new ArrayList<>(customers);
        Collections.shuffle(shuffled);
        activeToday = List.copyOf(shuffled.subList(0, settings.activePerDay()));
    }

    // ---- customer actions

    private void start(Runnable action) {
        if (!inFlight.tryAcquire()) {
            // Inside a fault window, and for 30 s after it, actions waiting on the fault are the fault's cost (F-3's
            // placements retry until the instance answers), not a driver too small for the load
            var window = faultOpened != null && (faultClosed == null || Instant.now().isBefore(faultClosed.plusSeconds(30)));
            stats.count(window ? "skipped:driver-saturated-in-fault-window" : "skipped:driver-saturated");
            return;
        }
        actions.execute(() -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                stats.count("action-failed:" + e.getClass().getSimpleName());
            } finally {
                inFlight.release();
            }
        });
    }

    private void orderAction() {
        var random   = ThreadLocalRandom.current();
        var customer = activeToday.get(random.nextInt(activeToday.size()));
        var session  = customer.session();
        var account  = "/api/accounts/" + customer.accountId();
        for (var i = 0; i < settings.readsPerOrder(); i++) {
            switch (i % 3) {
                case 0 -> session.get("READ_ACCOUNT", account);
                case 1 -> session.get("READ_POSITIONS", account + "/positions");
                default -> session.get("READ_ORDERS", account + "/orders");
            }
        }
        var instrument = settings.instruments().get(random.nextInt(settings.instruments().size()));
        var quantity   = 1 + random.nextInt(settings.maxQuantity());
        var pick       = random.nextInt(100);
        if (pick < settings.marketBuyPercent()) {
            place(customer, "PLACE_MARKET_BUY", instrument, "BUY", "MARKET", quantity, null);
        } else if (pick < settings.marketBuyPercent() + settings.limitBuyPercent()) {
            var quote = quotes.get(instrument);
            if (quote == null) {
                place(customer, "PLACE_MARKET_BUY", instrument, "BUY", "MARKET", quantity, null);
            } else {
                place(customer, "PLACE_LIMIT_BUY", instrument, "BUY", "LIMIT", quantity, cents(quote[1] * 1.05));
            }
        } else if (pick < settings.marketBuyPercent() + settings.limitBuyPercent() + settings.sellPercent()) {
            sell(customer, quantity);
        } else {
            var quote = quotes.get(instrument);
            if (quote == null) {
                stats.count("resting-skipped:no-quote");
                return;
            }
            var orderId = place(customer, "PLACE_RESTING", instrument, "BUY", "LIMIT", quantity, cents(quote[0] * 0.95));
            if (orderId != null && random.nextInt(100) < settings.cancelRestingPercent()) {
                // Cancelled a few seconds later, or left to expire at the close (DAY)
                try {
                    scheduler.schedule(() -> start(() -> session.post("CANCEL", account + "/orders/" + orderId + "/cancellation", null)),
                                       2 + random.nextInt(9), TimeUnit.SECONDS);
                } catch (RejectedExecutionException e) {
                    stats.count("cancel-skipped:run-ended");
                }
            }
        }
    }

    private void sell(Customer customer, int quantity) {
        var positions = customer.session().get("READ_POSITIONS", "/api/accounts/" + customer.accountId() + "/positions");
        if (positions.ok()) {
            var sellable = new ArrayList<JsonNode>();
            for (var position : http.json(positions)) {
                if (number(position.path("sellable")) > 0) {
                    sellable.add(position);
                }
            }
            if (!sellable.isEmpty()) {
                var position = sellable.get(ThreadLocalRandom.current().nextInt(sellable.size()));
                place(customer, "PLACE_MARKET_SELL", position.path("instrumentId").asString(), "SELL", "MARKET",
                      (int) Math.min(quantity, number(position.path("sellable"))), null);
                return;
            }
        }
        stats.count("sell-fell-back-to-buy:nothing-sellable");
        place(customer, "PLACE_MARKET_BUY", settings.instruments().getFirst(), "BUY", "MARKET", quantity, null);
    }

    /**
     * @return the order id if the brokerage took the order
     */
    private String place(Customer customer, String step, String instrument, String side, String type, int quantity, BigDecimal limitPrice) {
        var orderId = settings.runPrefix() + "O" + orderSequence.incrementAndGet();
        var body    = new LinkedHashMap<String, Object>();
        body.put("orderId", orderId);
        body.put("accountId", customer.accountId());
        body.put("instrumentId", instrument);
        body.put("side", side);
        body.put("type", type);
        body.put("quantity", quantity);
        body.put("limitPrice", limitPrice == null ? null : usd(limitPrice));
        body.put("timeInForce", "DAY");
        // Q-7: a placement that got no answer at all (the instance gone, F-3) is sent again with the same orderId, as a
        // client would; PlaceOrder ignores an orderId it already has, so a placement that did land is not placed twice
        var deadline = System.nanoTime() + settings.drainTimeout().toNanos();
        var answer   = customer.session().post(step, "/api/accounts/" + customer.accountId() + "/orders", body);
        while (answer.status() == -1 && System.nanoTime() < deadline) {
            stats.count("placement-retried:no-answer");
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            answer = customer.session().post(step, "/api/accounts/" + customer.accountId() + "/orders", body);
        }
        return answer.ok() ? orderId : null;
    }

    private void paymentAction() {
        var random   = ThreadLocalRandom.current();
        var customer = activeToday.get(random.nextInt(activeToday.size()));
        var account  = "/api/accounts/" + customer.accountId();
        var reference = paymentSequence.incrementAndGet();
        if (random.nextInt(100) < settings.depositPercent()) {
            customer.session().post("DEPOSIT", account + "/deposits",
                                    Map.of("depositId", settings.runPrefix() + "D" + reference, "accountId", customer.accountId(),
                                           "amount", usd(BigDecimal.valueOf(100 + random.nextInt(1_900)))));
            return;
        }
        var overview = customer.session().get("READ_ACCOUNT", account);
        var withdrawable = overview.ok() ? http.json(overview).path("withdrawable").path("amount").asDouble(0) : 0;
        if (withdrawable < 100) {
            stats.count("withdrawal-skipped:not-enough-withdrawable");
            return;
        }
        customer.session().post("WITHDRAW", account + "/withdrawals",
                                Map.of("withdrawalId", settings.runPrefix() + "W" + reference, "accountId", customer.accountId(),
                                       "amount", usd(cents(Math.min(500, withdrawable / 2)))));
    }

    private void refreshQuotes() {
        try {
            var session = customers.getFirst().session();
            for (var instrument : settings.instruments()) {
                var quote = session.get("QUOTE_REFRESH", "/api/market-data/quotes/" + instrument);
                var json = quote.ok() ? http.json(quote) : null;
                if (json != null && !json.path("stale").asBoolean(false)) {
                    quotes.put(instrument, new double[]{json.path("bid").path("amount").asDouble(), json.path("ask").path("amount").asDouble()});
                } else {
                    // No quote, or a stale one: limits priced off an old quote would cross our own resting orders
                    quotes.remove(instrument);
                }
            }
            if (targetDown != null && faultClosed != null && quotesBack == null && quotes.size() == settings.instruments().size()) {
                quotesBack = Instant.now();
            }
        } catch (RuntimeException e) {
            stats.count("quote-refresh-failed");
        }
    }

    // ---- draining and reporting

    private JsonNode drain() throws InterruptedException {
        var deadline = System.nanoTime() + settings.drainTimeout().toNanos();
        JsonNode report;
        while (true) {
            try {
                report = serverReport();
            } catch (IllegalStateException e) {
                // The report reads the run's event tables; at the end of a long run, with the settlement wave still
                // landing, it outlasted the 30 s request timeout in 2 of 18 runs and took the whole run's result with
                // it. The data is still there - ask again until the drain deadline.
                if (System.nanoTime() > deadline) {
                    throw e;
                }
                stats.count("report-retried");
                log("load report failed (%s); asking again", e.getMessage());
                Thread.sleep(5_000);
                continue;
            }
            var orders  = report.path("orders");
            var pending = orders.path("nonTerminal").asLong() + orders.path("fillsNotBooked").asLong() + pendingPayments(report);
            if (pending == 0) {
                log("drained: every order and payment has its outcome");
                return report;
            }
            if (System.nanoTime() > deadline) {
                log("not drained after %s: %d still open", settings.drainTimeout(), pending);
                return report;
            }
            log("draining: %s", progress(report));
            Thread.sleep(5_000);
        }
    }

    private static long pendingPayments(JsonNode report) {
        var pending = 0L;
        for (var entry : report.path("payments").properties()) {
            if (entry.getKey().endsWith(":REQUESTED") || entry.getKey().endsWith(":INITIATED")) {
                pending += entry.getValue().asLong();
            }
        }
        return pending;
    }

    private JsonNode serverReport() {
        var response = http.operatorGet("REPORT", base() + "/api/admin/load-report?runPrefix=" + settings.runPrefix() + "&accountPrefix=LDA-&bucketSeconds=10");
        if (!response.ok()) {
            throw new IllegalStateException("load report: " + response);
        }
        return http.json(response);
    }

    private String progress() {
        try {
            return progress(serverReport());
        } catch (RuntimeException e) {
            return "report unavailable: " + e.getMessage();
        }
    }

    private String progress(JsonNode report) {
        var orders = report.path("orders");
        return String.format("orders placed %d, open %d, fills not booked %d, booked p50/p99 %.0f/%.0f ms; payments pending %d; skipped (driver saturated) %d",
                             orders.path("placed").asLong(), orders.path("nonTerminal").asLong(), orders.path("fillsNotBooked").asLong(),
                             orders.path("placedToBooked").path("p50Ms").asDouble(), orders.path("placedToBooked").path("p99Ms").asDouble(),
                             pendingPayments(report), stats.counter("skipped:driver-saturated"));
    }

    private boolean report(JsonNode server, JsonNode openCases, JsonNode missing, Map<String, Object> faultEvidence, ReconciliationBreaks.Result breaks,
                           double loadSeconds) throws IOException {
        var deadLetters = 0L;
        for (var queue : server.path("queues").properties()) {
            deadLetters += queue.getValue().path("deadLetters").asLong();
        }
        var orders = server.path("orders");
        var checks = new LinkedHashMap<String, Boolean>();
        checks.put("every order reached its outcome", orders.path("nonTerminal").asLong() == 0);
        checks.put("every fill booked", orders.path("fillsNotBooked").asLong() == 0);
        checks.put("every payment reached its outcome", pendingPayments(server) == 0);
        checks.put("no dead letters", deadLetters == 0);
        if (breaks == null) {
            checks.put("no open reconciliation case", openCases.isArray() && openCases.isEmpty());
        } else {
            // Seeded breaks must become cases; the comparison says which, and that there are no others
            checks.putAll(breaks.checks());
        }
        checks.put("no missing statement", missing.isArray() && missing.isEmpty());
        checks.put("driver never saturated", stats.counter("skipped:driver-saturated") == 0);
        var steady = outsideBursts(server);
        checks.put("booked p99 under 10 s outside bursts, and from 30 s after each", (Boolean) steady.get("passed"));
        switch (settings.fault()) {
            case DELIVERY_FAULTS -> {
                // A fault run proves nothing unless the faults happened
                for (var kind : List.of("duplicate", "missing", "null", "held")) {
                    checks.put("fault " + kind + " injected", SimulatorFaults.total(faultEvidence, kind) > 0);
                }
            }
            case WEBHOOK_OUTAGE -> {
                checks.put("webhook outage opened", faultOpened != null);
                checks.put("webhooks refused during the outage", ((Number) faultEvidence.get("refused")).longValue() > 0);
                checks.put("simulators saw the refusals", ((Number) faultEvidence.get("answered503")).longValue() > 0);
                // Deliveries the simulators gave up on can only arrive through catch-up: needs simulators/compose.outage.yml
                checks.put("simulators dead-lettered deliveries", ((Number) faultEvidence.get("dead")).longValue() > 0);
                checks.put("booked p99 under 10 s from 30 s to 2 min after the outage", (Boolean) faultEvidence.get("recovered"));
            }
            case INSTANCE_KILL -> {
                checks.put("instance went down", targetDown != null);
                checks.put("instance came back", faultClosed != null);
                checks.put("booked p99 under 10 s from 30 s to 2 min after it came back", (Boolean) faultEvidence.get("recovered"));
            }
            case SIMULATOR_RESTART -> {
                checks.put("simulator went down", targetDown != null);
                checks.put("simulator came back", faultClosed != null);
                checks.put("booked p99 under 10 s from 30 s to 2 min after it came back", (Boolean) faultEvidence.get("recovered"));
                if (settings.exchangeRestart()) {
                    // Without quotes market buys are refused and limits are not placed: the run goes on at a fraction of its rate.
                    // Measured from the later of the exchange answering and its market's next open: the restarted simulator can
                    // resume its clock at an earlier simulated time with its market closed, and a closed market quotes nothing new
                    var due = quotesDue();
                    checks.put("every instrument quoted again within 30 s of the exchange answering (or of its market opening)",
                               quotesBack != null && due != null && Duration.between(due, quotesBack).toSeconds() <= 30);
                }
            }
            case NONE, RECONCILIATION_BREAKS -> {
                // F-5's checks come from ReconciliationBreaks, above
            }
        }

        var result = new LinkedHashMap<String, Object>();
        result.put("settings", settings);
        result.put("loadSeconds", loadSeconds);
        result.put("checks", checks);
        result.put("requests", stats.summaries());
        result.put("counters", stats.counters());
        result.put("brokerage", server);
        result.put("steadyState", steady);
        result.put("storeSizes", storeSamples);
        if (!queueSamples.isEmpty()) {
            result.put("queueDepths", queueDepthSummary());
        }
        result.put("openCases", openCases);
        result.put("missingStatements", missing);
        if (faultEvidence != null) {
            result.put("faults", Map.of("fault", settings.fault(), "evidence", faultEvidence));
        }
        var directory = Path.of(settings.reportDirectory());
        Files.createDirectories(directory);
        var file = directory.resolve("load-" + settings.runToken() + ".json");
        Files.writeString(file, http.write(result));

        log("---- run %s, %.0f s of load", settings.runToken(), loadSeconds);
        stats.summaries().forEach((step, s) -> log("%-18s %7d  p50 %8.1f ms  p99 %8.1f ms  max %8.1f ms  %s", step, s.count(), s.p50Ms(), s.p99Ms(), s.maxMs(), s.outcomes()));
        log("counters: %s", stats.counters());
        log("brokerage: %s; orders by status %s; placed to filled p50/p99 %.0f/%.0f ms", progress(server), orders.path("byStatus"),
            orders.path("placedToFilled").path("p50Ms").asDouble(), orders.path("placedToFilled").path("p99Ms").asDouble());
        for (var stage : orders.path("stages").properties()) {
            log("stage %-18s p50 %8.0f ms  p99 %8.0f ms  max %8.0f ms", stage.getKey(), stage.getValue().path("p50Ms").asDouble(),
                stage.getValue().path("p99Ms").asDouble(), stage.getValue().path("maxMs").asDouble());
        }
        log("steady state: %d buckets outside bursts, %s over 10 s; burst recovery (s after its end) max %s, per burst %s; recovered by session close %s; judged by %s, bursts left to the fault check %s",
            steady.get("bucketsChecked"), steady.get("violations"), steady.get("maxRecoverySeconds"), steady.get("recoverySeconds"),
            steady.get("recoveredBySessionClose"), steady.get("judgedBy"), steady.get("excludedBursts"));
        logStoreGrowth();
        if (!queueSamples.isEmpty()) {
            @SuppressWarnings("unchecked")
            var perQueue = (Map<String, Map<String, Object>>) queueDepthSummary().get("perQueue");
            perQueue.entrySet().stream()
                    .sorted(Comparator.comparingLong((Map.Entry<String, Map<String, Object>> e) -> (Long) e.getValue().get("max")).reversed())
                    .limit(8)
                    .forEach(e -> log("queue %-48s max %6d  per burst max p50 %6d  drained (< 100) s after burst end, max %s",
                                      e.getKey(), e.getValue().get("max"), e.getValue().get("burstMaxMedian"), e.getValue().get("maxDrainSeconds")));
        }
        if (faultEvidence != null) {
            faultEvidence.forEach((key, evidence) -> log("fault %s %-24s %s", settings.fault(), key, evidence));
        }
        checks.forEach((check, passed) -> log("%s %s", passed ? "PASS" : "FAIL", check));
        log("report: %s", file.toAbsolutePath());
        return !checks.containsValue(false);
    }

    // ---- design §4's steady-state target and §5's watched stores

    /**
     * Design §4: order end to end ({@code OrderPlaced} to {@code TradeBooked}) p99 under 10 s outside the open bursts, and
     * back under it within 30 s after each. Every 10 s placement bucket with a booking is checked, except those from one
     * bucket before a burst's open to 30 s after its end - and, in a fault run, the fault window and 30 s after it, which
     * the fault's own recovery check covers. A burst's recovery is how long after its end the first bucket placed inside
     * its own session came in under 10 s again ({@link #burstRecovery}). When no bucket lies outside the bursts - a short session at a fast clock - every burst must have
     * recovered within 30 s instead, except a burst whose window or 30 s recovery overlaps the fault window and 30 s after
     * it: the fault's own recovery check judges that one, and the report lists it under {@code excludedBursts}.
     */
    private Map<String, Object> outsideBursts(JsonNode server) {
        var buckets = new ArrayList<Map.Entry<Instant, Double>>();
        for (var bucket : server.path("buckets")) {
            if (bucket.path("booked").asLong() > 0) {
                buckets.add(Map.entry(Instant.parse(bucket.path("start").asString()), bucket.path("p99BookedMs").asDouble()));
            }
        }
        return steadyState(buckets, List.copyOf(bursts), faultOpened, faultClosed);
    }

    /**
     * {@link #outsideBursts(JsonNode)} on its inputs: the placement buckets with a booking (start, p99 booked in ms) in
     * order, the bursts, and the fault window ({@code faultOpened} null without one, {@code faultClosed} null while open).
     */
    static Map<String, Object> steadyState(List<Map.Entry<Instant, Double>> buckets, List<Burst> bursts, Instant faultOpened, Instant faultClosed) {
        var violations = new ArrayList<String>();
        var checked    = 0;
        for (var bucket : buckets) {
            var start = bucket.getKey();
            var excluded = bursts.stream().anyMatch(b -> !start.isBefore(b.open().minusSeconds(10)) && start.isBefore(b.end().plusSeconds(30)))
                    || inFaultWindow(start, start, faultOpened, faultClosed);
            if (excluded) {
                continue;
            }
            checked++;
            if (bucket.getValue() >= 10_000) {
                violations.add(String.format(Locale.ROOT, "%s %.0f ms", start, bucket.getValue()));
            }
        }
        var recovery        = new ArrayList<Long>();
        var judged          = 0;
        var judgedRecovered = 0;
        var excludedBursts  = new ArrayList<String>();
        var bySessionClose  = new ArrayList<String>();
        for (var burst : bursts) {
            var outcome = burstRecovery(burst, buckets);
            if (outcome.seconds() != null) {
                recovery.add(outcome.seconds());
            }
            if (outcome.bySessionClose()) {
                bySessionClose.add(burst.open().toString());
            }
            // A burst the fault hit - its window or the 30 s it has to recover overlaps the fault window and 30 s after
            // it, as the bucket exclusion above - is the fault's recovery check's to judge, not this one's
            if (inFaultWindow(burst.open().minusSeconds(10), burst.end().plusSeconds(30), faultOpened, faultClosed)) {
                excludedBursts.add(burst.open() + " (fault window)");
                continue;
            }
            judged++;
            if (outcome.recovered()) {
                judgedRecovered++;
            }
        }
        // With trading sessions (D32) a short session can lie wholly inside its burst's exclusion - a 16 s session at
        // 1440x against a 6 s burst plus 30 s - and nothing is left outside to check. Then the target's other half
        // decides: every burst outside the fault window recovered, within the 30 s allowed. A run that measured neither -
        // no bucket outside, and no burst outside the fault window - still fails: nothing here showed a steady state
        var everyBurstRecovered = judged > 0 && judgedRecovered == judged;
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("passed", violations.isEmpty() && (checked > 0 || everyBurstRecovered));
        evidence.put("judgedBy", checked > 0 ? "buckets outside bursts"
                                             : judged > 0 ? "burst recovery (no bucket outside the bursts)"
                                                          : "nothing (no bucket outside the bursts, every burst in the fault window)");
        evidence.put("bucketsChecked", checked);
        evidence.put("violations", violations);
        evidence.put("bursts", bursts.size());
        evidence.put("excludedBursts", excludedBursts);
        evidence.put("maxRecoverySeconds", recovery.stream().mapToLong(Long::longValue).max().orElse(-1));
        evidence.put("recoverySeconds", recovery);
        evidence.put("recoveredBySessionClose", bySessionClose);
        return evidence;
    }

    /**
     * A burst's recovery, judged only by the booked buckets inside its own session - from its end to its session's close
     * (open-ended while the driver has not seen the session close). Recovered when the first of them under 10 s came
     * within 30 s of its end; and when its session closed with none of them over 10 s - none booked at all, say, because
     * the orders of the session's last seconds missed the close - since then nothing in its session shows it did not.
     * Looking past the close would judge the burst by a bucket of the next session, possibly a weekend later.
     */
    static BurstRecovery burstRecovery(Burst burst, List<Map.Entry<Instant, Double>> buckets) {
        var inSession = buckets.stream()
                               .filter(b -> !b.getKey().isBefore(burst.end()) && (burst.sessionClose() == null || b.getKey().isBefore(burst.sessionClose())))
                               .toList();
        var seconds = inSession.stream()
                               .filter(b -> b.getValue() < 10_000)
                               .findFirst()
                               .map(b -> Duration.between(burst.end(), b.getKey()).toSeconds())
                               .orElse(null);
        if (seconds != null) {
            return new BurstRecovery(seconds, seconds <= 30, false);
        }
        var bySessionClose = burst.sessionClose() != null && inSession.stream().noneMatch(b -> b.getValue() >= 10_000);
        return new BurstRecovery(null, bySessionClose, bySessionClose);
    }

    /**
     * Whether {@code [from, to)} overlaps the fault window from 10 s before it opened to 30 s after it closed - open-ended
     * while it has not closed. False without a fault.
     */
    private static boolean inFaultWindow(Instant from, Instant to, Instant faultOpened, Instant faultClosed) {
        if (faultOpened == null) {
            return false;
        }
        var windowStart = faultOpened.minusSeconds(10);
        return !to.isBefore(windowStart) && (faultClosed == null || from.isBefore(faultClosed.plusSeconds(30)));
    }

    /**
     * Design §5: samples the stores at the start, every {@code store-sample-every-days} closes and at the end, so growth
     * across the run shows. Judging "grows without bound" is left to the reader - the report gives the series; a sample that
     * fails is counted, not fatal.
     */
    private void sampleStores(String label) {
        var response = http.operatorGet("STORES", base() + "/api/admin/load-report/store-sizes");
        if (!response.ok()) {
            stats.count("store-sample-failed");
            log("store sample %s failed: %s", label, response);
            return;
        }
        var sample = new LinkedHashMap<String, Object>();
        sample.put("label", label);
        sample.put("sizes", http.json(response));
        storeSamples.add(sample);
        var sizes = (JsonNode) sample.get("sizes");
        log("stores at %s: database %s, slot WAL %s", label, megabytes(sizes.path("databaseBytes").asLong()), sizes.path("slotRetainedWalBytes"));
    }

    private void sampleQueues() {
        try {
            var response = http.operatorGet("QUEUES", base() + "/api/admin/load-report/queue-depths");
            if (response.ok()) {
                queueSamples.add(Map.entry(Instant.now(), http.json(response)));
            } else {
                stats.count("queue-sample-failed");
            }
        } catch (RuntimeException e) {
            stats.count("queue-sample-failed"); // never let a failed sample cancel the schedule
        }
    }

    /**
     * Per queue: its deepest sample, the median of each burst's deepest (open to 30 s after its end), and how long after
     * a burst's end it took to get under 100 queued again; plus the raw series.
     */
    private Map<String, Object> queueDepthSummary() {
        var names = new TreeSet<String>();
        queueSamples.forEach(sample -> sample.getValue().properties().forEach(p -> names.add(p.getKey())));
        var perQueue = new LinkedHashMap<String, Map<String, Object>>();
        for (var name : names) {
            var max = queueSamples.stream().mapToLong(sample -> sample.getValue().path(name).asLong()).max().orElse(0);
            var burstMaxes = new ArrayList<Long>();
            var drains = new ArrayList<Long>();
            for (var burst : bursts) {
                var windowEnd = burst.end().plusSeconds(30);
                burstMaxes.add(queueSamples.stream().filter(sample -> !sample.getKey().isBefore(burst.open()) && sample.getKey().isBefore(windowEnd))
                                           .mapToLong(sample -> sample.getValue().path(name).asLong()).max().orElse(0));
                queueSamples.stream().filter(sample -> !sample.getKey().isBefore(burst.end()) && sample.getValue().path(name).asLong() < 100)
                            .findFirst().ifPresent(sample -> drains.add(Duration.between(burst.end(), sample.getKey()).toSeconds()));
            }
            Collections.sort(burstMaxes);
            var summary = new LinkedHashMap<String, Object>();
            summary.put("max", max);
            summary.put("burstMaxMedian", burstMaxes.isEmpty() ? 0L : burstMaxes.get(burstMaxes.size() / 2));
            summary.put("maxDrainSeconds", drains.stream().mapToLong(Long::longValue).max().orElse(-1));
            summary.put("burstMaxes", burstMaxes);
            perQueue.put(name, summary);
        }
        var series = new ArrayList<Map<String, Object>>();
        queueSamples.forEach(sample -> series.add(Map.of("at", sample.getKey().toString(), "depths", sample.getValue())));
        var result = new LinkedHashMap<String, Object>();
        result.put("perQueue", perQueue);
        result.put("series", series);
        return result;
    }

    private void logStoreGrowth() {
        if (storeSamples.size() < 2) {
            return;
        }
        var first = (JsonNode) storeSamples.getFirst().get("sizes");
        var last  = (JsonNode) storeSamples.getLast().get("sizes");
        var before = new HashMap<String, long[]>();
        for (var table : first.path("tables")) {
            before.put(table.path("table").asString(), new long[]{table.path("rows").asLong(), table.path("bytes").asLong()});
        }
        var growth = new ArrayList<String[]>();
        var deltas = new ArrayList<Map.Entry<String, Long>>();
        for (var table : last.path("tables")) {
            var name  = table.path("table").asString();
            var was   = before.getOrDefault(name, new long[2]);
            deltas.add(Map.entry(name, table.path("bytes").asLong() - was[1]));
            growth.add(new String[]{name, Long.toString(was[0]), Long.toString(table.path("rows").asLong()), Long.toString(was[1]), Long.toString(table.path("bytes").asLong())});
        }
        deltas.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        var days = Math.max(1, settings.businessDays());
        log("stores: database %s -> %s over %d business days", megabytes(first.path("databaseBytes").asLong()), megabytes(last.path("databaseBytes").asLong()), days);
        for (var delta : deltas.subList(0, Math.min(15, deltas.size()))) {
            var row = growth.stream().filter(g -> g[0].equals(delta.getKey())).findFirst().orElseThrow();
            log("store %-48s rows %10s -> %10s  size %10s -> %10s  (+%s per business day)", row[0], row[1], row[2],
                megabytes(Long.parseLong(row[3])), megabytes(Long.parseLong(row[4])), megabytes(delta.getValue() / days));
        }
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1_048_576.0);
    }

    // ---- F-2, the webhook outage

    private void openWebhookOutage() {
        faultOpened = Instant.now();
        faultClosed = faultOpened.plus(settings.faultDuration());
        for (var baseUrl : settings.baseUrls()) {
            var opened = http.operatorPost("FAULTS", baseUrl + "/api/admin/webhook-outage?seconds=" + settings.faultDuration().toSeconds(), Map.of());
            if (!opened.ok()) {
                log("could not open the webhook outage on %s: %s", baseUrl, opened);
            }
        }
        log("fault window open (F-2): every instance answers its webhooks 503 for %d s; %s", settings.faultDuration().toSeconds(), progress());
    }

    /**
     * The window, what the instances refused, the simulators' side of it per subscription (attempts by the status we
     * answered, deliveries delivered / dead / pending), and the recovery: the placement buckets' booked p99 from the
     * window's opening, and whether every bucket placed from 30 s to 2 minutes after it closed booked its p99 under 10 s
     * (design §10.2: back under 10 s within 30 s of the window closing).
     */
    private Map<String, Object> webhookOutageEvidence(JsonNode server) {
        var subscriptions = faults.evidence();
        var evidence      = new LinkedHashMap<String, Object>();
        evidence.put("window", faultOpened == null ? "never opened" : faultOpened + " - " + faultClosed);
        var refused = 0L;
        for (var baseUrl : settings.baseUrls()) {
            refused += http.json(http.operatorGet("FAULTS", baseUrl + "/api/admin/webhook-outage")).path("refused").asLong();
        }
        evidence.put("refused", refused);
        evidence.put("answered503", SimulatorFaults.totalAnswered(subscriptions, "503"));
        evidence.put("dead", SimulatorFaults.totalDead(subscriptions));
        recovery(server, evidence);
        evidence.put("subscriptions", subscriptions);
        return evidence;
    }

    // ---- F-4, a simulator restarted

    /**
     * Only announces the window: {@code run-faults.sh} restarts the container on this line (design §10.4, Q-9). A
     * watcher times the outage from the simulator's {@code /health} and closes the window once it answers again.
     */
    private void openSimulatorRestart() {
        faultOpened = Instant.now();
        var health = (settings.faultTarget().equals("exchange") ? settings.exchangeUrl() : settings.gatewayUrl()) + "/health";
        log("fault window open (F-4 %s): restart the %s now; %s", settings.faultTarget(), settings.faultTarget(), progress());
        watchOutage(settings.faultTarget(), health, settings.exchangeRestart());
    }

    /**
     * Times an outage the run script causes (F-3, F-4) from a health endpoint, polled every 200 ms: {@code targetDown}
     * at the first failed answer, {@code faultClosed} - the window's end - at the first good one after it. With
     * {@code watchClock} (F-4 on the exchange) it also reads the exchange's clock at every poll before it goes down and
     * once after it comes back ({@link #readClockAfterRestart}).
     */
    private void watchOutage(String what, String health, boolean watchClock) {
        Thread.ofPlatform().daemon().name("load-driver-outage-watch").start(() -> {
            var deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
            while (System.nanoTime() < deadline) {
                var up = http.plainGet("FAULT_HEALTH", health).ok();
                if (up && targetDown == null && watchClock) {
                    var reading = exchangeClock();
                    if (reading != null) {
                        clockBeforeStop = reading;
                    }
                }
                if (!up && targetDown == null) {
                    targetDown = Instant.now();
                    log("fault %s: the %s stopped answering", settings.fault(), what);
                } else if (up && targetDown != null) {
                    faultClosed = Instant.now();
                    log("fault %s: the %s answers again after %.1f s", settings.fault(), what, Duration.between(targetDown, faultClosed).toMillis() / 1000.0);
                    if (watchClock) {
                        readClockAfterRestart();
                    }
                    return;
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
            log("fault %s: the %s did not %s within 5 minutes", settings.fault(), what, targetDown == null ? "go down" : "come back");
        });
    }

    /**
     * Reads the exchange's clock once it answers again (retrying for up to 10 s: its API can lag its health), and logs a
     * rewind - a simulated time before the last one read before the stop.
     */
    private void readClockAfterRestart() {
        var until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (clockAfterRestart == null && System.nanoTime() < until) {
            clockAfterRestart = exchangeClock();
            if (clockAfterRestart == null) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
        var before = clockBeforeStop;
        var after  = clockAfterRestart;
        if (after == null) {
            log("fault F-4: could not read the exchange's clock after it came back");
        } else if (before != null && after.now().isBefore(before.now())) {
            var rewound = Duration.between(after.now(), before.now()).toMillis() / 1000.0;
            log("fault F-4: the exchange's clock REWOUND: it resumed at %s, %.0f simulated s (%.1f real s at speed %.0f) before the %s it showed before the stop",
                after.now(), rewound, rewound / after.speed(), after.speed(), before.now());
        } else {
            log("fault F-4: the exchange's clock resumed at %s (last read before the stop: %s)", after.now(), before == null ? "never" : before.now());
        }
    }

    /**
     * The restart's times, and the recovery from the moment the simulator answered again. F-4 on the exchange adds its
     * clock across the restart and from when its quotes were due again ({@link #quotesDue()}).
     */
    private Map<String, Object> restartEvidence(JsonNode server) {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("target", settings.fault() == Fault.INSTANCE_KILL ? "instance " + settings.faultInstance() + " of " + settings.baseUrls().size() : settings.faultTarget());
        evidence.put("placementsRetried", stats.counter("placement-retried:no-answer"));
        evidence.put("skippedInWindow", stats.counter("skipped:driver-saturated-in-fault-window"));
        evidence.put("windowOpened", String.valueOf(faultOpened));
        evidence.put("down", String.valueOf(targetDown));
        evidence.put("up", String.valueOf(faultClosed));
        evidence.put("downSeconds", targetDown == null || faultClosed == null ? -1 : Duration.between(targetDown, faultClosed).toMillis() / 1000.0);
        evidence.put("quotesBack", String.valueOf(quotesBack));
        if (settings.exchangeRestart()) {
            var before  = clockBeforeStop;
            var after   = clockAfterRestart;
            var rewound = before != null && after != null && after.now().isBefore(before.now());
            var nextOpen = after == null ? null : nextTradingOpen(after.now(), calendarZone, cutoffs, settings.session());
            var due     = quotesDue();
            evidence.put("clockBeforeStop", before == null ? "never read" : before.now() + " (read at " + before.readAt() + ")");
            evidence.put("clockAfterRestart", after == null ? "never read" : after.now() + " (read at " + after.readAt() + ")");
            evidence.put("clockRewound", rewound);
            evidence.put("clockRewoundSimulatedSeconds", rewound ? Duration.between(after.now(), before.now()).toSeconds() : 0);
            evidence.put("marketOpenAtRestart", after != null && after.now().equals(nextOpen));
            evidence.put("nextMarketOpen", String.valueOf(nextOpen));
            evidence.put("quotesDueFrom", String.valueOf(due));
            evidence.put("quotesBackSecondsAfterDue", quotesBack == null || due == null ? -1 : Duration.between(due, quotesBack).toMillis() / 1000.0);
        }
        recovery(server, evidence);
        return evidence;
    }

    /**
     * F-4 on the exchange: from when every instrument must be quoted again ({@link #quotesDueFrom}), or {@code null}
     * when the exchange never answered again.
     */
    private Instant quotesDue() {
        if (faultClosed == null) {
            return null;
        }
        var after = clockAfterRestart;
        return quotesDueFrom(faultClosed, after, after == null ? null : nextTradingOpen(after.now(), calendarZone, cutoffs, settings.session()));
    }

    /**
     * Design §10.2's recovery: the placement buckets' booked p99 from the window's opening to 2 minutes after it closed,
     * and {@code recovered} - every bucket placed from 30 s to 2 minutes after the close booked its p99 under 10 s.
     */
    private void recovery(JsonNode server, Map<String, Object> evidence) {
        var recovered = faultOpened != null && faultClosed != null;
        var curve     = new ArrayList<String>();
        if (recovered) {
            var recoveredFrom = faultClosed.plusSeconds(30);
            for (var bucket : server.path("buckets")) {
                var start = Instant.parse(bucket.path("start").asString());
                var p99   = bucket.path("p99BookedMs").asDouble();
                if (start.isBefore(faultOpened.minusSeconds(10)) || start.isAfter(faultClosed.plusSeconds(120))) {
                    continue;
                }
                curve.add(String.format(Locale.ROOT, "%s %.0f ms", start, p99));
                if (!start.isBefore(recoveredFrom) && p99 >= 10_000) {
                    recovered = false;
                }
            }
        }
        evidence.put("recovered", recovered);
        evidence.put("bookedP99Curve", curve);
    }

    // ---- helpers

    private String base() {
        return settings.baseUrls().getFirst();
    }

    private static Map<String, Object> usd(BigDecimal amount) {
        return Map.of("amount", amount, "currency", "USD");
    }

    private static BigDecimal cents(double amount) {
        return BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP);
    }

    private static long number(JsonNode node) {
        return node.isNumber() ? node.asLong() : node.path("value").asLong(0);
    }

    private static void log(String format, Object... args) {
        System.out.printf("%s %s%n", LocalTime.now().withNano(0), String.format(format, args));
    }
}
