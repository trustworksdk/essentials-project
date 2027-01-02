# Durable Workflows: implementation plan

> **ARCHIVED (2027-01-02).** Phases 0-11, E3's rewrite step and the review feedback are done and merged to `main` (#96, `473dc60d8`). The modules are still unreleased; the open work is in [`../plans/durable-workflows-release.md`](../plans/durable-workflows-release.md). The branches and worktrees named below are historical.

**Status:** phases 0-11, E3's rewrite step and the 2026-12-17 review feedback are done on branch
`design/durable-workflows`; the modules are not released. E3's expand step (step 2 of E3 in the design) is not done and
is not part of the release work. What remains is the release work, which waits for the event log to leave preview (decision
P4): fold the admin modules into the published ones (the steps under phase 9), write the ESS trap entries,
add the plugin's skill support (phase 10), write the release notes, remove `skipPublishing`, and take the unreleased
markings out of the docs. `LLM/LLM-durable-workflows.md` and `components/durable-workflows/README.md` are written.
Design: [`../design/durable-workflows.md`](../design/durable-workflows.md) (decisions D1-D5 there are taken as given).

This plan replaces the nine-step sketch at the end of the design document. It keeps the sketch's intent (examples first,
then the engine, the performance gate last) and fixes the ordering problems found when it was checked against the code
(see *What changed from the design's sketch*).

## Ground rules for every phase

- **Green on `scripts/fast-verify.sh`** before a phase is called done, and a `docs/releases/NEXT_VERSION_RELEASE.md`
  entry for anything a user would notice. The module ships as **preview**, like the event log.
- **No change to an existing module's behaviour.** The design builds on `postgresql-event-log`,
  `postgresql-event-log-processor`, `foundation` and `eventsourced-aggregates` and changes none of them. A gap found in
  one of them is its own small, additive change with its own review, not part of a workflow phase.
- **Unit tests before integration tests.** Everything that is pure (definitions, the transition loop, the DSL, the
  shadow runner, upgrade mapping) is tested without Docker. An integration test is added only for what needs
  PostgreSQL: appends, queues, leases, crash points.
- **Schema only through contributors** (`DurableWorkflowsSchemaContributor`, `SchemaChange`s that are safe against an
  existing object). The `EssentialsSchemaRules` guard must stay green.
- **Every persisted engine record is part of the JSON contract** from the phase that first writes it. Each gets a
  golden document in the module's tests when it is introduced. Golden documents are never regenerated, the same rule
  as the existing wire-format tests.
- **ESS trap entries** are added in the phase that creates the trap, not saved up for the documentation phase.

## Phase overview

| Phase | Builds | Needs Docker | Closes gate |
|---|---|---|---|
| 0 | API sketch and the three examples as code | no | - |
| 1 | Core types, in-memory transition loop, basic shadow runner | no | E1, E2 definitions run as shadow runs with stubs |
| 2 | Step DSL, determinism guards | no | E1, E2 written in the DSL, run as shadow runs |
| 3 | Persistence: streams, transitions, queue, transactional activities, timers, start/signal/cancel | yes | crash-point consistency test |
| 4 | External activities: claim/run/complete, leases, heartbeats, checkpoints, async completion, retries | yes | - |
| 5 | Compensation, cancellation, fan-out in chunks, rollback-only activities, payload limits | yes | **E1 runs end to end on one instance** |
| 6 | Instances view (`wf_instances`) and meters | yes | - |
| 7 | Versioning, upgrades, divergence | yes | **E1 survives every listed fault on two instances** |
| 8 | History length: snapshots, `maxHistoryEvents`, `continueAsNew`; shadow run from a live instance | yes | - |
| 9 | Admin API (three places), admin UI | yes | - |
| 10 | Spring Boot starter, `LLM/` docs, traps, plugin support | yes | E1 runs under the starter |
| 11 | Performance gate | yes | **E2 meets the performance gate** |
| - | E3 (webshop) | yes | The webshop order flow as a workflow beside the event processors, switched by `webshop-demo.order-flow`; both pass the same ITs; comparison: `docs/design/durable-workflows-e3-webshop-comparison.md` (decision P1) |
| - | Review feedback (2026-12-17): upgrading data, the instance Flow diagram | yes | Done; see *Review feedback* below |

Phases 1 and 2 are pure Java and can be reviewed together. From phase 3 on, each phase depends on the one before.

## Phase 0: API sketch and the examples as code

**Goal:** find API defects before there is an engine to change.

- Create `components/durable-workflows` with the public API only: `WorkflowDefinition`, `WorkflowType`, `WorkflowId`,
  `StepId`, `TimerId`, the sealed `Fact` and `Effect` hierarchies, `ActivityOptions`, `RetrySchedule`, `Activity`,
  `@WorkflowActivity`, `ActivityContext`, `StepWorkflow`, `StepContext`, `WorkflowUpgrade`, `StepIdMap`,
  `DurableWorkflows`, `ShadowRun`/`ShadowRunResult`. The method bodies throw `UnsupportedOperationException`.
- Write E1 (trade reconciliation import) and E2 (trading order and settlement lifecycle, plus the withdrawal flow) as
  definitions and activity signatures, with their shadow-run tests written and `@Disabled` until phase 1 or 2 enables
  them. E3 waits for the webshop port (decision P1).
- Settle the design gaps below in the design document before phase 1 starts. Each one changes a public type.

**Design gaps to settle in phase 0** (found while writing this plan):

1. **`ActivityStarted` is missing from the list of history events** under *Storage*, but the claim step appends it.
   Add it, and decide whether `Terminated` (the admin "terminate" operation) is its own event or a `WorkflowFailed`
   with a reason.
2. **`ActivityResult.pending()` does not fit `Activity<REQ, RES>.execute` returning `RES`.** Either `execute` returns
   `ActivityResult<RES>`, or asynchronous activities implement a second interface. Pick one.
3. **`continueAsNew` needs "a new stream generation" for the same `WorkflowId`.** An event-log stream is keyed by
   aggregate id only. Decide how a generation is represented, for example aggregate id `<workflowId>` for generation 0
   and `<workflowId>~<n>` after that, with the instances view tracking the current generation. This also decides how
   `start(...)`'s "no stream" check behaves after a `continueAsNew`.
4. **`ScheduleActivity` equality.** "Equal request" for the no-op rule (re-issued effect) must be defined: equality of
   the serialized JSON, not `equals()`, so a record with a non-value field cannot make a replay diverge.
5. **Where the activity type lives in the history.** `ActivityScheduled` records the activity type name, resolved from
   the request type at the transition. Confirm that a request type whose activity is later removed is a divergence
   (and not a startup failure), so an old instance can still be upgraded away from it.
6. **Open question 1 (inline or queued signals).** Phase 3 builds `signal`. Decide now. Proposal: inline only in
   phase 3, with a queued variant added in phase 11 only if the performance gate shows the need.

**Done when:** the module compiles, the examples compile against the API, and the six gaps are answered in the design
document.

**Status: done 2026-12-11.** The gaps are settled as G1-G10 in the design document (writing the API found four more:
calls must name the workflow type, the transition timestamp needs a parameter, `continueAsNew` needs an effect, and a
failed step needs an exception in the DSL). E1 and E2 live in the module's test sources until phase 5 (E1's own module)
and phase 11 (the trading demo). Findings from writing them: a definition cannot hold a `BusinessCalendar`, so
business-calendar instants go in the input (document it in phase 10); matching a timer in the Decider form
(`timer.equals(TimerId.of("day-close"))`) is clumsy, so phase 1 adds a helper.

