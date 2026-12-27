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
appending anything it locks the stream head of every account in the chunk with `EventLogEventStore.lockStreamHeads`
(in account order, so two applies never deadlock; the locks join the step's unit of work) and compares each head's event order with the one the preview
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

## Running the page

`web/ReconciliationController` serves a small page (Thymeleaf templates in `templates/reconciliation`, vanilla JS and
CSS in `static/reconciliation`, no JavaScript build) for trying the import by hand. Start a PostgreSQL database and run
`ReconciliationApplication` (its `main` method, from the IDE) with these environment variables:

```bash
RECONCILIATION_DB_URL=jdbc:postgresql://localhost:5432/reconciliation   # the defaults, from application.yml
RECONCILIATION_DB_USER=reconciliation
RECONCILIATION_DB_PASSWORD=reconciliation
RECONCILIATION_ACTIVITY_TOKEN_KEY=<Base64 of 32 random bytes, e.g. from: head -c 32 /dev/urandom | base64>
RECONCILIATION_HTTP_PORT=8080   # optional, 8080 is the default
```

Open <http://localhost:8080/reconciliation>. Note that no action on the page is authenticated: it is an example, and
anyone who can reach the port can approve an import.

- **Open demo accounts** opens 20 accounts (`demo-account-0` to `-19`, counterparty refs `DEMO-0` to `DEMO-19`, 10 000.00
  each) in one unit of work. It is offered only while they are not open.
- **Generate and import** writes a file with `ReconciliationFileGenerator` against the demo refs and imports it
  (`ReconciliationImports.importFile`). With **Make the checks fail**, a fifth of the lines reference no account, so a
  file of more than 250 lines has over 50 breaks and the import waits at step 6.
- **Upload and import** imports a file you choose; a file without a valid trailer is refused with its error.
- **Imports** lists the 50 newest files (`ReconciliationImports.recentImports`: a row in `recon_files` is one import,
  id `recon-<sha256>`) with the workflow status and current step, refreshed every 3 seconds. An import waiting for a
  decision shows **Approve** and **Reject** forms, which send the step 6 signals.
- The import's link shows its workflow status and, once the last step has run, its report: outcome, chunks applied, the
  chunks not applied and the note.

### The Essentials admin console

The application also serves the Essentials admin console (`spring-boot-starter-admin-api` and
`spring-boot-starter-admin-ui`, with the durable workflows API and view from `spring-boot-starter-durable-workflows-admin`
and `spring-boot-starter-durable-workflows-admin-ui`) at <http://localhost:8080/essentials/admin>; the page header links to
it. Its **Workflows** view lists the `ReconciliationImport` instances (filter by type, version and status, running counts
per version), and for a clicked instance shows its status, current step, steps and attempts, last error and the timeline
of facts, effects and engine records, with the operator actions (signal, cancel, terminate, retry, resume, upgrade) and
a shadow run. The other views show the durable queues, the event log subscriptions and the PostgreSQL statistics.

The admin API authenticates nobody: it asks the application's `EssentialsAuthenticatedUser` and
`EssentialsSecurityProvider` beans. E1 has no login, so by default the starters' no-access beans apply: the console
loads, shows no view, and every API call is refused (401). To use it on your laptop, start with

```bash
RECONCILIATION_DEMO_ADMIN_ENABLED=true   # or -Dreconciliation.demo-admin.enabled=true
```

which activates `web/DemoAdminSecurity`: every request is the local user `local-demo-admin` holding every role
(`essentials_admin` and the workflow reader, writer and payload reader roles), and a warning is logged at startup.
**Never set this property anywhere but a laptop**: anyone who can reach the port could then terminate workflows, purge
queues and release locks. A real application supplies its own two beans, backed by its own authentication.

### Several instances: `run-instance.sh`

`run-instance.sh` runs one instance from the command line, the way the trading demo's script does, so you can start
several against one database and watch them share the work:

```bash
# once, and again after changing a durable-workflows module: the instance runs offline from ~/.m2
./mvnw -o install -DskipTests -DskipDependencyCheck=true -pl examples/durable-workflows-reconciliation -am

examples/durable-workflows-reconciliation/run-instance.sh 1   # http://localhost:8080/reconciliation
examples/durable-workflows-reconciliation/run-instance.sh 2   # http://localhost:8081/reconciliation (another terminal)
```

For instance `n` the script:

- starts PostgreSQL from `compose.yml` if it is not running (`postgres:18.4`, host port 5433 so it can run beside the
  trading demo's database on 5432; user, password and database `reconciliation`). It outlives the instances:
  `docker compose -f examples/durable-workflows-reconciliation/compose.yml down` stops it, and `-v` also deletes the data.
- uses one activity token key for every instance, because an instance must verify the tokens another one issued.
  Unless `RECONCILIATION_ACTIVITY_TOKEN_KEY` is set, it generates a key once into
  `target/run-instance/activity-token.key` (`mvn clean` deletes it; a new key only invalidates the tokens of imports in
  flight).
- serves HTTP on port `8079 + n` and names its PostgreSQL sessions `recon-n` (`application_name`, visible in
  `pg_stat_activity`). The engine's worker id is the JVM's `pid@host`, which already differs between processes.
- turns on the demo admin user, so the admin console works at once. Set `RECONCILIATION_DEMO_ADMIN_ENABLED=false` to
  run with the secure default.
- runs with full JIT (`spring-boot:run` otherwise limits the JVM to C1 for a faster start).

`RECONCILIATION_DB_URL`, `RECONCILIATION_DB_USER` and `RECONCILIATION_DB_PASSWORD` override the database. Ctrl-C stops
an instance gracefully. Every instance's page and console show the same imports: start a large import on instance 1,
stop instance 1 with Ctrl-C while it runs, and instance 2 finishes the import from the last checkpoint.

## Tests

| Test | What it proves |
|---|---|
| `ReconciliationApplicationIT` | The application boots from its starters and configuration, imports 2 500 lines exactly once, and refuses to start without a token key |
| `ReconciliationPageIT` | The page against the real application: demo accounts, an upload, two generated files waiting at step 6, one approved and one rejected, and their reports |
| `ReconciliationImportIT` | One-node smoke test with a strict no-hole check over the account events |
| `ReconciliationGateIT` | 500 000 lines with concurrent load on a tenth of the accounts: drift rounds, no `global_order` hole, exact balances, a pool of 12 never exhausted |
| `ReconciliationFaultGateIT` | Two nodes; a node crashes in steps 2, 4 and 7, and the database restarts in step 7; each import completes exactly once |
| `ReconciliationUpgradeGateIT` | Version 2 deployed node by node mid-run, an upgrade of an instance waiting for approval, the same file uploaded on both nodes at once, 1 000 000 lines |
| `BaselineReconciliationIT`, `BaselineReconciliationCrashIT` | The hand-built baseline gives the same results |

All `*IT` tests need Docker. `ReconciliationControllerTest` covers the page's wiring with `ReconciliationImports` mocked, without Docker.
