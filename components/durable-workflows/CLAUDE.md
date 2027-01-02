# durable-workflows

Durable workflows on the event log. **Not released:** `skipPublishing` keeps it off Maven Central until the event log
leaves preview (decision P4). Design: `docs/design/durable-workflows.md` (its "Settled ..." sections override
earlier sections). Plan and phase status: `docs/archive/durable-workflows-implementation-plan.md`.
Consumer docs: `LLM/LLM-durable-workflows.md` and `README.md`; a changed API, default, property, meter or role moves there too.

- Package `dk.trustworks.essentials.components.workflows`: core API in the root (`WorkflowDefinition`, `Fact`, `Effect`,
  `DurableWorkflows`, `WorkflowRegistry`), `activity`, `dsl` (step DSL), `upgrade`, `shadow`, `engine` (transition loop,
  `HistoryStore`, history records), `persistence` (`EventLogDurableWorkflows`, `EventLogHistoryStore`, `WorkflowJson`,
  `DurableWorkflowsSchemaContributor`, the queue messages).
- Phases 1-5 (done): the in-memory loop, shadow runner, registration checks, step DSL and determinism guards,
  plus persistence: history on the event log, `wf:<name>` queues, transactional, external and asynchronous activities
  (claim, lease rows in `wf_activity_leases`, heartbeats, `ActivityDeadline`, `completeActivity`/`failActivity` with an `ActivityToken`, G33-G45, G105),
  timers, start/signal/cancel/terminate/status; compensation and cancel with compensation (status `CANCELLING`, G46-G47,
  G51-G52), the limits `maxScheduledPerTransition`/`maxPayloadBytes` (`engine.TransitionLimits`,
  `WorkflowLimitExceededException`, G49; an activity `Failure` is cut, never refused: `TransitionLimits.bounded`, called
  before the definition decides, so replay sees the same text) and rollback-only activities (`persistence.RollbackOnlyActivities`, G50).
  E1 gate at scale: `ReconciliationGateIT` in `examples/durable-workflows-reconciliation`.