## Phase 1: core types and the in-memory transition loop

- Implement the facts and effects as records, `WorkflowDefinition`, and an in-memory `TransitionLoop`:
  fold the history with `evolve`, append a fact, run `decide`, drop re-issued effects (same step id, equal request),
  turn a conflicting one into `WorkflowDiverged`, and record the effects. The same loop is used later by the
  persistent engine (phase 3) and the shadow runner, so it takes a `HistoryStore` interface with an in-memory
  implementation.
- Terminal states: after `Complete` or `Fail` every further fact is recorded as ignored.
- The basic shadow runner: stubs by request type, `strict()` and `lenient()`, scripted signals, a virtual clock that
  jumps to the next due timer or signal, and `trace()`, `unstubbed()`, `finalState()`, `outcome()`.
- Registration-time checks (enforcement layer 1): final instance fields only, allowed value types only, constructors
  taking only such values. One activity per request type; one class per (type, version).

**Tests:** given-facts-expect-effects tests for the loop; E1 and E2 shadow-run tests enabled where they use only the
Decider form.

**Status: done 2026-12-11.** `engine` package: `TransitionLoop` over a `HistoryStore` (`InMemoryHistoryStore`), the
in-memory `HistoryEvent` records, `HistoryView`, the `RequestEquality` seam (phase 1 compares request type name and
`Objects.equals`; phase 3 switches to `EssentialsObjectMappers` JSON, G4) and `ActivityTypeResolver` (an unregistered
request diverges, G5). `ShadowRun.of(...)` runs (`DefaultShadowRun`); strict mode throws `UnstubbedActivityException`
carrying the partial result. `WorkflowRegistry` does the layer 1 checks. `TimerId.is(...)`/`StepId.is(...)` replace
`equals(TimerId.of(...))` in `OrderLifecycle`. E2's two Decider specs are enabled and pass. Additive API:
`ShadowRun.startingAt(Instant)` (virtual start, default `Instant.EPOCH`), `ShadowRun.MAX_TRANSITIONS`,
`UnstubbedResult`. Deferred: retries in shadow runs (a throwing stub fails the step at once), `ContinueAsNew` (diverges
until phase 8), the waiting statuses in `HistoryView` (phase 6), idempotent `start` and transition retries (phase 3).
Rules chosen in phase 1 that need the maintainer's confirmation: a `StartTimer` for a pending timer is a no-op that keeps
the due time; an effect after `Complete`/`Fail` in the same list diverges; a result for a step that is not open, or a
fired timer that is not pending, is recorded as ignored; on a tie the shadow clock fires a timer before a signal; the
allowed field types are exactly the design's list (no `BigDecimal`, `Instant`, `LocalDate`, `ZoneId`); activities are
matched by exact request class.

## Phase 2: the step DSL and the determinism guards

- `StepWorkflow`, `StepContext`: `step`, `awaitSignal`, `sleep`, `async`/`all`/`any`, `now`, `random`, `uuid`,
  `failAndCompensate` (the compensation bookkeeping; the compensation effects are executed by phase 5).
- The suspension `Error` and the runner's detection of a swallowed suspension (`catch (Throwable)`), failing the
  transition with the step id in the message. ESS trap entry.
- The double run (enforcement layer 3): on in tests and shadow runs, off by default in production, behind a per-type
  setting.
- `DurableWorkflowRules` (enforcement layer 2), an ArchUnit rule set in `foundation-test` next to
  `EssentialsSchemaRules`. This is an additive change to `foundation-test`.
- `forEachChunk(id, totalItems, chunkSize, maxParallel, chunk -> request)`: chunk step ids, at most `maxParallel` in
  flight, the next chunk scheduled as one completes.

**Tests:** E1 and E2 rewritten in the DSL and run as shadow runs; a test per guard showing it catches its case
(`Instant.now()` in `run` caught by the double run, `catch (Throwable)` caught by the runner, a non-final field refused
at registration).

**Status: done 2026-12-11.** `StepWorkflow` replays `run` against a `StepJournal` (the facts numbered in history order,
indexed by step id; `evolve` appends in place, `decide` never changes it). Every `StepContext` call is built: `step`
with options and compensation, `async`/`all`/`any`, `awaitSignal` with and without a timeout, `sleep`,
`forEachChunk` (`<id>#chunk-<nnnn>`, at most `maxParallel` in flight, results in chunk order), `now`, `random`,
`uuid`, `failAndCompensate` (compensations as `<step>#compensate` in reverse completion order, then `Fail`), an
uncaught `StepFailedException` compensating the same way (G10), and `continueAsNew` (still a divergence until phase 8).
Suspension is `StepSuspension extends Error`; a run that swallows it fails the transition with
`SuspensionSwallowedException` naming the step. The double run is `DeterminismVerification` on `TransitionLoop`
(`always()` in `TransitionLoop.inMemory()` and so every shadow run, `off()` by default, `forTypes(...)` as the
production opt-in) and fails with `NonDeterministicWorkflowException`. `DurableWorkflowRules` is in `foundation-test`,
matching definitions by class name. E1's three specs and E2's withdrawal spec are enabled and pass unchanged. Additive
API: `WorkflowDefinition.initialState(WorkflowId, INPUT)` (default delegates; the DSL needs the id for `workflowId()`
and the `random()` seed), `ShadowRun.workflowId(...)`, a four-argument `TransitionLoop` constructor. Rule chosen: the
run has a *position*, the newest fact a returning wait consumed; `now()` is that fact's timestamp and
`StepHandle.isDone()` answers for that position, so both are the same on every re-run (the design's "the current
fact's timestamp" holds only the first time a line runs). Deferred: `CancelRequested` in the DSL (phase 5, with
`CANCELLING`; the journal records it, the run ignores it); compensations and chunks use `ActivityOptions.defaults()`;
the ESS trap entry for a swallowed suspension (text drafted, added with the `LLM/` and plugin version bump in phase 10).

## Phase 3: persistence

- One event-log aggregate type `wf_<name>` per workflow type (name validated with
  `PostgresqlUtil.checkIsValidTableOrColumnName`), registered through the event log so its tables come from
  `EventLogSchemaContributor`. Event payloads through `EssentialsObjectMappers`, with golden documents.
- The persistent `HistoryStore` over `EventLogEventStore`, and the optimistic transition: load, fold, append with the
  expected event order, retry a bounded number of times on `OptimisticAppendToStreamException`, then leave it to queue
  redelivery.
- One durable queue `wf:<name>` per type, `OrderedMessage`s keyed by workflow id; `RunActivity`, `FireTimer`, `Resume`.
  Enqueue and acknowledgement in the transition's unit of work. Tested on both `PostgresqlDurableQueues` and the
  shard-owned engine.
- **Transactional activities only** in this phase: they run inside the transition's transaction, so the full chain
  works before leases exist.
- Timers: `FireTimer` with a delivery delay; a fired timer that the history shows cancelled is ignored.
- `start` (idempotent by id and input), `signal`, `cancel` as transitions that join the caller's unit of work.
  `CausationContext` bound around every transition.
- **The decisive test:** kill the transition between every pair of statements and check that history, queue and a
  transactional activity's write stay consistent: all three committed or none.

