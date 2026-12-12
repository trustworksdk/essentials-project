# Trade reconciliation import (durable workflows example E1)

A counterparty sends a file of cash and position lines, one per external account reference. The import must post every
line to our `Account` aggregates exactly once and produce a report. It has to survive a node crash at any point, a
database restart, other writers changing the same accounts while it runs, and a new version of the workflow being
deployed while imports are in flight.

This example builds that import on Essentials durable workflows, as a Spring Boot application. The package `baseline`
builds the same import by hand without durable workflows, for comparison
(`docs/design/durable-workflows-e1-baseline-comparison.md`).

The example is not released; it lives in the repository to show the shape of a real workflow and to carry the
durable-workflows gate tests.

## Walkthrough

### 1. The business flow

The workflow is `ReconciliationImport`. Its `run(...)` method is plain sequential Java: every `ctx.step(...)` is a
durable checkpoint whose result is recorded in the workflow's history, so after a crash the workflow replays its history
and continues from the first step that has not completed, without executing finished steps again.

Step 1 happens before the workflow starts: `ReconciliationImports.importFile` stores the file in `recon_files` and
starts the workflow in the same unit of work. The workflow id is `recon-<sha256 of the file>`, so uploading the same
file twice starts one import.

| # | Code in `run(...)` | What it does | What makes it durable |
|---|---|---|---|
| 2 | `step("parse", ...)` | Reads the file into staging rows | Heartbeats a line-offset checkpoint, so another node that takes over resumes mid-file. Its lease is `reconciliation.parse-lease-duration`. A malformed file fails at once (`PARSE_RETRY` marks `MalformedReconciliationFileException` non-retryable) |
| 3 | `step("match")` | Matches lines to accounts and builds one command per account; unmatched lines become breaks | All of an account's lines fold into one command, so two chunks never touch the same account and a file never drifts against itself |
| 4 | `forEachChunk("preview", ..., 8)` | Dry-runs each chunk of 1 000 commands, at most 8 in parallel | Rollback-only: nothing is appended. Each chunk records the event order it expects per account |
| 5 | `checksPass(...)` | Trailer line count and cash total, previewed total, no negative balance, at most 50 breaks | Pure code with no I/O, so it is deterministic when the workflow replays |
| 6 | `awaitSignal("approval", 4 h)` | Only when the checks fail: waits for a person to approve or reject | A durable timer: after 4 hours the `escalate` step runs, after another 20 hours without a decision the import is rejected |
| 7 | `forEachChunk("apply")` and the drift loop | Posts each chunk | Locks the accounts' event stream heads and compares them with the previewed event orders before appending anything. A chunk that drifted (another writer changed an account) is previewed and applied again, up to 3 rounds |
| 8 | `step("await-view")` | Waits until `AccountView` has caught up past the last apply | An activity retried up to 60 times, instead of a polling loop |
| 9 | `step("report")` | Writes the report | A failure after step 7 started produces `PARTIALLY_APPLIED`, naming exactly which chunks were applied |

Three rules the code follows:

- **Step ids are part of the contract.** Ids such as `"preview#drift-2-17"` key the history. Changing them changes the
  workflow's shape, which is why version 2 (`ReconciliationImportV2`, test sources) is a separate class registered with a
  `WorkflowUpgrade`.
- **Large data stays in tables.** The `recon_*` tables, keyed by workflow id, hold lines, commands and reports. The
  history holds only references, counts and totals, so it stays small for a million-line file.
- **A workflow definition has no injected services.** It only orchestrates; the work happens in activities. The starter
  refuses a `WorkflowDefinition` declared as a Spring bean, and `ReconciliationChecksTest` enforces the rule with ArchUnit.

### 2. The Spring Boot wiring

The application is `ReconciliationApplication` plus `src/main/resources/application.yml`. Two starters do most of the
wiring:

