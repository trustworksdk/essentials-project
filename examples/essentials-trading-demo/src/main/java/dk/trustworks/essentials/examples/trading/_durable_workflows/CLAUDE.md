# `_durable_workflows` — not a slice

Phase 11 of `docs/plans/durable-workflows-implementation-plan.md` (the performance gate): E2, the order lifecycle, on the
durable workflows engine, beside a hand-written reactor-plus-queue baseline doing the same steps. `_`-prefixed, outside
slice enumeration like `_demo_harness/`. Every bean carries `@WorkflowGate`: built only with `trading-demo.engine=event-log`
and `essentials.workflows.enabled=true`, i.e. profiles `event-log,workflows` (`application-workflows.yml`).
Console page *Workflows* (`/essentials/admin`, operator) from the `-durable-workflows-admin(-ui)` starters: inert
without those profiles (API conditional on `EventLogDurableWorkflows` bean). `OrderWorkflowsIT` asserts API + nav entry.

| Class | What |
|---|---|
| `e2/OrderLifecycle`, `e2/TradingMessages` | **Copy** of the module's E2 spec (`components/durable-workflows` test sources, package `...workflows.examples.trading`). Module must not depend on the demo: change the spec first, then copy. Module's spec + `TradingShadowTest` stay there |
| `e2/TradingActivities` | Transactional stub activities; each writes one `StepJournal` row. Submit self-fills a `GATE-` order after commit |
| `e2/E2OrderProcesses` | E2 side: workflow id = order id |
| `baseline/BaselineOrderProcesses`, `baseline/OrderProcessHandlers` | Baseline side, no durable-workflows type: state row `wfgate_baseline_orders` locked `FOR UPDATE`, one message per step on queue `wfgate-baseline`, timers as delayed messages, cancel = flag |
| `OrderProcesses` | Side SPI: `start`, `fill`, `owns` |
| `GateModes` | Runtime switch E2/BASELINE/OFF (`trading-demo.workflows.mode`) + compressed business clock (`day-close-after`, `settlement-after`) |
| `OrderWorkflowFeed` | `EventLogInboxProcessor` on `Orders`: `OrderPlaced` starts a process on the current side, `OrderFilled` signals the side that owns the order |
| `StepJournal` | `wfgate_steps(order_id, mode, step, at clock_timestamp())`, both sides, in the step's transaction |
| `GateMeasurements` | Burst runner + SQL stats (throughput, step-to-step), timer lateness (probes vs waiting population, from history), view-lag trigger on `wf_instances` (measuring only) |
| `GateFills` | Self-fill of `GATE-` orders: after commit, on a virtual thread; same hop for both sides |

## Gotchas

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
- Tests: `OrderWorkflowsIT` (smoke, `-Ddemo.its`); `WorkflowPerformanceGateIT` = the gate (`-Ddemo.its -Dbenchmark.run=true`,
  skipped by `-Dloadtest.skip=true`; sizes `-Dworkflows.gate.burst|rounds|waiting|probes`; numbers in `GATE` log lines).
- Burst wall time includes the 1 s settlement timer: keep bursts large (5 000) or the timer, not the engine, sets the rate.
- Timer lateness: T+2 compressed to 2 h (24x, a business day per hour) for the waiting population, so it is still
  waiting when the probes (settlement 5 s, 50/s) fire; lateness = `TimerFired.at - TimerStarted.dueAt`.
