# Running the trading demo - a guide

How to start the demo, what each page is for, and how to show or test each part of it: a trading day played at any
time of day, the customer's side, background traffic, two instances, the framework underneath, and the durable
workflows engine. For how the demo
is built, see [`../README.md`](../README.md) and the module's `CLAUDE.md`; for why, [`EXPANSION_PLAN.md`](EXPANSION_PLAN.md).

---

## 1. Before the first start

- **JDK 25** and **Docker** (Docker Desktop on macOS). The run scripts default `JAVA_HOME` to the devcontainer's JDK; on
  a Mac, `export JAVA_HOME=$(/usr/libexec/java_home -v 25)` first.
- **The simulator images**, `exchange-simulator:dev` and `payment-gateway:dev`, built from the simulators' own
  repository. Nothing in this repository builds them; without them only the `simulators`-free mode runs.
- **The Essentials modules installed in your local Maven repository.** The run scripts start the demo offline (`-o`)
  against `~/.m2`, so build once from the repository root, and again after pulling library changes:

  ```bash
  ./mvnw -DskipTests install -pl examples/essentials-trading-demo -am
  ```

Everything below is run from `examples/essentials-trading-demo`.

## 2. Start, stop, reset

| | |
|---|---|
| `./run-instance.sh 1 simulators` | Instance 1 on [localhost:8080](http://localhost:8080), with PostgreSQL, the exchange and the payment gateway |
| `./run-instance.sh 2 simulators` | A second instance on [localhost:8081](http://localhost:8081), in another terminal (optional) |
| `./run-instance.sh 1 observability,simulators` | Also Grafana ([localhost:3000](http://localhost:3000)), Prometheus, Tempo, Loki |
| `./stop-instances.sh` | Stops the instances, the load driver and the containers; **keeps the data** |
| `./stop-instances.sh --apps` | Stops only the instances and the load driver |
| `./reset-stack.sh` | **Deletes** the database and both simulators' state, together - a fresh start |

- **Reset the database and the simulators together, always with `reset-stack.sh`.** The simulators remember every
  order and payment; a new database next to simulators that remember an earlier run receives that run's fills as
  orders it never had (dead letters, "unknown order" warnings). The demo warns once at startup when it sees this.
  All three live in named volumes (`postgres-data`, `exchange-data`, `gateway-data`), kept and removed together.
- The exchange's clock starts on **Monday 2030-01-07, 08:00 New York**, at 1440x - a business day per real minute -
  from the moment the containers start.

## 3. Who logs in where

| Page | Who | What it is |
|---|---|---|
| [`/ops`](http://localhost:8080/ops) | `operator@demo.local` / `operator-demo-password` | Demo control: the exchange's clock, background traffic, the system at a glance |
| [`/app`](http://localhost:8080/app) | `alice@demo.local` / `alice-demo-password` | The customer UI: Portfolio, Trade, Funding. Alice starts with `ACC-ALICE-1`, 100 000 USD |
| [`/essentials/admin`](http://localhost:8080/essentials/admin) | operator | The framework: queues and dead letters, subscriptions, fenced locks, closing books, snapshots, CDC |

Each instance has its own session cookie, so one browser can be logged in to both instances at once. Use separate
browser profiles (or a private window) to be operator and Alice side by side.

## 4. What to show, and what to look at

### 4.1 Play a trading day, at any time of day

The exchange's clock is the system's business time; `/ops` moves it forward (never back).

1. On `/ops`, **Pause**, choose **60x** (an exchange hour per real minute), **Skip to the next open**. The clock stops
   at 09:25 New York.
2. Open Alice's **Trade** page: the ticket says *Market closed* and will not place an order.
3. **Resume**. At 09:30 the market opens: Alice's ticket switches to *Market open*. Place a market buy and watch the
   order's row go *placed - submitted - filled*; her Portfolio shows the position and the cash held, then booked.
4. **Skip to the next close** (15:55). At 16:00 the exchange stops taking orders; a DAY order still open expires.
5. **Advance 1 business day**. The page plays the close and stops before the next open. What happened at the close:
   - the account's books roll into the next business day the next time it changes - Alice's **activity** shows
     *Books closed*, and the account's closing-books generations in the admin console gain one;
   - the day's trades settle the next business day (Portfolio: pending turns settled);
   - deposits due clear; withdrawals complete;
   - the clearinghouse's and the bank's statements arrive and are reconciled (`GET /api/admin/reconciliation/...`).

At **1440x** a whole trading session lasts 16 real seconds - good for showing many days, too fast to follow one.

### 4.2 The customer's side

On `/app` as Alice: **Funding** - link a bank account (pre-linked for Alice), deposit, withdraw, and watch each
payment's status move (*requested - initiated - completed*). **Trade** - market and limit orders, cancel an open limit
order. **Portfolio** - cash buckets (settled, pending, held), buying power, positions and their value at the latest
closing prices.

### 4.3 Background traffic

On `/ops`, **Start** runs 20 simulated customers (`BG-<instance>-<n>`) using the same commands as Alice: buys, sells,
resting limit orders and cancels while the market is open, deposits and withdrawals all business day.

- The rate is per **exchange** minute, so it follows the clock: 2 (the default) is 2 orders a real second at 60x and
  48 at 1440x. An instance caps it at 10 real orders a second (`trading-demo.demo-control.max-orders-per-second`); the
  page says when the cap applies. Two instances at a high rate make a laptop work hard - stay low.
- **Fire a burst**: four times the rate for 15 exchange minutes, like the rush at the open.
- What to watch: *Sent / Outcomes in the last minute* on `/ops`; the **System at a glance** counts; in the admin
  console, the queues' throughput and the subscriptions' progress.

### 4.4 Two instances

Start `./run-instance.sh 2 simulators` beside instance 1.

- **Fenced locks spread over the instances**: `/ops` - *System at a glance - Fenced locks* shows how many each holds.
  A second instance gets its share one lock at a time, about every 10 s; it settles within ~5 minutes.
- **A crash**: stop one instance (Ctrl-C, or `kill -9` its JVM for a hard crash). Its locks move to the survivor;
  the queues' units too. Nothing is lost: every order still reaches its outcome.
- Queue work is shared by both instances whatever the locks: the admin console's shard-owned queues show the
  owners per queue.

### 4.5 The framework underneath

In the admin console (`/essentials/admin`), with traffic running:

- **Shard-owned queues** - every inbox and view queue, their depth, owners and **dead letters** (each with the error
  that parked it; resurrect or delete). The order flow's inboxes are `Inbox:ExchangeOrderRouter`,
  `Inbox:OrderLedgerProcessor`, `Inbox:Orders:ExchangeReports`.
- **Subscriptions** - each event processor's position in its event stream.
- **Closing books** - `Accounts` generations: one per business day an account was touched.
- **CDC** - the replication slot and what it delivers. CDC carries new events to the subscriptions; it can be swapped
  for polling (§6).

### 4.6 Measure

`./run-load.sh` is a separate load driver: customers in HTTP sessions, a burst at each open, a pass/fail report at the
end (`target/load-driver/load-<run>.json`). Defaults: 200 customers, 10 orders/s, 5 business days. Settings:
`LoadDriverSettings`. Run it on a fresh stack (`reset-stack.sh` first), without background traffic, and measure
with plain instances, not with the observability stack attached.

## 5. Testing the workflow engine

With the `workflows` profile the order flow runs on the durable workflows engine. Its own notes:
[`_durable_workflows/CLAUDE.md`](../src/main/java/dk/trustworks/essentials/examples/trading/_durable_workflows/CLAUDE.md)
(the upgrade, the failure actions, the tests) and
[`orders/CLAUDE.md`](../src/main/java/dk/trustworks/essentials/examples/trading/orders/CLAUDE.md) (the order flow).

### 5.1 Start it

```bash
./run-instance.sh 1 simulators,event-log,workflows
```

`workflows` needs `event-log` (the new engine). Two workflow types then run:

- **`OrderExecution`** - one instance per placed order, workflow id = order id. It does the work the processors
  `ExchangeOrderRouter` and `OrderLedgerProcessor` do without the profile (those two are not started): it submits the
  order to the exchange, cancels it there when the customer or the end of the day asks, books each fill on the account
  and releases what is left of the hold once the order has closed.
- **`OrderLifecycle`** (E2) - a second workflow per order whose steps are stubs that only write a journal row. It is
  there for phase 11's performance gate and for the upgrade walkthrough (§5.3); it does not touch the real order.

### 5.2 A tour of the console

Place orders from [`/app`](http://localhost:8080/app) as `alice@demo.local` / `alice-demo-password`, or start
background traffic on [`/ops`](http://localhost:8080/ops). Then open the admin console
[`/essentials/admin`](http://localhost:8080/essentials/admin) as `operator@demo.local` / `operator-demo-password`,
page **Workflows**:

- **Instances** lists the workflow instances. Filter by **Type** (`OrderExecution` or `OrderLifecycle`) and by the
  status chips (`WAITING_TIMER` / `WAITING_SIGNAL` for running ones; `COMPLETED`, `FAILED`, ...). The workflow id is
  the order id, so an order from Alice's Trade page can be found directly.
- Click an instance to open its detail: its **timeline** (each step with its attempts and last error, a given-up step
  as `ActivityFailed`, an upgrade as `WorkflowUpgraded`) and the actions for it (*Retry step now*, *Cancel…*,
  *Shadow run…*).

### 5.3 Upgrade a running workflow

Versions 1 and 2 of `OrderLifecycle` are both registered, and new orders start on version 1, so there are always
instances to upgrade. In short: pick a running `OrderLifecycle` instance and *Shadow run…* it against version 2 (an
in-memory preview, writes nothing); *Check upgrade…* on the v1 row of *Running per version* (a dry run: which
instances would be upgraded, refused or retried later, writes nothing); then *Upgrade all…*, after which the counts
move to v2 and an instance's timeline shows `WorkflowUpgraded`. Both take 500 instances at a time and offer to continue
while more are left. An instance waits only about a minute for its
business-day close, so be quick. Step by step:
["Try an upgrade"](../src/main/java/dk/trustworks/essentials/examples/trading/_durable_workflows/CLAUDE.md#try-an-upgrade).

### 5.4 Failure actions under faults

`run-faults.sh` runs a fault under the load driver on a database (`trading_faults`) and simulators of its own; the
demo's own database is not touched. `EXTRA_PROFILES` adds the workflow profiles, so the fault reaches
`OrderExecution`'s steps. Its instance listens on port 8080; open *Workflows*, Type `OrderExecution`, while it runs.

```bash
EXTRA_PROFILES=event-log,workflows ./run-faults.sh F-4 --fault-target=exchange                       # exchange restarted
EXTRA_PROFILES=event-log,workflows ./run-faults.sh F-4 --fault-target=exchange --fault-duration=PT30S # held down 30 s
EXTRA_PROFILES=event-log,workflows ./run-faults.sh F-3                                               # instance kill -9
```

| Fault | What you see | Action |
|---|---|---|
| F-4, exchange down | Step `submit` of a `LIMIT` order with attempts > 1, the last error (`ExchangeUnavailableException`) and the next attempt's time | *Retry step now* once the exchange is back: the next attempt runs at once instead of after its back-off (2 s doubling to 30 s) |
| F-4, a `MARKET` order | Rejected `EXCHANGE_UNAVAILABLE` after its short budget (4 attempts, about 1.75 s), hold released, instance `COMPLETED` | None - a late market order would fill at a price the customer never saw |
| F-4, exchange back with its market closed | The retried `submit` completes, the exchange rejects the order `MARKET_CLOSED`, hold released, instance `COMPLETED` | None - the customer places it again when the market is open |
| F-3 | An attempt that was running when the process died is retried once its lease (1 min) runs out | *Retry step now* to skip the wait |

A `MARKET` order is rejected before you can press anything, so **to try *Retry step now*, place a `LIMIT` order
while the exchange is down**. The full table (cancels, `FAILED`, F-1 and F-2):
["Try the failure actions"](../src/main/java/dk/trustworks/essentials/examples/trading/_durable_workflows/CLAUDE.md#try-the-failure-actions).

**What real runs have shown** (F-4 on the exchange, 2026-12-25 and 2026-12-26): `LIMIT` orders' `submit` steps
retried across the outage; `MARKET` orders were rejected `EXCHANGE_UNAVAILABLE` after the ~1.75 s budget; and because
the restarted exchange simulator resumed its clock at an earlier simulated time (its last stored event, the previous
evening) with its market closed, the retried `LIMIT` orders were rejected `MARKET_CLOSED`. All 30 638 `OrderExecution`
instances ended `COMPLETED` (none in any other status), the `wf:OrderExecution` queue had 0 dead letters, and all 12 of the driver's checks passed.
**Not yet seen in a run:** an instance ending `FAILED`, *Upgrade all* listing an instance under *Try again later*
(an attempt in flight), and a cancel giving up after its 10 attempts (it needs the exchange down for about 8.5 minutes
with cancels pending).

### 5.5 Reading a fault run's results

With `EXTRA_PROFILES=...workflows`, `run-faults.sh` waits 200 s after the driver (`WORKFLOWS_SETTLE_WAIT`) for the
last settlements, then logs three lines:

- `workflows: instances by status: ...` - a count per workflow type and status. Under a healthy run every
  `OrderExecution` is `COMPLETED`; one still `WAITING_SIGNAL` belongs to an order that is still open.
- `workflows: stuck (not ended): N` - `OrderLifecycle` instances not `COMPLETED`, `FAILED` or `TERMINATED`; should be 0.
- `workflows: dead letters: ...` - dead letters per queue, for `wf:OrderExecution`, `wf:OrderLifecycle` and the
  baseline's `wfgate-baseline`; should all be 0.

The driver's report is `target/load-driver/load-<run>.json`; the script's last line names it. Two fields worth reading:
`brokerage.orders.stages.placedToSubmitted` (latency from an order being placed to it being recorded as submitted to the
exchange - where the outage shows) and, for F-4 on the exchange, `faults.evidence.clockRewound` (`true` when the restarted exchange came
back at an earlier simulated time; `clockRewoundSimulatedSeconds` says how much). The driver also logs
`the exchange's clock REWOUND: ...` when that happens.

To change a `trading-demo.*` setting for a fault run, which starts the instance with plain `java`, pass a system
property: `JAVA_TOOL_OPTIONS="-Dtrading-demo.orders.execution-workflow.submit-attempts=4" ./run-faults.sh F-4`. An
environment variable works too, but its prefix is `TRADINGDEMO_`, not `TRADING_DEMO_`
(`TRADINGDEMO_ORDERS_EXECUTIONWORKFLOW_SUBMITATTEMPTS`); a variable spelled `TRADING_DEMO_...` is silently ignored.

### 5.6 Automated tests

The demo's integration tests are opt-in (`-Ddemo.its`) and need Docker. One class at a time:

```bash
mvn test -pl :essentials-trading-demo -Dtest=OrderExecutionTest      # unit: the OrderExecution definition
mvn verify -pl :essentials-trading-demo -Ddemo.its -Dit.test=OrderWorkflowsIT -Dfailsafe.failIfNoSpecifiedTests=false
mvn verify -pl :essentials-trading-demo -Ddemo.its -Dit.test=OrderExecutionIT -Dfailsafe.failIfNoSpecifiedTests=false
mvn verify -pl :essentials-trading-demo -Ddemo.its -Dit.test=OrderLifecycleUpgradeIT -Dfailsafe.failIfNoSpecifiedTests=false
```

- `OrderExecutionTest` - the workflow definition, through `ShadowRun`; no Docker.
- `OrderWorkflowsIT` - smoke test under `event-log,workflows`: E2's steps run, the workflows admin API answers and the
  console has its *Workflows* entry.
- `OrderExecutionIT` - `OrderExecution` against the stub exchange: a filled buy, a customer cancel, and an unreachable
  exchange for a limit and a market order.
- `OrderLifecycleUpgradeIT` - §5.3 through the API: check, shadow preview, nothing written, *Upgrade all* agreeing with
  the check, and the upgraded orders finishing on v2.

The performance gate (E2 against a hand-written baseline, then timer lateness with 200 000 waiting workflows) is a
separate opt-in; it logs its numbers as `GATE ...` lines, and `-Dloadtest.skip=true` skips it:

```bash
mvn verify -pl :essentials-trading-demo -Ddemo.its -Dbenchmark.run=true \
  -Dit.test=WorkflowPerformanceGateIT -Dfailsafe.failIfNoSpecifiedTests=false
# sizes (the defaults): -Dworkflows.gate.burst=5000 -Dworkflows.gate.rounds=2 -Dworkflows.gate.waiting=200000 -Dworkflows.gate.probes=2000
```

## 6. Polling instead of CDC

The demo delivers new events to its subscriptions over CDC (PostgreSQL logical replication). To run it on polling:

```bash
ESSENTIALS_EVENTSTORE_CDC_ENABLED=false ./run-instance.sh 1 simulators
# polling woken by PostgreSQL NOTIFY on every insert:
ESSENTIALS_EVENTSTORE_CDC_ENABLED=false ESSENTIALS_EVENTSTORE_SUBSCRIPTION_MANAGER_NOTIFY_POLLING_ENABLED=true \
  ./run-instance.sh 1 simulators
```

Use the same mode on every instance, and `reset-stack.sh` between modes. Measured comparison: §8.

## 7. When something looks wrong

| You see | Why | Do |
|---|---|---|
| "This database is new, but the exchange ... remember(s) an earlier run" | The database was reset without the simulators | `./stop-instances.sh`, `./reset-stack.sh` |
| "unknown order" warnings, dead letters in `Inbox:Orders:ExchangeReports` and `Settlement:Reports` | Same: fills for orders this database never had | Reset as above |
| Background traffic orders `REJECTED MARKET_CLOSED` | The market closed; the traffic stops 10 exchange minutes before | Normal near the close |
| "Fell more than 100 events behind the CDC bus N time(s)" (INFO, at most once a minute) | The exchange settles a day's trades at one instant; a subscription catches up from the database in milliseconds | Nothing |
| The machine runs hot | Too much traffic, or two instances at 1440x | Lower the rate, a slower clock, one instance |
| `reset-stack.sh` refuses | An instance or the load driver still runs | `./stop-instances.sh` first |

## 8. Polling or CDC - measured

2026-11-04, devcontainer (8 cores shared by PostgreSQL, the simulators, the instance and the driver), one instance,
`./run-load.sh` defaults (200 customers, 10 orders/s with 40/s at the open, 5 business days with trading sessions:
~1 670 orders), a fresh stack per mode, one run each. Every correctness check passed in all three.

| | CDC (the demo's default) | Polling, every 200 ms | Polling woken by NOTIFY |
|---|---|---|---|
| Placed to booked, p50 / p99 | **151 / 271 ms** | 297 / 1 573 ms | 312 / 1 228 ms |
| Placed to submitted, p99 | 146 ms | 1 501 ms | 742 ms |
| Filled to booked, p99 | 136 ms | 349 ms | 446 ms |
| SQL statements / their database time | 824 000 / 11.6 s | 784 000 / 11.5 s | **1 553 000 / 49.7 s** |
| Database CPU, median / p95 (5 s samples) | 7 / 44 % | 8 / 57 % | 9 / 107 % |
| Application CPU, median / p95 | 10 / 80 % | 10 / 110 % | 10 / 130 % |

- **CDC is the fastest and the cheapest here.** An order passes three processors (the router, the reports' inbox, the
  ledger); on polling each hop waits for its subscription's next poll, which is where the p99 goes.
- **NOTIFY wakes every subscription of the aggregate type on every insert.** Each wake-up is a poll whether or not
  that subscription has anything to do, so at this load it doubled the statements and quadrupled the database time
  without beating plain polling's median. It pays off where events are rare and a 200 ms poll would be wasted.
- At this low load the three are within the instance's capacity; a heavier profile (`--orders-per-second`,
  `--burst-orders-per-second`) would separate them further. One run each: treat differences under ~20 % as noise.