| Provided by | Beans |
|---|---|
| `spring-boot-starter-postgresql` (via the event-log starter) | Hikari `DataSource`, Spring transactions, the schema harness, durable queues, `LifecycleManager` |
| `spring-boot-starter-postgresql-event-log` (`essentials.event-log.enabled=true`) | `EventLog`, its `EventLogEventStore`, the Spring-aware unit-of-work factory, the page transactions and lifecycle of view processors such as `AccountView` |
| `spring-boot-starter-durable-workflows` (`essentials.workflows.enabled=true`) | The engine (`DurableWorkflows`), the `WorkflowRegistry` with every `@WorkflowActivity` bean, the workflow tables, activity-token signing |

What `ReconciliationApplication` adds is what is particular to this example:

- `ReconciliationSchema`: the example's own `recon_*` tables, applied by the schema harness together with the starters'.
- `CausationRecordingMapper`: replaces the starter's event mapper, so every account event records the workflow step that
  wrote it.
- The `Account` repository, registered on the event store.
- A `WorkflowDefinitionRegistrar` that registers `ReconciliationImport` with its parse lease.
- A `DurableWorkflowsCustomizer` for the redelivery policy (every 100 ms, up to 50 times), which has no property.

Component scanning picks up the seven activities, `AccountView` and `ReconciliationImports`, the service the rest of an
application would call (open accounts, import a file, approve, reject, status, report).

Configuration (`application.yml`):

- `RECONCILIATION_DB_URL`, `RECONCILIATION_DB_USER`, `RECONCILIATION_DB_PASSWORD`: the PostgreSQL database.
- `RECONCILIATION_ACTIVITY_TOKEN_KEY`: Base64 of at least 32 random bytes. Activity tokens are signed by default, and the
  application refuses to start without a key. Never commit a real key.
- The connection pool is 24: one pool serves the application, the engine and the event log.

Several instances can share one database: the durable queues and the engine's leases divide the work between them. The
multi-node tests run two such contexts against one database.

### 3. Activities and `ReconciliationSteps`

Every step in `run(...)` calls an activity: a Spring bean annotated `@WorkflowActivity("Reconciliation.<Name>")` that
implements `Activity<Request, Result>`. The request and result types are records in `ReconciliationMessages`; they are
what the history records, so they hold ids, counts and totals, never rows.

The activities are thin. Each one takes what it needs from its `ActivityContext` (the workflow id, the step id, an
idempotency key, the last checkpoint) and calls one method of `ReconciliationSteps`, which holds the domain work and
knows nothing about workflows, activities or queues. The hand-built baseline calls the same methods, so the two
versions differ only in how they drive the steps.

The annotation states the guarantee each step needs, and the engine provides it:

| Activity | Annotation | Why |
|---|---|---|
| `ParseFileActivity` | not transactional | Inserts each batch of 10 000 lines in its own short transaction, then heartbeats a `ParseCheckpoint` with the next line. A retried or taken-over attempt starts from `ctx.lastCheckpoint(...)`; inserts are `ON CONFLICT DO NOTHING`, so lines a lost attempt wrote after its last checkpoint are skipped |
| `MatchLinesActivity` | not transactional | Runs its own transaction: reads the staged lines through a server-side cursor on one connection and inserts commands 1 000 at a time on another, so memory stays bounded. A retry deletes the import's commands and starts over |
| `PreviewChunkActivity` | `transactional = true, rollbackOnly = true, maxConcurrent = 4` | Adjusts the loaded accounts to see the result, then the engine rolls the unit of work back: nothing is appended and no `global_order` is drawn |
| `ApplyChunkActivity` | `transactional = true, maxConcurrent = 4` | Appends in the same unit of work that records the step as completed, so a chunk is applied exactly once with the workflow's progress |
| `EscalateActivity` | `transactional = true` | Inserts by `ctx.idempotencyKey()`, so a retried attempt does not escalate twice |
| `AwaitAccountViewActivity` | not transactional | Throws `AccountViewBehindException` until the view has caught up; the step's retry schedule (60 attempts) is the wait loop |
| `WriteReportActivity` | `transactional = true` | The report id is the workflow id plus the step id, so each report step writes one report |

