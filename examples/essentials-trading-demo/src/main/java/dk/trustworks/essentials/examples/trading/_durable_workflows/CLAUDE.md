# `_durable_workflows` — not a slice

Phase 11 of `docs/archive/durable-workflows-implementation-plan.md` (the performance gate): E2, the order lifecycle, on the
durable workflows engine, beside a hand-written reactor-plus-queue baseline doing the same steps. `_`-prefixed, outside
slice enumeration like `_demo_harness/`. Every bean carries `@WorkflowGate`: built only with `trading-demo.engine=event-log`
and `essentials.workflows.enabled=true`, i.e. profiles `event-log,workflows` (`application-workflows.yml`).
Same profiles also hand the **real** order flow to `OrderExecution` (`orders/external_systems/exchange`, own docs in
`orders/CLAUDE.md`), a slice-owned workflow, not part of the gate: its activities call the real exchange and ledger.
Console page *Workflows* (`/essentials/admin`, operator) from the `-durable-workflows-admin(-ui)` starters: inert
without those profiles (API conditional on `EventLogDurableWorkflows` bean). `OrderWorkflowsIT` asserts API + nav entry.

| Class | What |
|---|---|
| `e2/OrderLifecycle`, `e2/OrderLifecycleV2`, `e2/OrderLifecycleV1ToV2`, `e2/TradingMessages` | **Copy** of the module's E2 spec (`components/durable-workflows` test sources, package `...workflows.examples.trading`). Module must not depend on the demo: change the spec first, then copy. Module's spec + `TradingShadowTest` + `TradingUpgradeTest` stay there. V2 = same lifecycle, step `submit` renamed `submit-to-exchange` and timer `day-close` renamed `business-day-close`; `OrderLifecycleV1ToV2` (the copy adds `@WorkflowGate @Component`) is the upgrade bean |
| `e2/TradingActivities` | Transactional stub activities; each writes one `StepJournal` row. Submit self-fills a `GATE-` order after commit |
| `e2/E2OrderProcesses` | E2 side: workflow id = order id. Starts on `trading-demo.workflows.start-version` (default 1), not by class: a start by class takes the highest registered version, 2 |
| `baseline/BaselineOrderProcesses`, `baseline/OrderProcessHandlers` | Baseline side, no durable-workflows type: state row `wfgate_baseline_orders` locked `FOR UPDATE`, one message per step on queue `wfgate-baseline`, timers as delayed messages, cancel = flag |
| `OrderProcesses` | Side SPI: `start`, `fill`, `owns` |
| `GateModes` | Runtime switch E2/BASELINE/OFF (`trading-demo.workflows.mode`) + compressed business clock (`day-close-after`, `settlement-after`) |
| `OrderWorkflowFeed` | `EventLogInboxProcessor` on `Orders`: `OrderPlaced` starts a process on the current side, `OrderFilled` signals the side that owns the order |
| `StepJournal` | `wfgate_steps(order_id, mode, step, at clock_timestamp())`, both sides, in the step's transaction |
| `GateMeasurements` | Burst runner + SQL stats (throughput, step-to-step), timer lateness (probes vs waiting population, from history), view-lag trigger on `wf_instances` (measuring only) |
| `GateFills` | Self-fill of `GATE-` orders: after commit, on a virtual thread; same hop for both sides |

## Try an upgrade

Versions 1 and 2 of `OrderLifecycle` are both registered (`application-workflows.yml`) with the upgrade bean, and new
orders start on version 1, so there is always something to upgrade:

1. `./run-instance.sh 1 simulators,event-log,workflows`, then place a few orders (customer UI `/app` as
   `alice@demo.local`, or `/ops` traffic as `operator@demo.local`). Each order starts one `OrderLifecycle` v1 instance;
   it waits about a minute for its business-day close (`day-close-after`), so be quick or raise it.