- Phase 6 (done): the instances view `wf_instances` (`persistence.WorkflowInstancesView`, a `ViewProjection` per
  `wf_<name>`, G59-G65; its cache `InstanceViewFold` holds up to 10 000 `engine.StatusView`s per type, never `HistoryView`s,
  which keep every step's request: new input to `HistoryView.toStatus` must survive `statusOnly`/`applyStatusOnly`, test
  `StatusViewTest`), `DurableWorkflowsQueries` with the read-time `VERSION_MISSING` overlay (never stored, G67; a status
  filter compares the stored `status` column plus the registration, never the overlay's `CASE`, which no index serves), the
  business key (`StartOptions`, `WorkflowStarted.businessKey`, G66), `WorkflowId` refusing `~` (G68) and the meters
  (`persistence.MicrometerWorkflowMeters` behind the package-private `WorkflowMetrics`, G69). `micrometer-core` is
  `provided`: the engine must never touch a Micrometer class unless `setMeterRegistry` was called; keep Micrometer
  types out of `EventLogDurableWorkflows` except the builder's field and that one construction. Transition and attempt
  counts go through `Tx` and are recorded after commit (`MetersCallback`), never inside the savepoint that may retry.
- Phase 7 parts A and B (done): versions side by side, `upgrade`/`upgradeAll` (one range of ids per call, G76) with `StepIdMap`, `Resume` of a diverged
  instance, the missing-version startup check (also for orphaned types: an engine sharing a database with other
  types' running instances needs `setAllowMissingVersions(true)`), G70-G80. The history is never rewritten: read it
  through `engine.UpgradedHistory`; a view's events of a renamed step are new objects, so never look an entry up by
  identity (`Tx.eventIdOf` finds an open step's entry by its stored position, `HistoryView.openStepOrder`). A step's idempotency key is
  `<type name>:<EventLogHistoryStore.streamId(id, generation)>:<original step id>` (`Tx.idempotencyKey`, G78), `%` and `:` escaped in each part, plus `:<n>` from the second scheduling under one stored id on (`HistoryView.openStepScheduling`; only an upgrade that dropped or renamed the earlier step makes one): generation and type keep keys apart, version stays out so an upgrade keeps the key. ITs: `WorkflowUpgradeIT` on `UpgradeFlow`. Upgrading data (G142-G150, design point 3b): `WorkflowUpgrade.payloads()` (`upgrade.PayloadConversion`) runs once in the upgrade transition and its changed values are recorded in `WorkflowUpgraded.payloads` (`upgrade.ConvertedPayload`, by stored position); `UpgradedHistory.map` reads them, so the view and every worker see converted values. After `WorkflowUpgraded` the transition appends `UpgradeAnnounced` (`Fact.Upgraded`) and the effects the newer version decides for it. `ShadowRun.upgrade(...)` previews an upgrade on an in-memory copy, through `shadow.UpgradePreview`, which also backs `shadowUpgrade(type, id, toVersion)` and the read-only `checkUpgradeAll` (G152); keep every preview on that one class so it judges the replay as the real upgrade does (it does not apply the engine's limits, such as `maxHistoryEvents` and `maxPayloadBytes`). The registered upgrades are listed read-only by `DurableWorkflowsApi.getUpgrades` (`ApiWorkflowUpgrade`: renames, drops, `PayloadConversion.describe()` lines), shown in the admin console's *Upgrades to* column. Tests `WorkflowUpgradePayloadsTest`. Part C (done): the E1 gate on two
  instances with faults (`ReconciliationFaultGateIT`, `ReconciliationUpgradeGateIT`); the registry refuses one definition class registered for two versions (G87).
- Phase 8 part A (done): history snapshots (`engine.HistorySnapshot`, `engine.SnapshottedHistory`,
  `persistence.WorkflowSnapshots`, table `wf_snapshots`) and `maxHistoryEvents` (`TransitionLimits.checkHistorySize`,
  checked on every append but `terminate` and a continue). A snapshot is a cache: every path that reads an entry the snapshot covers
  loads the full history through `SnapshottedHistory`, so new code may index the history freely, but the hot paths
  (`HistoryView.of`, the loop's fold, `UpgradedHistory` id mapping) must stay on the snapshot. `Tx.entries` then holds
  only the tail from `Tx.entriesOffset`. The start of an open step or a pending timer (its event id, its original step
  id) is found by its position (`HistoryView.openStepOrder` / `pendingTimerOrder`, part of the snapshot) and read alone
  through `Tx.entryAt`: never index the history for it, or each attempt of a fan-out loads every entry. Only definitions with `snapshotState()` true are snapshotted (every
  `StepWorkflow`). Equivalence: `ShadowRun.snapshotEvery(n)`; tests `HistorySnapshotsTest`, `HistorySnapshotsIT`.
- Phase 8 part B (done): `continueAsNew` with stream generations (design G98-G104). A `TransitionLoop` and a
  `HistoryStore` address one generation (`generation(int)`; generation n > 0 is stream `<workflowId>~<n>`,
  `EventLogHistoryStore.streamId(id, n)`). In `EventLogDurableWorkflows.transition` every body must use `tx.loop` /
  `tx.store` (bound to the head row's generation), never the generation 0 `loop` / `historyStore`. A transition whose
  last appended entry is `WorkflowContinuedAsNew` goes through `continueAsNew(type, id, tx)` instead of the normal
  tail (snapshot, leases, enqueue). `TransitionLoop.continueAsNew` starts the next generation, refuses a first
  decide that continues again, and delivers the signals the closed generation left unconsumed
  (`WorkflowDefinition.unconsumedSignals`, G99); it returns a `Continuation`, which spans several generations when a
  carried signal continues as new again. Tests `ContinueAsNewIT`, `StepWorkflowTest`, `TransitionLoopTest`. Fixes after 8B: an async result is delivered with the
  attempt's `activity.ActivityToken` (`ctx.token()`; type, id, generation, step, attempt; URL-safe `toString()` /
  `parse`), so a late answer of a closed generation is recorded as `FactIgnored` in that generation's stream, never
  taken by the next one, which reuses step ids and attempts (G105, `ActivityAttempts.staleGeneration`); ignored answers from
  outside recorded once per step + attempt (`FactIgnored.attempt`, `HistoryView.hasIgnoredAnswer`; any new path that
  ignores one must check it before appending); `start` also
  accepts the generation 0 input (G101); a continue is exempt from `maxHistoryEvents` (G104).
  Phase 8 part C (done): `shadow(type, id)` from a live instance (G106-G110). `EventLogDurableWorkflows.liveShadow`
  reads the head generation's history without a lock and hands it to `ShadowRun.fromHistory`; `DefaultShadowRun`
  replays the mapped facts, checks each against the history with `UpgradeReplay.mismatch` (the upgrade's own check,
  keep the two on one rule) and reports `ShadowOutcome.Diverged` instead of throwing, then continues from the open
  steps. A live shadow must never write: `LiveShadowIT` fingerprints every table. Tests `LiveShadowRunTest`, `LiveShadowIT`.
  Any existing instance can be shadowed (G110): one stopped by an engine record (terminate, diverged)
  ends at its stop with `ShadowOutcome.Terminated`/`Diverged`, never continuing past it.
- Signed activity tokens (G111-G113, optional): `activity.ActivityTokenKeys` (current + previous keys, key id, >= 32-byte
  secret) and `activity.ActivityTokenSigner` (HMAC-SHA256, `MessageDigest.isEqual`). The engine holds one signer
  (`none()` without keys) and hands it to both activity contexts, so `ctx.token()` is `wt2` when keys are set;
  `completeActivity`/`failActivity` call `tokenSigner.verify` before anything else. Every refusal has the same message
  (`ActivityTokenSigner.REFUSED`): never add the reason, the key id or any key material to it or to a log line.
  `setAcceptUnsignedTokens` is the rollout's mixed mode. Phase 10's starter turns signing on by default from a property.
  Tests `ActivityTokenSignerTest`, `ExternalActivityIT`.
- A queued transition that breaks a limit is dead-lettered on its first delivery by both `PostgresqlDurableQueues` and
  the shard-owned queues: since #85 the shard-owned adapter applies the same built-in permanent-error list
  (`WorkflowLimitsOnShardOwnedQueuesIT`). Exception (G49): `MessageDeliveryErrorHandler` of engine's redelivery policy
  answers `MessageDeliveryVerdict.RETRY` for it, as `alwaysRetryOn(...)` does for types it lists (`alwaysRetry()` does
  not); then redelivered until policy's redeliveries run out.
- A queue message of an instance whose version is not registered (allow-missing-versions) never throws to the queue:
  `EventLogDurableWorkflows.waitForVersion` acknowledges it and queues an identical copy delayed by the redelivery
  policy's capped schedule (metadata `versionMissingWaits`), so it never dead-letters (G153, test
  `WorkflowUpgradeIT.a_message_of_a_missing_version_waits_beyond_the_redelivery_cap_and_never_dead_letters`).
- A `RunActivity` that found no free permit carries `persistence.PermitWait` in its metadata (`permitActivityType`,
  `permitWaits`): its next deliveries are queued again before any transition while no permit of that type is free, except
  every 10th, which runs the transition because the type may be stale after an upgrade (G35). The early check never takes
  a permit; only `claim` does. Tests `ExternalActivityEngineTest`, `ExternalActivityIT` (`messages_waiting_for_a_permit_...`).
- Signal id (G156, optional): stored on `HistoryEvent.SignalReceived`, never on `Fact.SignalReceived` (definitions match its
  one component). Travels beside the fact in `engine.FactDetails`, as business key does; code that replays or copies a
  `FactEvent` must keep it (`FactDetails.of(event)`, which also skips the duplicate check: a carried signal's id is in
  `WorkflowStarted.previousSignalIds` too). Dedup: `HistoryView.hasReceivedSignal`, ids this generation
  received plus its `WorkflowStarted.previousSignalIds` (scope: G156). Max length (`FactDetails.MAX_SIGNAL_ID_LENGTH`) checked
  in `FactDetails.ofSignal` only, never in constructor: recorded id must always replay. `unconsumedSignals` returns payloads only; `TransitionLoop.withIds` finds their ids. New `HistoryView` field = bump
  `WorkflowSnapshots.FORMAT`. Tests `TransitionLoopTest`, `StepWorkflowTest`, `ContinueAsNewIT`.
- Dead letters per instance (G155): `DurableWorkflows.deadLetters(type, id)` reads one page (`MAX_DEAD_LETTERS_EXAMINED`)
  of `wf:<name>`'s dead letters, matches current generation; never page further (pages are read by
  position, so dead letters that come or go between two reads shift them). `getInstance` returns null `deadLetters` when read fails; `getInstances` does not show them. New queue message type: add to
  `EventLogDurableWorkflows.addresses`. Tests `EventLogDurableWorkflowsTest`, `DurableWorkflowsApiTest`, `WorkflowLimits*IT`.
- A rollback-only attempt holds a second pooled connection while it runs (its own unit of work on a virtual thread):
  size test pools for two connections per parallel consumer.
- A closed step's lease row is **closed, not deleted** (`ActivityLeases.close`, column `closed`): it stays until the
  instance stops (`deleteInstance`) or a later scheduling of the same step id claims it (the claim reopens it with no
  checkpoint). A due `ActivityDeadline` reads the row first without a lock (`ActivityLeases.find`,
  `ActivityAttempts.attemptClosed`): closed, fenced or another attempt's row is acknowledged with no transition. No
  row at all still goes the locked way and times a current attempt out (G39). Every other lease statement (`renew`,
  `lock`, `fence`) skips closed rows, so they act as absent; keep it so for any new one. Tests:
  `ExternalActivityEngineTest`, `ExternalActivityIT` (`a_finished_attempts_deadline_finds_its_row_closed...`,
  `a_current_attempt_whose_lease_row_is_missing_still_times_out`).
- Retention (G154): `DurableWorkflows.purgeStopped(type, stoppedFor, maxInstances)`, SQL only in
  `persistence.StoppedInstancePurge`. Deletes `wf_instances` + `wf_snapshots` rows; never the `wf_instance_heads` row
  (history stays, so `start` without a head row would append to it). Never add `DIVERGED` to its statuses (resumable),
  never drop its generation match (a continued generation shows as `COMPLETED`). Not on the admin SPI. Tests:
  `WorkflowInstancesViewIT` (`a_purge_...`, `a_purged_...`), `ContinueAsNewIT` (late async result).
- `Builder.setParallelConsumers(WorkflowName, int)` overrides the handler count of one type's `wf:<name>` queue;
  `start()` refuses an override for an unregistered type (`EventLogDurableWorkflowsIT`).
- External activities run with no unit of work: a heartbeat and the completion each take a connection only for their own
  statement. Lease SQL lives only in `ActivityLeases`. `stop()` waits up to the shutdown grace period (G45); test
  engines use 1 s (`AbstractWorkflowIT`), so a test must release every latch an activity waits on.
- `StepJournal` is mutated in place by `evolve`; never share one between folds (the double run folds twice).
- **The history is a JSON contract.** `engine.HistoryEvent` records, the `Fact` kinds and the `persistence` queue
  messages each have a golden document in `src/test/resources/workflow-golden` (`HistoryJsonGoldenTest`). Never
  regenerate or edit one (sole exception: `WorkflowStarted.json` gained `businessKey` in phase 6 while the module was unreleased, G66), never rename a record, component or nested type (the record class names are the persisted
  event types). A new record gets a new document: run the test once with `-Dworkflow.golden.write=true`, which writes
  only missing documents.
- Never bare `mapper.valueToTree(payload)` on a history payload: the token buffer refuses a `NumberType`'s
  `writeNumber(String)` (`Amount`) with `StreamWriteException`. Use `WorkflowJson.toTree` / `RequestEquality.toTree`
  (`valueToTree` fast path, string round trip only on that exception); found by E3, test `RequestEqualityTest`.
  Root cause in `types-jackson3`'s `NumberTypeJsonSerializer`, a separate fix.
- `WorkflowJson.mapper()` serializes the history (class names for `Object` payloads, G28); the persistent engine compares
  requests with `RequestEquality.json` (G4), and so does a live shadow (`fromHistory`, G114); only a shadow from an input
  (`ShadowRun.of`) keeps `typeNameAndEquals()`.
- Every persistent transition runs in a savepoint and locks its `wf_instance_heads` row first (G25). The transition's and the
  activity's savepoints are taken on the unit of work (`unitOfWork.savepoint(...)`), never on the JDBI handle: only
  then does a rollback also drop the events appended, the aggregates registered and a rollback-only mark set since
  (`TransactionalActivityRollbackIT`). A queued transition still marked at its end throws (`requireCanCommit`): committing
  a marked unit of work rolls back silently, and the queue then deletes the message. A savepoint is forgotten once rolled back to: never `releaseSavepoint` after
  `rollbackToSavepoint`. Queue messages are plain `Message`s,
  not `OrderedMessage`s (G26). The crash-point seams are `persistence.TransitionSeams` (package-private).
- ITs (`*IT`, Docker): `TransitionCrashPointIT` is the phase-3 gate, `ExternalActivityIT` (on `ExternalFlow`) phase 4's;
  phase 5's are `CompensationAndCancelIT`, `WorkflowLimits*IT` and `RollbackOnlyActivityIT` (on `PhaseFiveFlow`, one
  step workflow whose input picks the scenario). E2 runs on both queue engines (`OrderLifecycleOn*IT`). The module has no Spring on its class path; the ITs prove `EventLogEventStore` works without
  it (fixed upstream in #84).
- E1 (reconciliation import) lives in `examples/durable-workflows-reconciliation` since phase 5 B1, with its shadow
  test, activities and ITs; that module depends on this one, never the reverse. E2 (trading order lifecycle,
  withdrawal) lives in `src/test/java/.../examples` as a specification; since phase 11 a copy of the order lifecycle runs in the trading demo
  (`examples/essentials-trading-demo`, `_durable_workflows/e2`), kept in step by hand: change the spec here first.
  E2 has a version 2 (`OrderLifecycleV2`: step `submit` and timer `day-close` renamed) and its upgrade
  (`OrderLifecycleV1ToV2`), proven by `TradingUpgradeTest`; the demo copies both to show an upgrade from the console.
  The shadow tests of both run since phase 2; never delete them.
- Definitions are pure: no clock, no services, value-type fields only. Business-calendar dates go in the input.
- Never change `postgresql-event-log`, `postgresql-event-log-processor`, `foundation` or `eventsourced-aggregates` as
  part of a workflow phase: a gap there is its own additive change.
- Phase 9A (done): the admin SPI in package `api` (`DurableWorkflowsApi`, `DefaultDurableWorkflowsApi`, `Api*` DTOs,
  `DurableWorkflowsRoles`, `WorkflowPayloadTypes`), G115-G122. Unreleased like the rest of the module (QP-0ce9f12906):
  the published admin modules do not know it; the REST side is `spring-boot-starter-durable-workflows-admin`. Payload
  type names from callers go through `WorkflowPayloadTypes` only, never `Class.forName`. Engine additions:
  `DurableWorkflows.resume`/`history`/`instanceHistory`, `WorkflowDefinition.signalTypes()`, `WorkflowFailed.byEngine`.
  `getInstance` reads the history once (`instanceHistory`) and returns one timeline page (null `offset` = last page, G119);
  steps cover the whole history. Build payload JSON only for that page and only for a payload reader.
  Roles (`DurableWorkflowsRoles`): `essentials_workflow_reader` for reads and shadow runs, `essentials_workflow_writer`
  for changes, and `essentials_workflow_payload_reader` (G124), which gates no operation but decides whether
  `getInstance`'s timeline payloads and `shadow`'s result and trace payloads come back (as the queues'
  `QUEUE_PAYLOAD_READER` does); without it they are null or `<redacted TypeName>`, the type names kept.
  Also gates `getInstance`'s `deadLetters.lastError` (G155): null without it, `lastErrorType` stays (null unless the text
  starts with a package-qualified class name ending in `Exception` or `Error`).
  `essentials_admin` has all three. Reasons and timeline summaries go to every reader: name steps and payload types in
  them, never concatenate a `Fact`, an `Effect` or a payload. Same for engine exception messages (they end up in logs and a
  queue message's delivery error): values go to DEBUG log. Replay or payload conversion that throws: only the thrown
  exception's class name in the reason, the exception itself to DEBUG log (live shadow's `NonDeterministicWorkflowException`
  instead: fixed "is not deterministic" reason, its message to DEBUG log). Exception: an ignored fact's summary shows the fact to a
  payload reader and `redacted(Fact)` to others. A shadow stub may name `exceptionType` (G125): `shadow.StubFailure` writes it into
  `Failure.exceptionType` without loading a class.