**Status: done 2026-12-11.** Package `persistence`: `EventLogDurableWorkflows` (the `DurableWorkflows` implementation,
a `Lifecycle`, built with a builder over the registry, an `EventLogEventStore` and `DurableQueues` on the event store's
unit-of-work factory), `EventLogHistoryStore` (`wf_<name>`, validated; stream id = workflow id for generation 0),
`WorkflowJson` (the history mapper), `DurableWorkflowsSchemaContributor` (`wf_instance_heads`), the queue messages
`RunActivity`, `FireTimer`, `Resume`. The history records gained `ActivityStarted`, `ActivityAttemptFailed`,
`WorkflowTerminated` and `WorkflowContinuedAsNew`; every record, every `Fact` kind inside `FactIgnored` and every queue
message has a golden document (`src/test/resources/workflow-golden`, `HistoryJsonGoldenTest`). The persistent path
compares requests as JSON (`RequestEquality.json`, G4); shadow runs keep `typeNameAndEquals()`. Gates: the crash-point
IT (`TransitionCrashPointIT`: a queued transition killed after each of its statements, and at the acknowledgement; an
inline signal killed at each point, also when the caller catches and commits) and E2's `OrderLifecycle` end to end on
`PostgresqlDurableQueues` and on the shard-owned engine. Settled while building it: G25-G31 in the design document.
Additive API: `TransitionLoop.transition(..., history)` and `terminate(...)`, `HistoryView.currentAttempt`/`startedAt`/
`lastTransitionAt`, `WorkflowRegistry.activities()`, `RequestEquality.json(mapper)`, a cause-taking
`ConcurrentHistoryAppendException` constructor, Jackson annotations on `Fact` and `HistoryEvent`.
Deferred: external and asynchronous activities, leases, `completeActivity`/`failActivity` (phase 4; `start()` refuses
such an activity); rollback-only activities (phase 5); `WorkflowUpgraded` and its golden document (phase 7, its shape
depends on the upgrade design); generations above 0 and `shadow(type, id)` (phase 8); the waiting statuses and
`currentStep` beyond "first open step" (phase 6); removing a cancelled timer's queue message (it stays queued until due,
then is ignored); a Spring wiring (phase 10). **Measured: nothing yet.** No transition rate or latency was measured in
this phase; the ITs only show the chain works. Phase 11's gate numbers still need a first measurement (one per-transition
cost is new: the `wf_instance_heads` row lock, one extra statement per transition).

## Phase 4: external activities

- The claim, run and complete transactions: `ActivityStarted(step, attempt, worker, leaseUntil)` plus the
  heartbeat-deadline `FireTimer` in the claim; the activity executor (bounded virtual-thread pool, `maxConcurrent` per
  activity type); completion as a normal transition with the attempt number as the fencing token.
- The `wf_activity_leases` table (through `DurableWorkflowsSchemaContributor`), `ctx.heartbeat(details)` with
  throttling, `ctx.lastCheckpoint()`, `ActivityLeaseLostException`.
- The heartbeat-deadline transition: re-arm when the lease was renewed, `ActivityAttemptFailed(timeout)` when it ran
  out.
- Retries owned by the workflow: `RetrySchedule`, `ActivityAttemptFailed` per attempt, the next `RunActivity` with the
  backoff as delivery delay, `ActivityFailed` after the last attempt. The queue's built-in permanent-error list must
  not see an activity's own exceptions (test with an `IllegalArgumentException` thrown by an activity).
- Asynchronous completion: `pending()` and `DurableWorkflows.completeActivity(...)`, fenced the same way.
- `ctx.idempotencyKey()`.

**Tests:** a zombie attempt's late result is ignored; a killed worker's attempt times out and retries; a parse
resumes from its checkpoint; no pooled connection is held while an activity runs (assert on the pool's active count
during a long activity).

