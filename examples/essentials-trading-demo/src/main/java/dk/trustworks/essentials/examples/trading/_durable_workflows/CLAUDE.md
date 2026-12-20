# `_durable_workflows` — not a slice

Phase 11 of `docs/plans/durable-workflows-implementation-plan.md` (the performance gate): E2, the order lifecycle, on the
durable workflows engine, beside a hand-written reactor-plus-queue baseline doing the same steps. `_`-prefixed, outside
slice enumeration like `_demo_harness/`. Every bean carries `@WorkflowGate`: built only with `trading-demo.engine=event-log`
and `essentials.workflows.enabled=true`, i.e. profiles `event-log,workflows` (`application-workflows.yml`).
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
3. *Running per version*, row v1: *Check upgrade…* to version 2 - the read-only dry run lists which instances would be
   upgraded, refused, or retried later (an activity attempt in flight). Writes nothing.
4. *Upgrade all…* to version 2: upgrades them; the counts move to v2 and an instance's timeline shows the
   `WorkflowUpgraded` entry, its steps under the v2 names. `trading-demo.workflows.start-version=2` starts new orders on v2.

`OrderLifecycleUpgradeIT` runs the same sequence through `DurableWorkflows` (check, shadow preview, nothing written,
`upgradeAll` agrees with the check, the upgraded orders settle or expire on v2).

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
  (`OrderWorkflowsIT` sets 40); the `compose` profile's 60 is enough.
- Business clock compresses only the input dates; the engine's timers run on the real clock, so lateness is real time.
- Tests: `OrderWorkflowsIT` (smoke, `-Ddemo.its`); `OrderLifecycleUpgradeIT` (the upgrade, `-Ddemo.its`); `WorkflowPerformanceGateIT` = the gate (`-Ddemo.its -Dbenchmark.run=true`,
  skipped by `-Dloadtest.skip=true`; sizes `-Dworkflows.gate.burst|rounds|waiting|probes`; numbers in `GATE` log lines).
- Burst wall time includes the 1 s settlement timer: keep bursts large (5 000) or the timer, not the engine, sets the rate.
- Timer lateness: T+2 compressed to 2 h (24x, a business day per hour) for the waiting population, so it is still
  waiting when the probes (settlement 5 s, 50/s) fire; lateness = `TimerFired.at - TimerStarted.dueAt`.