`maxConcurrent` caps how many attempts of an activity run at once on a node, whatever `forEachChunk` asks for.

The drift check in `ReconciliationSteps.apply` is the part that keeps the account events free of holes. Before
appending anything it locks the event log's stream head row of every account in the chunk (`SELECT ... FOR UPDATE`,
in account order, so two applies never deadlock) and compares each head's event order with the one the preview
recorded. If any account moved, the chunk changes nothing and reports `drifted`, and the workflow previews it again.
Otherwise the locks hold until the step commits, so a concurrent writer waits and then fails its own optimistic check.
Without the lock, an account changed late in a chunk would roll back the appends already made to the accounts before
it, and each rolled-back append would leave a `global_order` hole that holds back every `CONTIGUOUS` subscriber of
`Accounts` until the reader resolves it.

### 4. `AccountView`

`AccountView` is an `EventLogViewProcessor`, the event log's `CONTIGUOUS` view processor: it sees the `Accounts`
events in `global_order`, with no gaps, and updates `recon_account_view` in the page's own transaction. Under Spring
that transaction is a Spring transaction, so its `JdbcOperations` writes join it and the view moves past an event
exactly when its row changes. The event-log starter wires it from its `EventLogProcessorDependencies` and starts and
stops it with the application.

Each row keeps `last_event_order`, and the updates are guarded by it (`WHERE last_event_order < ?`), so an event
delivered twice is applied once. Step 8 compares that column with the event orders the apply recorded per command
(`recon_staging_commands.applied_event_order`): when no applied account is behind, the import can report a balance
that a reader of the view will also see.

The view is also why holes matter in this example: a `CONTIGUOUS` subscriber stalls behind a hole in the aggregate
type's `global_order`. A dry run that appended and then rolled back, or an apply that rolled back half a chunk, would
stall it. The gate tests assert there is no hole.

### 5. The baseline

Package `baseline` builds the same import without durable workflows, from what Essentials ships today: an
event-sourced `ReconciliationProcess` aggregate on the event log, one durable queue whose handlers
(`ReconciliationProcessHandlers`) advance it one step per message, delivery delays for the timers, and approve and
reject commands. It uses the same `ReconciliationSteps`, chunking, checks, rollback-only dry run (`RollbackOnlyPreviews`)
and drift check, and it is hand-wired without Spring (`BaselineReconciliationApp`).

It is correct, and its own crash test shows it. What it lacks is what the engine adds: an answer for a step that never
succeeds, process-level versioning, a process-level dry run and a view of where each import is. Its orchestration is
about 1.8 times the workflow version's. `docs/design/durable-workflows-e1-baseline-comparison.md` compares the two in
detail, including what the baseline does more simply.

## Tests

| Test | What it proves |
|---|---|
| `ReconciliationApplicationIT` | The application boots from its starters and configuration, imports 2 500 lines exactly once, and refuses to start without a token key |
| `ReconciliationImportIT` | One-node smoke test with a strict no-hole check over the account events |
| `ReconciliationGateIT` | 500 000 lines with concurrent load on a tenth of the accounts: drift rounds, no `global_order` hole, exact balances, a pool of 12 never exhausted |
| `ReconciliationFaultGateIT` | Two nodes; a node crashes in steps 2, 4 and 7, and the database restarts in step 7; each import completes exactly once |
| `ReconciliationUpgradeGateIT` | Version 2 deployed node by node mid-run, an upgrade of an instance waiting for approval, the same file uploaded on both nodes at once, 1 000 000 lines |
| `BaselineReconciliationIT`, `BaselineReconciliationCrashIT` | The hand-built baseline gives the same results |

All `*IT` tests need Docker.