**Status: done 2026-12-11.** Built as designed, with two departures settled as G33-G45 in the design document: the
heartbeat deadline is its own queue message, `ActivityDeadline` (G33), not a `FireTimer`; and asynchronous completion
needs no `pending()` call: an `AsyncActivity`'s `begin()` returns, and the result arrives through `completeActivity`/
`failActivity` or the start-to-close timeout runs out (G41). `failActivity`/`completeActivity` refuse a step whose
activity is not asynchronous (G44). `stop()` gives running attempts a grace period, 30 s by default (G45).
Package-private: `ActivityLeases` (all lease SQL), `ActivityExecutor`, `ActivityAttempts`, `ExternalActivityContext`;
seam points `LEASE_WRITTEN` and `CLAIM_COMMITTED`. Tests: `ExternalActivityEngineTest` (attempt rules, permits,
heartbeat throttling, shutdown grace) and `ExternalActivityIT` on PostgreSQL: the zombie attempt (its heartbeat fails, its
late result is `FactIgnored`), a worker killed after its claim (times out, attempt 2 runs), a resume from a checkpoint
(a throttled one included), no unit of work and no pooled connection beyond the pool's idle floor while an activity
runs, an `IllegalArgumentException` retried per `RetrySchedule` with no dead letter, asynchronous completion, stale and
late results, `failActivity` by class name and the start-to-close timeout, the claim killed at each seam point, the
completion killed at each point (retried in-process) and killed on every try (left to the deadline), and both shutdown
cases. Lease timestamps are stored to the microsecond, `ActivityStarted.leaseUntil` to the nanosecond; the deadline
reads the row, so the difference is at most 1 us and harmless.
Deferred: per-instance throughput and latency of external activities (phase 11's measurements); a heartbeat-only
`ActivityDeadline` re-arm still costs one queue message per lease period; an interrupted attempt that ignores its
interrupt keeps its virtual thread until it returns (its result is still not recorded).

## Phase 5: compensation, cancellation, fan-out, the domain dry-run

- Compensation execution: `<step>#compensate` steps in reverse completion order, each with retries, then `Fail`.
  `CancelRequested` and an exhausted step with no handler trigger it. The `CANCELLING` status starts here.
- `maxScheduledPerTransition` and `maxPayloadBytes`, refused at the transition with a message that names the limit.
- `@WorkflowActivity(transactional = true, rollbackOnly = true)`: a unit of work that is always rolled back, and the
  event-store interceptor that refuses any append in it. This needs an interceptor hook on `EventLogEventStore` that
  is reachable per unit of work; if it is not there, it is an additive change to `postgresql-event-log-processor`
  first.
- Build E1 in its `examples/` module: the `Account` aggregate, the file format and generator, the background load.
  The new module is excluded from the release in all three places (root `pom.xml` `excludeArtifacts`, the release
  workflow's `-pl` list, `skipPublishing`) in the commit that adds it.

**Gate: E1 runs end to end on one instance**, including the assertion that the dry-run step leaves
`oldest_candidate_age` at 0.

**Status: done 2026-12-11.** Part A built compensation, cancel with compensation (the
`CANCELLING` status), the two limits and rollback-only activities, settled as G46-G52 in the design document's
"Settled in phase 5" table, with unit tests and the ITs `CompensationAndCancelIT`, `WorkflowLimitsIT` (also on the
shard-owned queues) and `RollbackOnlyActivityIT`. The interceptor hook needed no other module: the engine registers an
`EventStoreInterceptor` on the event store it is given.

Part B1 is done: the module `examples/durable-workflows-reconciliation`, excluded from the release in all three
places. It holds the `Account` aggregate and its CONTIGUOUS account view, the file format and its seeded generator, the
line matcher (one command per account, so chunks never share an account), the seven activities, the schema contributor,
and `ReconciliationApp`, which wires all of it without Spring. A malformed file fails the parse step permanently
(`MalformedReconciliationFileException` is non-retryable). Unit tests cover the file format, the generator, the matcher,
the step-5 checks and `DurableWorkflowRules`. `ReconciliationImportIT` runs a 2 500-line file against 1 500 accounts to
`APPLIED` on one instance and asserts that the account events have no gap in their global order. E1 left
`durable-workflows`' test tree; its shadow test moved with it.

Part B2 closed the gate. `ReconciliationGateIT` runs E1 on one instance: a 500 000-line file against 50 000 accounts
(49 996 commands, 50 chunks), with a background writer moving a random tenth of the accounts through the `Account`
repository about ten times a second while the import runs. Result on the devcontainer: `APPLIED`, all 50 chunks, 38
drifted applies previewed, re-checked and applied again, 0 `oldest_candidate_age` in all 55 `Accounts` reads during
steps 4-5, no `global_order` hole up to step 7, every account's view balance equal to opening + applied file delta +
background delta once the view had caught up, and a peak of 7 active connections in a fixed pool of 12 (chunk
activities at `maxConcurrent` 4). The gate takes about 40 s (accounts opened in 4 s, the import in 34 s), so 500 000
lines is its default; `-Dreconciliation.gate.lines=...` changes the size. `RetrySchedule.withNonRetryable` was added
for `PARSE_RETRY`, and `MatchLinesActivity` now matches with bounded memory (G54-G56 in the design document).

Not in this gate, left for phase 7's gate (E1 on two instances): kills at the parse heartbeat, inside the preview and inside the
apply, and a second instance taking over. Rolled-back real applies can still leave `global_order` holes after step 7
(47-1 186 per run); the event log resolves them as candidates.

## Phase 6: the instances view and meters

- `wf_instances` maintained by a `CONTIGUOUS`, exactly-once `EventLogViewProcessor` over every `wf_*` type: id, type,
  version, generation, status, current step, attempts, last error, next timer, timestamps, business key.
- Meters: `essentials.workflow.transitions`, `.activity.attempts`, `.instances` (from the view),
  `.transition.retries`.
- This comes before versioning because the missing-version startup check and "count running instances per version"
  both read this view.

**Status: done 2026-12-11.** Part A built `wf_instances` and `WorkflowInstancesView` (a `ViewProjection` per `wf_<name>`
type, not an `EventLogViewProcessor`), the shared status derivation, `DurableWorkflowsQueries` and
`WorkflowInstanceFilter`, with `HistoryViewStatusTest` and `WorkflowInstancesViewIT`. Part B added the four meters
(`MicrometerWorkflowMeters`, installed by `Builder.setMeterRegistry`; the instances gauge refreshed on a schedule), the
business key (`StartOptions`, recorded in `WorkflowStarted`), the `VERSION_MISSING` read-time overlay and the `~` rule for
`WorkflowId`. Settled as G59-G69 in the design document's "Settled in phase 6" table. Deferred:

- `CANCELLING` is only unit-tested (`HistoryViewStatusTest`): `TestFlow` fails at once on a cancel, so no IT sees the
  view row in that status.
- The view reloads an instance's whole history (up to the delivered event order) for every page that touches it, which
  is O(history) per page. Fine for histories bounded by phase 8; re-check it in the phase 11 performance gate.

## Phase 7: versioning, upgrades, divergence

**Status: done 2026-12-11 (parts A, B, C1 and C2); the gate passes.** Part A built the engine: `WorkflowUpgraded` and
`WorkflowResumed`, `UpgradedHistory` (the history read through the recorded maps), the pre-commit replay
(`UpgradeReplay`), `upgrade`/`upgradeAll`, `Resume` of a diverged instance and the missing-version startup check. Part B
added the ITs on PostgreSQL (`WorkflowUpgradeIT`: renamed timer pending, queued activity of a renamed and of a dropped
step, refusal while an attempt runs, replay refusal, missing-version startup and the allow mode, divergence then
`Resume`, upgrade of a diverged instance, `upgradeAll`), and fixed what they and the maintainer's review found: the
idempotency key and the causation lookup of a renamed step use its original id, lease rows follow a renamed step, and
the startup check also refuses orphaned types. Settled as G70-G80. Part C is the gate below: E1 on two instances. C1
(`ReconciliationFaultGateIT`, about 75 s) runs E1 on two instances sharing one database and passes the first four
faults: a node crashed in step 2 after a checkpoint (the other node takes the attempt over when its lease runs out and
resumes at the checkpoint), in step 4 inside a rollback-only chunk, and in step 7 inside the transactional apply before
it commits, and a database restart in step 7 (every session ended, connections refused for 2 s). Each completes
`APPLIED` with no chunk applied twice, exact balances and no `global_order` hole. C1 also settled `upgradeAll`'s
`retryLater` (G76) and fixed the lease re-keying of a swap rename (G81). Settled as G81-G84. C2
(`ReconciliationUpgradeGateIT`, about 100 s with the 1 M line run) passes the rest: a version deployed mid-run, one node
at a time (the running instance stays on version 1, a new start gets version 2, a node with only version 1 is refused
at startup while a version 2 instance runs and starts in the allow mode); an instance waiting for approval upgraded to
version 2 across two renamed step ids (`match`, and `approval` with its timer); the same file uploaded on both nodes
at once (one workflow, one report); and 1 000 000 lines on a pool of 12 per node with `maxConcurrent` 4 (about 56 s,
peak 8 active connections per node). Every fault of both halves ends with the shared checks of
`AbstractTwoNodeReconciliationIT`: completion, no chunk applied twice, exact balances, the report, no dead letter and
no `global_order` hole (0 in every run). C2 moved E1's test seams out of its public API, made a crash wait for no
apply to be committing, and made the registry refuse one class registered for two versions. Settled as G85-G89.

- Side-by-side registration, routing by the version in `WorkflowStarted`, `start(...)` choosing the highest version
  unless one is named.
- The missing-version startup check against `wf_instances`, `allow-missing-versions`, `VERSION_MISSING`.
- `WorkflowUpgrade` and `StepIdMap`: the upgrade transition, refusal while an attempt is running, carrying pending
  timers and scheduled activities over under mapped ids, cancelling a dropped step's timer, mapping in-flight queue
  messages, and the pre-commit replay through the new version (the shadow runner from phase 1 against the mapped
  history).
- Divergence: `WorkflowDiverged`, `DIVERGED`, and `Resume`.

**Gate: E1 survives every listed fault on two instances:** an instance killed in steps 2, 4 and 7; a database restart
in step 7; a new version deployed mid-run; a waiting instance upgraded across a renamed step id; the same file
uploaded twice; a 1 M line file with `maxConcurrent` 4 under a fixed pool size.

## Phase 8: history length and live shadow runs

- Snapshots of the folded state (and the DSL journal) every N events through the event log's snapshot support,
  `maxHistoryEvents`, and `continueAsNew` with the generation scheme from phase 0.
- **Measure open question 2** (where the journal lives) with a 50+ step workflow: transition time with and without
  snapshots. Record the numbers in the design document.
- `workflows.shadow(workflowId)`: the live history loaded read-only, then continued in shadow.

**Status: done 2026-12-11 (parts A, B and C).** Split in three parts.

- **8A, done:** snapshots and the history limit. `wf_snapshots` written every `snapshotEvery` entries (default 100)
  in the transition's transaction, holding the engine's bookkeeping, the prefix's upgrades and the definition's state
  (the DSL journal; other definitions opt in with `snapshotState()`); a transition loads the snapshot plus the tail and
  falls back to the full history whenever the snapshot cannot be used. `maxHistoryEvents` (default 10 000). Open
  question 2 measured and answered (design G96). `ShadowRun.snapshotEvery(n)` and equivalence tests over E1, E2 and a
  64-step DSL flow; `HistorySnapshotsIT` on PostgreSQL, a corrupt row included. Settled as G90-G97. The instances view
  still reads the full history (G95).
- **8B, done:** `continueAsNew` with the generation scheme from phase 0 (G3). `Effect.ContinueAsNew` and
  `ctx.continueAsNew` append `WorkflowContinuedAsNew` to generation n and, in the same transaction, start generation
  n+1 (stream `<workflowId>~<n+1>`, same version and business key), move the head row, delete the old generation's
  snapshot and lease rows, deliver the signals generation n left unconsumed to the new generation, and enqueue its
  first effects. Old-generation messages are acknowledged
  and ignored; everything addressed by id reaches the head's generation; the view keeps one row per id. Shadow runs
  follow continues. Tests: `TransitionLoopTest`, `StepWorkflowTest`, `ContinueAsNewIT`. Settled as G98-G104.
- **8C, done:** `shadow(type, id)` from a live instance, plus `shadow(type, id, version)`, `shadow(definitionClass, id)`
  and `shadow(definition, id)` (an unregistered version) for the manual pre-deploy check. The current generation's
  history is read once without a lock and writes nothing; the shadow replays its facts through the chosen version at
  their recorded times (read through recorded upgrades), checks each fact's effects against the history as an upgrade
  does (`UpgradeReplay.mismatch`, `ShadowOutcome.Diverged` on a contradiction), then resolves the open steps by stub
  (a claimed attempt in progress included) and continues on virtual time from the last entry. A completed instance
  replays to its result; a failed, terminated or diverged one is refused. Tests: `LiveShadowRunTest`,
  `LiveShadowIT` (every table unchanged after a shadow). Settled as G106-G110.

## Phase 9: admin API and admin UI

- `DurableWorkflowsApi` SPI, its rows in `EssentialsAdminApiSpec`, a controller in `spring-boot-starter-admin-api`,
  kept in step (the one-contract rule). Roles `WORKFLOW_READER`, `WORKFLOW_WRITER`.
- Operations: list and filter, get with history, signal, cancel, terminate, retry a step now, resume, upgrade one or
  every instance of a version, start a shadow run, count per version.
- Admin UI *Workflows* page (Thymeleaf and vanilla JS, as the rest of the admin UI): the list and the per-instance
  timeline.
- **9A, done:** the admin API, in **unreleased modules** (maintainer decision QP-0ce9f12906), not in the published
  admin modules (`admin-api-spec`, `spring-boot-starter-admin-api`, `spring-boot-starter-admin-ui`,
  `admin-api-client-java`, all unchanged). `DurableWorkflowsApi`/`DefaultDurableWorkflowsApi` in
  `durable-workflows` (package `api`, no Spring); roles as plain names in `DurableWorkflowsRoles`
  (`essentials_workflow_reader`, `essentials_workflow_writer`; `ESSENTIALS_ADMIN` does both); payload types sent as
  JSON only from the registry's allow-list (`WorkflowPayloadTypes`, never `Class.forName`). The REST controller,
  auto-configuration and a hand-written OpenAPI fragment with a parity test live in the new
  `spring-boot-starter-durable-workflows-admin` (`skipPublishing`). The engine gained `resume(type, id)` (queues a
  `Resume`), `history(type, id)` and `WorkflowDefinition.signalTypes()`; the replay check skips an engine-written
  `WorkflowFailed` (`byEngine`). Tests: `DurableWorkflowsApiTest`, `LiveShadowRunTest`, `DurableWorkflowsApiIT`,
  the starter's controller and fragment tests. Settled as G115-G122.
- **9B, done:** the admin UI *Workflows* page as a contributed view of the console, in a second unreleased module,
  `spring-boot-starter-durable-workflows-admin-ui` (`skipPublishing`); `spring-boot-starter-admin-ui` unchanged. A
  `ContributedAdminView` bean (`WorkflowsAdminView`: id `workflows`, required role `WORKFLOW_READER`, capability
  `write` = `WORKFLOW_WRITER`) adds the nav entry, section and assets under `/essentials-admin/contrib/workflows/`;
  `workflows.js` registers the view with `EssentialsAdmin.registerView` and uses only `window.EssentialsAdmin`. An
  earlier draft (branch `wip/phase9b-ui`) replaced the console's `AdminUiController`; dropped for the extension point.
  Instance list (type, version and status filters, paging, running counts per version with upgrade-all), detail
  (instance summary, last error, next timer, steps with attempts, the timeline with payloads only when returned), the
  writer actions behind confirmation dialogs, a shadow form with the trace. Tests: `WorkflowsUiContractParityTest`
  (page paths against the OpenAPI fragment, both directions; only `window.EssentialsAdmin` names),
  `WorkflowsAdminViewRenderTest` (the console's template with and without the reader role), the auto-configuration
  test. Settled as G130-G133.
- **Folding into the published modules (the release that ships durable workflows):**
  1. Move `WORKFLOW_READER`/`WORKFLOW_WRITER` into `EssentialsSecurityRoles` with the same role names, and switch
     `DefaultDurableWorkflowsApi` to `validateHasAnyEssentialsSecurityRoles`.
  2. Add `DurableWorkflowsApi` to `EssentialsAdminApiSpec.API_INTERFACES`, its DTOs to `DTO_CLASSES`, and one row per
     operation with tag `durable-workflows`, translated from the module's OpenAPI fragment
     (`META-INF/essentials/durable-workflows-admin-openapi.json`); regenerate the published contract.
  3. Move `DurableWorkflowsController` and its 409 advice into `spring-boot-starter-admin-api` (package
     `adminapi.rest`), register the controller bean in `EssentialsAdminApiAutoConfiguration` and its contract tag in
     the startup summary; add the `durable-workflows` dependency there as `provided`.
  4. Move the 9B UI page into `spring-boot-starter-admin-ui` (as a contributed view or a built-in one; steps in
     `spring-boot-starter-durable-workflows-admin-ui/CLAUDE.md`); delete that module and its `<module>` line.
  5. Regenerate `admin-api-client-java` from the new contract.
  6. Delete `spring-boot-starter-durable-workflows-admin` and its release exclusions; add release notes.

## Phase 10: starter, documentation, plugin

- `spring-boot-starter-durable-workflows`: registers definitions by class (instantiated by the starter, never as beans
  with dependencies), `@WorkflowActivity` beans, queue consumers, the instances view and the schema contributor with
  `properties.getSchema().getMode().schemaOwnership()`; `essentials.workflows.*` properties. Check that
  `spring-configuration-metadata.json` is generated (`-proc:full`).
- Activity token signing on by default (design G111): an `essentials.workflows.activity-tokens.*` property holds the
  current key and the previous keys (base64 secrets, from a secret store, never logged); the starter calls
  `setActivityTokenKeys` and refuses to start without a key unless signing is switched off explicitly; a property maps
  onto `setAcceptUnsignedTokens` for the rollout.
- Move E1 onto the starter.
- `LLM/LLM-durable-workflows.md`, the remaining ESS trap entries (at least once for external activities, the hidden
  side effect in `run`, swallowed suspension), the plugin's references regenerated, a new `plugin.json` version.
- Plugin skill support: an automation slice can be a workflow.
- **10A, done:** `spring-boot-starter-durable-workflows` (`skipPublishing`): auto-configuration on top of the event-log
  starter, `essentials.workflows.*` properties with signing on by default, definitions by class (property list and
  `WorkflowDefinitionRegistrar`, definition beans refused), the admin module wired after it, `ApiShadowResult.resultType`,
  `Builder.setPageTransactions` for the instances view under Spring transactions.
  Tests: `DurableWorkflowsAutoConfigurationTest`, `DurableWorkflowsStarterIT`. Settled as G134-G140.
- **10B, done:** E1 is a Spring Boot application (`ReconciliationApplication`, `application.yml`) on the PostgreSQL,
  event-log and durable-workflows starters; the activities and `AccountView` are component-scanned beans and the
  definition is registered through a `WorkflowDefinitionRegistrar`. `ReconciliationApplicationIT` boots it and imports a
  file; the fault, upgrade and 500k gates run on two Spring Boot contexts against one database, every assertion kept.
  Booting E1 found two starter bugs, both fixed: the instances view wrote through `context.handle()`, which the Spring
  page transactions do not bind, and an unset token-key placeholder was reported as invalid Base64. The baseline
  comparison's line counts and the example's README follow the new code.
- **10B follow-ups (maintainer decision):** E1 gets the workflows admin page through the admin UI's contributed-view
  extension point (once that lands), and a small Thymeleaf + vanilla JS page of its own: upload a generated file, list
  imports with their status, approve or reject at step 6, view the report.
- **Written ahead of the release (2026-12-29, maintainer request):** `LLM/LLM-durable-workflows.md` and
  `components/durable-workflows/README.md`, both marked unreleased, with their rows in the module indexes.
- **Deferred to the release:** the ESS trap entries, the plugin skill support above, and taking the unreleased markings
  out of those docs and index rows.

## Phase 11: performance gate

- E2 in the trading demo on the `event-log` profile: one workflow per order at the order-flow generator's rate.
- Compare transitions per second and step-to-step latency against a hand-written reactor-plus-queue process, with
  equal burst counts (p99 is noisy, so compare like for like).
- Hundreds of thousands of workflows waiting on T+2 timers; the demo's fault scripts with nothing left stuck.
- **Measure open question 4** (timer lateness under load) and document the number.

**Gate: E2 meets the performance gate.** The gate's numbers are set before the run, in this document, once phase 3's
first measurements show the order of magnitude.

No transition rate or latency had been measured when phase 11 started, so the gate is relative: E2 (one workflow per
order) against a hand-written reactor-plus-queue process that does the same steps, measured in the same trading demo
run with equal burst counts. Set with the maintainer on 2026-12-13, before any run:

| Measure | Gate |
|---|---|
| Throughput | E2's transitions per second at least 50 % of the baseline's steps per second |
| Step-to-step latency | p50 at most 2× the baseline's; p99 at most 3×, gated only when both sides ran the same burst count (p99 is reported always) |
| Timer lateness (open question 4) | p99 at most 1 s with 200 000 workflows waiting on T+2 timers |
| Faults | the demo's fault scripts leave 0 stuck instances and 0 dead-lettered messages |
| Instances view | lag p99 at most 2 s (re-checks G95's full-history reads and G96's snapshot interval) |

**First run, 2026-12-13/14: the gate is not met.** Two rows fail (timer lateness, instances view lag under volume);
the fault row was not run, because the plan says to stop at a failing row. Nothing in the engine was tuned.

How it was measured: `WorkflowPerformanceGateIT` in `examples/essentials-trading-demo` (`_durable_workflows/`, its
`CLAUDE.md`), one Spring context on the `event-log,workflows` profiles against a Testcontainers PostgreSQL 18.4 (pool of 60,
shard-owned queues, 4 parallel consumers per side), on the devcontainer (8 cores, 15 GB). E2's activities are
transactional stubs; the baseline is a locked state row plus one queue message per step, each message in one
transaction. Both write one journal row per step (`wfgate_steps`, `clock_timestamp()`), which every number below is read
from. A burst is 5 000 self-filled orders started at once from 16 threads, each running start, reserve, submit, fill,
settlement timer (1 s), settle: six transitions on E2, six handled messages on the baseline. Two rounds per side after a
discarded warm-up of 500, alternating who goes first. Command:
`mvn verify -pl examples/essentials-trading-demo -Ddemo.its -Dbenchmark.run=true -Dit.test=WorkflowPerformanceGateIT -DskipUTs -Dfailsafe.failIfNoSpecifiedTests=false -Dfailsafe.forkCount=1`.

| Measure | Measured | Verdict |
|---|---|---|
| Throughput | E2 1 220 transitions/s (1 548 and 1 007 per round) against the baseline's 1 612 steps/s (1 987 and 1 356): **0.76** | pass |
| Step-to-step latency | start-to-reserve and reserve-to-submit gaps, 10 000 per burst, both sides at 5 000 orders per burst. p50 E2 5 696 ms against 2 849 ms: **2.00×**; p99 14 367 ms against 8 225 ms: **1.75×**. The absolute values are queueing behind a 5 000-order burst, not a quiet hop | pass (p50 at the limit) |
| Timer lateness | 200 000 E2 workflows filled and waiting on their settlement timer, T+2 compressed to 2 hours (a business day per hour; only the input's dates are compressed, the engine's timers run on the real clock); then 2 000 probe orders at 50/s with settlement 5 s ahead. Lateness = `TimerFired.at - TimerStarted.dueAt` from each probe's history: p50 10 ms, **p99 4 979 ms**, max 22 007 ms | **fail** (gate 1 s) |
| Faults | not run (stopped at the failing rows). `run-faults.sh` takes `EXTRA_PROFILES=event-log,workflows` and reports stuck instances and the workflow queues' dead letters after the run. The gate run itself ended with 0 dead letters on both queues and 0 failed instances | not measured |
| Instances view | a measuring trigger on `wf_instances` records `clock_timestamp() - updated_at` per row written. During the bursts p99 1 475 ms (max 1 548); while the 200 000 population was built and the probes ran, **p99 25 091 ms** (max 97 550, 683 132 rows) | **fail** under volume (pass during the bursts) |

Also seen, and not yet explained: building the 200 000 waiting workflows took 5 258 s, about 150 transitions/s against
the 1 000-1 500 of the bursts, so the engine slows as instances and delayed messages accumulate (200 000 pending
settlement timers plus 200 000 cancelled day-close timer messages still queued until due). That, the view lag and the
timer lateness may share one cause; it needs a profile before anything is changed. Rounds vary by about 1.5× on both
sides (the second round is slower), so ratios near a limit (p50 at 2.00×) are not a margin.

**Volume profile, partial (2026-12-14; maintainer: profile first, no engine change).** `WorkflowVolumeProfileIT`
(`-Dbenchmark.run=true`) builds the waiting population in stages (25k, 50k, 100k). Each stage logs its rate,
pg_stat_statements' top statements with generic plans, sampled wait events, pool waits, table sizes, the engine queue's
ready and delayed messages and the view lag. Only stage 0 completed before the machine was shut down:

| Stage | Rate | Pool | Wait events (active backends per sample) | Engine queue | View lag |
|---|---|---|---|---|---|
| 0: 25 000 waiting | 206 orders/s, 824 transitions/s (start, reserve, submit, fill); the starts returned after 13.7 s, the work drained after 121 s | no waits for a connection; 18 of 60 active on average | CPU 4.38, LWLock:WALWrite 0.61, IO:WalSync 0.28, Client:ClientRead 0.24 | 0 ready, 50 000 delayed (25k settlement and 25k cancelled day-close timers) | p50 49 ms, p99 7 686 ms |

So far: at 25k the rate is already below the bursts' 1 000-1 500/s, and the view lag p99 is above the 2 s gate. The
pool is not the limit. The database is mostly on CPU with some WAL flush wait. pg_stat_statements' top statements were
not captured: the stage's table-size query failed (fixed in a0184faec).

**Volume profile, complete (2026-12-15).** Two runs of `WorkflowVolumeProfileIT`, stages 25k/50k/100k, then 1 000
timer probes with 100 000 workflows waiting. The second run differs only in
`-Dessentials.durable-queues.queue-metrics-enabled=false`.

| Run | Stage 0 (25k) | Stage 1 (50k) | Stage 2 (100k) | Timer lateness at 100k | Whole test |
|---|---|---|---|---|---|
| Default (queue metrics on) | 963 tr/s | 445 tr/s | 259 tr/s | p50 296 ms, p99 21 275 ms | 1 141 s |
| Queue metrics off | 3 109 tr/s | 3 668 tr/s | 3 664 tr/s | p50 1.9 ms, p99 14 861 ms | 146 s |

**Cause 1: the slowdown under volume (confirmed).** Foundation's `DurableQueuesMicrometerInterceptor` calls
`getQueuedMessageCountsFor` after every `QueueMessage`, `QueueMessages`, dead-lettering and delete, to refresh its gauge.
On the shard-owned queues that is `ShardOwnedStorage.unorderedDepth()`: a `count(*)` over every row the queue holds,
delayed rows included. So each enqueue costs time in proportion to the queue's size, and the whole population costs its
square. Measured: 4.0 ms per call with 50 000 delayed rows, 12.8 ms at 100 000, 31.2 ms at 200 000; at stage 2 that one
statement took 6 240 s of database time in 773 s of wall clock, over 90% of the database's work, which is the CPU in the
wait events. The interceptor is on by default whenever a `MeterRegistry` exists
(`essentials.durable-queues.queue-metrics-enabled`, default `true`), so this hits every application with Actuator and
deep queues, not only workflows. With it off the rate is flat across stages, the pool stays at about 12 of 60, and view
lag during the probes is p99 40 ms.

- *Fix, on `main` in its own branch:* read the gauges when they are scraped (a `Gauge` over a supplier, cached for a
  short interval so concurrent scrapes share one read), never on the enqueue path. The counters (processed, handled,
  retried, dead-lettered) stay per operation. Release note: behaviour change for anyone reading the gauge right after
  an enqueue. Re-run cost: this profile (about 3 minutes once fixed) plus the gate (about 1.5 hours with the 200k
  population, likely much less once fixed).

**Cause 2: timer lateness tail (inferred from the code, not yet confirmed).** p50 is 2 ms, so a timer is normally
delivered on time; the p99 of 15 s comes from a path that waits for a backed-off sweep. In `ShardOwner` a newly
enqueued delayed row is invisible to the cursor read and becomes a pending hole. `chaseHoles` re-reads at most
`maxHolesPerChase` (8) holes per chase, with a visibility filter (the `seq = ANY($3)` statement: 47 387 calls, 0 rows),
and abandons a hole after `holeExpiry` (10 s). `nextVisibleAtNanos`, the only other trigger, is refreshed in
`sweepFromHead` alone, and the sweep backs off to `maxSweepInterval` (30 s) on a quiet shard. With 250 probes pending
across 16 shards a shard holds more than 8 delayed holes, the rest expire, and their timers wait for the next sweep.

- *Confirm first:* log `holesAbandoned` and `headSweeps` per shard during the probe phase (the metrics exist in
  `ShardOwnerMetrics`); cause 2 holds if abandoned holes match the late probes.
- *Fix, on `main` in its own branch, in `postgresql-queue-shard-owned`:* when a cursor read books new holes, refresh
  `nextVisibleAtNanos` from `millisUntilNextVisible` (one index-only statement, only on reads that booked a hole), so a
  delayed row's due time is known without a sweep. The same in `OrderedShardOwner`. Lowering `maxSweepInterval` would
  hide it at a constant cost on every quiet shard, so it is not proposed.

The view lag row: at 100k it passed in both runs while probes ran (p99 74 ms and 40 ms). During the population build
p99 reached 5-11 s, because 25 000-50 000 orders were started at once; that is queueing behind the build, not lag at
rest. The gate row measured it during the build, which is why it failed with 25 s; it needs re-reading after cause 1
is fixed.

Profile harness gap: `EXPLAIN (GENERIC_PLAN)` through `JdbcTemplate` fails ("bind message supplies 0 parameters"), so
no plans were captured. It needs a simple-protocol connection. Not needed for the causes above.

**Fixes and gate re-run (2026-12-15).** Decided with the maintainer: fix both causes on `main` branches.
`fix/queue-metrics-gauge-at-scrape` (2d1cb4bd0) reads the queue gauges at scrape time. `fix/shard-owner-delayed-row-wake`
(1fe3dc2ff, c2b20539a, 5a42db819) runs the head sweep when the next delayed row comes due and returns each shard's or
unit's next due time with the existing cursor read, so a delayed row is delivered on time without an extra statement
(A/B against the cost ITs: within the base's run-to-run range; the ordered loaded case went from 3.47-3.52 to 3.05-3.24
read statements per message). Neither is merged yet; both were verified together on a throwaway branch
(`tmp/phase11-verify`: this branch plus both fixes).

Volume profile with both fixes, queue metrics on: 3 053 / 3 601 / 3 755 transitions/s at 25k / 50k / 100k waiting
(was 963 / 445 / 259); timer lateness at 100k p50 16 ms, p99 96 ms, max 502 ms (was p99 21 s).

Gate with all three fixes (433 s, was about 1.5 hours):

| Measure | Measured | Verdict |
|---|---|---|
| Throughput | E2 3 241 transitions/s against the baseline's 5 174 steps/s: **0.63** (the baseline gained more, because it also paid the metrics interceptor) | pass |
| Step-to-step latency | p50 E2 1 595 ms against 748 ms: **2.13×**; p99 4 137 ms against 2 178 ms: 1.90× | **fail** (p50 above 2×) |
| Timer lateness | 200 000 waiting (built in 316 s), 2 000 probes: p50 0.14 ms, p99 2.7 ms, max 81 ms | pass |
| Faults | not run (stopped at the failing rows) | not measured |
| Instances view | during the bursts p99 1 005 ms: pass. While the 200 000 population was built and the probes ran: p50 14.2 s, **p99 58.0 s** | **fail** under volume |

0 dead letters on both queues, 0 failed instances. The view lag under volume is now the main open problem: the
population is built at about 630 orders/s (2 500 transitions/s), and the instances view falls behind it (G95's
full-history reads and G96's snapshot interval are the suspects). The p50 ratio failed because the baseline improved
more than E2.

Both queue fixes have since merged to `main` (#93 and #94) and are on this branch.

**Final run, 2026-12-15/16: the gate is met.** `WorkflowPerformanceGateIT` on this branch with the fixes below (log
`gate-q11b.log`, 326 s), then the fault scripts (`faults-<fault>.log`). All logs are in
`/home/vscode/durable-workflows-handoff/phase11-profile/`.

| Measure | Measured | Verdict |
|---|---|---|
| Throughput | E2 3 447 transitions/s against the baseline's 4 809 steps/s: **0.717** (gate at least 0.5) | pass |
| Step-to-step latency | p50 E2 1 555 ms against 899 ms: **1.73×** (gate at most 2×); p99 3 627 ms against 2 456 ms: **1.48×** (gate at most 3×) | pass |
| Timer lateness | 200 000 waiting, 2 000 probes: p50 0.30 ms, **p99 20.6 ms**, max 159 ms | pass |
| Faults | no fault, F-1, F-2, F-4 and F-5 pass every check (`faults-none.log`, `faults-F-1.log` and so on). F-3 passes on `faults-F-3d.log`, after the two fixes in (e) below. In every run 0 stuck workflow instances and 0 dead letters on `wf:OrderLifecycle` and `wfgate-baseline` | pass |
| Instances view | during the bursts p99 153 ms; while the 200 000 population was built and the probes ran p50 30 ms, **p99 156 ms**, max 286 ms (gate p99 at most 2 s; was 58 s) | pass |

0 dead letters on both queues, 0 failed instances.

### What fixed the gate

- **(a) Fewer round trips per transition (e1802dc83).** The snapshot read is folded into the heads lock (`LEFT JOIN
  wf_snapshots`, `FOR UPDATE OF h`), the separate savepoint release is gone, and immediate enqueues are batched.
  Measured: 16.9 to 15.2 statements per step. On its own it is within noise on p50. `snapshotEvery` stays at 100: E2's
  histories are about 9 events, so a lower interval only adds snapshot writes.
- **(b) The instances view folds a page (c9a1db80f).** `InstanceViewFold` keeps an LRU of `HistoryView`s and folds a
  page of events onto them instead of re-reading each instance's history, with one batched upsert per page. Idle
  rebuild went from 5 913 to 21 160 rows/s. Changed since: the LRU holds `StatusView`s, which keep no payloads and no
  closed steps (F-456); the rate was not measured again.
- **(c) View pages as large as a catch-up read (982dbc6e4).** The build's remaining 3.3 s p99 came from catch-up reads
  of 500 events applied in 5 transactions of 100. A page is now the whole catch-up read.
- **(d) A stale test (6e5796d7f).** `WorkflowLimitsOnShardOwnedQueuesIT` expected retries, but shard-owned queues
  dead-letter permanent errors on the first delivery since #85.
- **(e) The fault harness.** The load driver's steady-state fallback now skips bursts the fault overlapped (d1a3468a6).
  The gate's feed dated a workflow start from `Instant.now()` at delivery, so an `OrderPlaced` redelivered after
  `kill -9` started the workflow with a different input and was dead-lettered as a conflicting start (7 messages in
  `Inbox:OrderWorkflowFeed`). It is now dated from the stored event's timestamp (fcde26222). The general lesson: a start
  made from an event must be a function of the event alone, or a redelivery is a different start.

Also checked and dropped as a fix: the hole-chase statement (`seq = ANY(...)`) uses the primary key. The measurement IT
`WorkflowStepLatencyProfileIT` stays uncommitted.

**Phase 11's gate is passed.** All gated phases (0-11) and E3's rewrite step are done.

**Resume here:** what remains is the release work, which waits for the event log to leave preview (decision P4):
fold the admin modules into the published ones (the steps under phase 9), write the ESS trap entries, the
plugin's skill support and the release notes, take the unreleased markings out of the docs, and remove `skipPublishing`
(phase 10, "Deferred to the release"). The branches `design/durable-workflows` and `feature/phase11-round-trips` are not pushed;
the maintainer pushes them. After the push the worktree `.claude/worktrees/phase11-round-trips` can be removed.

## Review feedback (2026-12-17)

Two points from a review, each built on the branch with its tests. Design: `docs/design/durable-workflows.md`,
*Versioning* point 3b (G142-G150) and *Settled for a visual representation* (G151).

- **Upgrading data.** `WorkflowUpgrade.payloads()` converts the input, requests, results and signals once, inside the
  upgrade transition, and records the changed values (and a converted request's activity type) in `WorkflowUpgraded`.
  Every upgrade appends `UpgradeAnnounced` (`Fact.Upgraded`), where the newer version schedules a step that fetches
  data the older one never held. `ShadowRun.upgrade(...)` previews an upgrade. Fixed on the way: the queue position of
  messages queued after `WorkflowUpgraded` (G150). Tests: `WorkflowUpgradePayloadsTest`; `WorkflowUpgradeIT` on
  `ConvertingUpgradeFlow`.
- **A visual representation.** A definition is code (D5), so it cannot be read as JSON; the admin page draws an
  instance's own path from its history (the *Flow* card, no API change). Fixed on the way: the instance detail's steps
  now follow an upgrade's step id map (`ApiWorkflowStep.scheduledAs`, state `DROPPED`); a renamed step used to lose its
  later attempts and stay `OPEN`. Tests: `DefaultDurableWorkflowsApiStepsTest`.
- **Next, not started:** the observed flow per version (design *Later*).

## Decisions (2026-12-11)

Decided with the maintainer on 2026-12-11.

| # | Decision | Consequence for the plan |
|---|---|---|
| P1 | **E3 waits for a webshop port** (design open question 8). The webshop is ported to `main` and the event log as separate work; E3 is added after phase 10. *Amended at E3:* E3 uses the existing Java step DSL from Kotlin, not a new Kotlin DSL (the Java DSL reads well enough from Kotlin; see the E3 comparison, "Kotlin and the Java DSL"). | E3 is no gate of phases 0-11. Phase 0 writes only E1 and E2 |
| P2 | **The `WorkflowId` is the business key** (design open question 3). `wf_instances.business_key` is an optional column for display, unindexed. | Phase 6's table shape; no lookup API by business key |
| P3 | **No dry-run for eagerly appending handlers** (design open question 7). The rollback-only activity refuses the append with a clear exception; an in-memory Decider dry-run is not built. | Phase 5 builds the refusal only; revisit when a user asks |
| P4 | **Durable workflows ship only after the event log leaves preview** (D3 as written). | Work may merge to `main`, but no release entry announces the module until the event log is out of preview; until then its `NEXT_VERSION_RELEASE.md` entries stay out of the published notes |

## What changed from the design's sketch

- **The DSL moved up, to phase 2.** It is pure, needs no database, and E1 is written in it. In the sketch it came after
  the phase that was supposed to run E1 end to end.
- **The E1 gate moved from phase 3 to phase 5.** E1 needs heartbeats and checkpoints, fan-out in chunks and the
  rollback-only activity, which the sketch did not place in any phase. They are now in phases 4 and 5.
- **The instances view moved before versioning.** The missing-version startup check reads it.
- **The fault gate moved to the versioning phase.** Two of E1's faults (a new version deployed mid-run, an upgrade of a
  waiting instance) need versioning.
- **The basic shadow runner is in phase 1.** It is the in-memory transition loop plus stubs and a virtual clock, and
  phases 0-2 test everything through it. Only the shadow run from a live instance waits for persistence (phase 8).
- **Transactional activities come before external ones.** That gives a complete, testable chain in phase 3, before
  leases and heartbeats add their moving parts.
- **History length and the admin surface got phases of their own**, and the starter is the last functional phase,
  because every earlier phase is testable without Spring.