2. Admin console (`/essentials/admin`, operator), *Workflows*. In *Instances* (Type `OrderLifecycle`, status chips
   `WAITING_TIMER`/`WAITING_SIGNAL` to see only running ones; the workflow id is the order id) click an instance, then
   *Shadow run…* in its detail: it fills in the shadow form with that id, version `2` and mode `LENIENT`. *Run shadow*
   previews that instance's upgrade on an in-memory copy (the result names
   the version it upgraded from) and shows the steps v2 would take under the new names. Writes nothing.
3. *Running per version*, row v1: *Check upgrade…* to version 2 - the read-only dry run counts the instances that would be
   upgraded, refused, or retried later (an activity attempt in flight) and lists the first 100 of each. With more than 500
   on v1, *Continue checking* takes the next ones. Writes nothing.
4. *Upgrade all…* to version 2: upgrades them, also 500 at a time (*Continue upgrading*); the counts move to v2 and an instance's timeline shows the
   `WorkflowUpgraded` entry, its steps under the v2 names. `trading-demo.workflows.start-version=2` starts new orders on v2.

`OrderLifecycleUpgradeIT` runs the same sequence through `DurableWorkflows` (check, shadow preview, nothing written,
`upgradeAll` agrees with the check, the upgraded orders settle or expire on v2).

## Try the failure actions

`OrderExecution` (one per real order, `orders/CLAUDE.md`) is the workflow whose steps meet the simulators' faults; E2
only runs stub steps. Run `EXTRA_PROFILES=event-log,workflows ./run-faults.sh <fault>` (its instance on port 8080), then
open *Workflows*, Type `OrderExecution`. What each fault is expected to show. F-4 runs on the exchange (2026-12-25 and 2026-12-26) confirmed
these outcomes: `LIMIT` orders' `submit` retried across the outage, `MARKET` orders were rejected `EXCHANGE_UNAVAILABLE`
after the ~1.75 s budget, retried `LIMIT` orders were rejected `MARKET_CLOSED` when the restarted exchange's clock
rewound, and all 30 638 `OrderExecution` instances ended `COMPLETED`, none in any other status, with 0 dead letters on `wf:OrderExecution` (all 12 checks
passed). Not yet seen in any run: *Upgrade all* listing an instance under *Try again later*, a cancel given up after its 10 attempts,
and a `FAILED` instance; those rows are reasoned from the retry schedules. The `submit` rows are about `LIMIT` orders: a `MARKET` order gets only the short budget
(250 ms doubling, 4 attempts, about 1.75 s; `market-submit-*`) and is rejected `EXCHANGE_UNAVAILABLE` long before you
can press anything, so to try *Retry step now* place a limit order while the exchange is down:

| Fault | What the instances show | Action to try |
|---|---|---|
| F-4 (`docker restart` of the exchange) | step `submit` (or `cancel`) with attempts > 1, the last error (`ExchangeUnavailableException`) and the next attempt's time; status `RUNNING` | *Retry step now* on a `LIMIT` order's instance once the exchange is back: the next attempt runs at once instead of after its back-off (2 s doubling to 30 s) |
| F-4 `--fault-duration=PT30S` | as above, longer; an attempt blocked inside the exchange call is in flight | *Retry step now*; *Upgrade all* lists an instance with an in-flight attempt under *Try again later* - `OrderExecution` has one version, so try that on `OrderLifecycle` (see "Try an upgrade") |
| F-4 longer than the submit budget (~2 min for a `LIMIT` order, ~1.75 s for a `MARKET` order, `trading-demo.orders.execution-workflow.*`) | step `reject-unreachable`, order `REJECTED` `EXCHANGE_UNAVAILABLE`, hold released, instance `COMPLETED` | none: the rejection is the designed outcome |
| F-4 when the restarted exchange comes back with its market closed (the simulator resumes its clock at its last stored event, which can be before the session's open - `_demo_harness/CLAUDE.md`) | a `LIMIT` order's retried `submit` completes, but the exchange rejects the order `MARKET_CLOSED`: order `REJECTED`, hold released, instance `COMPLETED`. The workflow does not hold the order for the next session | none: the rejection is the designed outcome (the customer places it again when the market is open) |
| F-4 `--fault-duration=PT10M` with cancels pending | step `cancel` runs out of the default schedule (10 attempts, ~8.5 min) and is given up (`ActivityFailed` in the timeline), the instance keeps waiting; the order stays open at the exchange until it fills or expires there, and its close releases the hold | *Cancel…* again does nothing more (one cancel step per instance); the customer's cancel is the same |
| none of the faults | `FAILED` comes from a booking or the release running out of retries (default schedule, ~8.5 min of ledger failures), or a submission failing with anything but `ExchangeUnavailableException`; nothing is released behind it | none resumes a `FAILED` instance (*Resume* is for `DIVERGED`); its order is an operator case |
| F-3 (`kill -9` of the instance) | an attempt that was running when the process died is retried once its lease (1 min) runs out | *Retry step now* to skip the wait |
| F-1, F-2 (damaged, duplicated, late webhooks) | instances wait longer in `WAITING_SIGNAL`: fills and closes reach the workflow only after the reports inbox recorded them; a duplicated fill is booked once | none; *Cancel…* on a resting order's instance asks the exchange to cancel it (as the customer's cancel does), the instance shows `CANCELLING` until the order closes and its hold is released |

## Gotchas

- **The gate measures version 1's step names**: `GateMeasurements` accepts `submit-to-exchange` beside `submit`, but
  `OrderWorkflowsIT` expects v1's journal (`reserve`, `submit`, `settle`), i.e. `start-version` 1.
- **Parity is the point.** One E2 transition = one baseline handled message for a self-filled order (start, reserve,
  submit, fill, settlement timer, settle: 6 each); a cancelled day-close timer is one ignored delivery on both. Change
  one side's step shape and the other's together, or the throughput row compares different work.
- **Early fills:** the stub exchange fills at once, so a demo-flow fill may reach the process before its stub submit.
  E2 tolerates it (cancel of a not-yet-started timer is dropped; settlement starts; the close still fires and releases
  0). The baseline mirrors it. Measuring bursts use `GATE-` orders, filled only after submit.
- **A feed start must be a function of the event.** The inbox redelivers `OrderPlaced` whose handling did not commit
  (F-3's kill -9), and the engine refuses a start of an existing id with a different input - which dead-lettered the
  order's inbox key. `OrderWorkflowFeed` dates `closesAt`/`settlesAt` from the persisted event's timestamp (read back by
  the forwarded event id), never `Instant.now()`; `GateModes.order(..., Duration, Duration)` is for one-shot starts only.
- **Pool:** the default Hikari pool (10) is exhausted with the engine and the baseline beside the demo's processors
  (`OrderWorkflowsIT` sets 40); the `compose` profile's 60 is enough. `wf:OrderExecution` runs **16** handlers
  (`essentials.workflows.types.OrderExecution.parallel-consumers` in `application-workflows.yml`; every other type, E2's
  `OrderLifecycle` included, keeps the default 4): at 4 the queue handled ~450 claims/s against ~500/s scheduled, and a
  step waited p50 ~0.8-1 s before it ran (investigation 2026-12-25). Each handler holds a connection only while it
  handles a message. The 12 extra fit the budget because under this profile the router's and the ledger's 16 + 16
  inbox consumers are not built (`trading-demo.orders.execution=workflow`); the ITs keep their 40.
- Business clock compresses only the input dates; the engine's timers run on the real clock, so lateness is real time.
- Tests: `OrderWorkflowsIT` (smoke, `-Ddemo.its`); `OrderLifecycleUpgradeIT` (the upgrade, `-Ddemo.its`); `WorkflowPerformanceGateIT` = the gate (`-Ddemo.its -Dbenchmark.run=true`,
  skipped by `-Dloadtest.skip=true`; sizes `-Dworkflows.gate.burst|rounds|waiting|probes`; numbers in `GATE` log lines).
- Burst wall time includes the 1 s settlement timer: keep bursts large (5 000) or the timer, not the engine, sets the rate.
- Timer lateness: T+2 compressed to 2 h (24x, a business day per hour) for the waiting population, so it is still
  waiting when the probes (settlement 5 s, 50/s) fire; lateness = `TimerFired.at - TimerStarted.dueAt`.
