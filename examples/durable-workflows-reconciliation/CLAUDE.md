# durable-workflows-reconciliation

E1 of the durable workflows design: a trade reconciliation file import, built as a runnable example on
`durable-workflows`. Not released: it is excluded in the root `pom.xml` `excludeArtifacts`, the release workflow's `-pl`
list and its own `skipPublishing` (keep all three in step). Plan and phase status:
`docs/archive/durable-workflows-implementation-plan.md`, Phases 5 and 7.

- `ReconciliationImport` is the workflow (step DSL), steps 2-9 of the design's E1 table. Step 1 (store the file, start
  the workflow) is `ReconciliationImports.importFile`, in one unit of work; the file's sha256 is the workflow id's suffix.
- The main code is a Spring Boot application (`ReconciliationApplication`, `application.yml`): the event-log and
  durable-workflows starters provide Hikari, the schema harness (`ReconciliationSchema` is the only DDL), the event log
  and `EventLogEventStore`, durable queues and the engine; the application adds the `Account` aggregate, the causation
  mapper, the CONTIGUOUS `AccountView`, the `@Component` activities and `ReconciliationImports` (the entry point).
  One pool serves the application, the engine and the event log. Several instances may share one database.
- The multi-node ITs drive `ReconciliationApp` (test sources): one node is one `SpringApplicationBuilder(ReconciliationApplication.class)`
  context with the test's settings as properties (pool size, `ApplicationName` = node name, parse lease,
  `essentials.durable-queues.*`) and beans (an `EventLogObserver`, a lowest-precedence `DurableWorkflowsCustomizer`,
  the faulty activities, a `BeanPostProcessor` wrapping the `DataSource`). Nodes share no JVM state; `close()` closes
  the context.
- Large data stays in the `recon_*` tables keyed by workflow id; the history carries references, counts and totals.
- `LineMatcher` folds all of an account's lines into one command, so a chunk never shares an account with another and
  a file never drifts against itself: drift comes only from load outside the import.
- `PreviewChunkActivity` is rollback-only: it adjusts loaded accounts and discards them, appending nothing (so no
  `global_order` hole). `ApplyChunkActivity` first locks every account's event-log stream head
  (`EventLogEventStore.lockStreamHeads`, in `aggregate_id` order, joining the unit of work; it returns each stream's last
  event order) and compares it with the previewed order, reporting drift before anything is appended. Never move the
  drift check after an append: the appends happen at commit, one account at a time, and an account that changed late
  in the chunk rolled back the earlier appends, leaving a `global_order` hole per event (measured: 3 rolled-back
  applies, 1 609 holes in one gate run). The head locks are held to commit, so a concurrent writer waits and then
  loses its own optimistic check, which draws no `global_order`.
- A malformed file fails the parse step at once: `MalformedReconciliationFileException` is in the step's non-retryable
  types (`ReconciliationImport.PARSE_RETRY`).
- `MatchLinesActivity` keeps memory bounded: it reads the lines through a cursor on a second connection
  (`Jdbi.open()`) and inserts commands 1 000 at a time on the transaction's connection. Never insert on a connection
  whose cursor is still open.
- `ReconciliationImportIT` is the one-instance smoke test (Docker): 2 500 lines, strict no-hole assertion over the
  whole `Accounts` event table (there is no other writer).
- `ReconciliationGateIT` is the phase 5 gate (Docker, about 45 s): 500 000 lines against 50 000 accounts on one
  instance, with background load on a tenth of the accounts, so chunks drift and are applied in drift rounds. It
  asserts at least one drift, `APPLIED` or a correct `PARTIALLY_APPLIED` report, `oldest_candidate_age` 0 for
  `Accounts` during steps 4-5 (through an `EventLogObserver` bean, passed to `ReconciliationApp.builder`), no
  `global_order` hole anywhere in the `Accounts` event table, every balance in the caught-up view, and a fixed pool of
  12 never exhausted. `-Dreconciliation.gate.lines=...` changes the
  size.
- `ReconciliationFaultGateIT` is phase 7's fault gate, first half (C1; Docker, about 75 s): two `ReconciliationApp`
  nodes (`nodeName` recon-node-a/b) share one database, each with its own pool, event log, queues and engine, on a
  100 000 line file (`-Dreconciliation.faults.lines=...`). One fault per test: a node crashed in step 2 after a
  checkpoint (the other resumes at the checkpoint, asserted through the attempts' start lines), in step 4 inside a
  rollback-only preview, in step 7 inside the apply before its commit, and a database restart in step 7. Each checks
  completion, no chunk applied twice (account events = openings + applied commands), the report, exact balances in
  the caught-up view, and no `global_order` hole. A crash waits until no apply of the victim is inside its commit
  (`FaultPlan.committing`), so ending its sessions cannot roll back drawn `global_order`s.
- `ReconciliationUpgradeGateIT` is the gate's second half (C2; Docker): a version deployed mid-run, one node at a time
  (the running instance stays on version 1, a new start gets version 2, a node with only version 1 is refused at
  startup while a version 2 instance runs, and starts with `setAllowMissingVersions(true)`); upgrading an instance
  waiting for approval (step 6) across two renamed step ids; the same file uploaded on both nodes at once; and
  1 000 000 lines with `maxConcurrent` 4 on a pool of 12 per node (`@DisabledIfSystemProperty(loadtest.skip)`).
  Both gate classes extend `AbstractTwoNodeReconciliationIT` (container, schema reset, two nodes, accounts, `restart`
  for a rolling deploy) and end with its `assertImportedExactlyOnce(node, ids...)`: the account event count and the
  balances are table-wide, so pass every import of the test; it also asserts no dead-lettered message.
  Close a live node mid-run only through `closeOutsideApplyCommits` (`restart` does): a clean `close()` does not
  drain in-flight queue handlers, so an apply caught inside its commit rolls back after drawing `global_order`s and
  leaves holes (measured: 413 and 549 in two runs). The node's default `CloseGate` faults hold later applies before
  their commit and wait for the ones inside it.
- Version 2 of the workflow is `ReconciliationImportV2` in the test sources: its own class (a copy of `run` with
  `match` and `approval` renamed), registered with its `WorkflowUpgrade` as beans (a `WorkflowDefinitionRegistrar`
  and a `WorkflowUpgrade`, `ReconciliationUpgradeGateIT.WITH_V2`; the definition class itself must not touch Spring), as a deployment ships a new version. `ReconciliationImport` stays `final`
  with no hooks for later versions; the registry refuses one class registered for two versions.
- A node that registers only version 1 throws `IllegalStateException` on a version 2 transition and the queue
  redelivers it (`RedeliveryPolicy.fixedBackoff(100 ms, 50)`: at least 5 s of redeliveries). Keep a test's overlap of
  version 1-only and version 2 nodes under that; the dead-letter probability for a longer overlap is in the javadoc of
  `ReconciliationUpgradeGateIT.V1_ONLY_OVERLAP`.
- Test seams stay out of the public API: `ReconciliationFaults` is a package-private interface, and the builder's
  `faults(...)` and `dataSources(...)` are package-private. Faults replace the scanned parse, preview and apply
  activity bean definitions with their `FaultyActivities` subclasses (a `BeanDefinitionRegistryPostProcessor`; the
  starter registers them with the superclass's merged `@WorkflowActivity`). A crash is the test's `simulateCrash` (through
  `CrashableDataSource` in the test sources): connection requests fail, the node's sessions are ended by
  `application_name` with `pg_terminate_backend`, then the pool is closed and the components stopped. Never replace it
  with `close()`: a clean stop is not a crash. The database restart is `ALLOW_CONNECTIONS false` plus ending every
  session, run from the `postgres` database; a container restart would move the mapped port.
- `ReconciliationApp.Builder.start()` throws the root cause when the context fails to start (the missing-version
  check's `IllegalStateException`); Spring has closed the context by then.
- Fault-test timings come from the builder: `parseLeaseDuration` (3 s in the fault gate, the engine's 1 minute
  otherwise; every node sharing a database must use the same) and `queues(messageHandlingTimeout, maxClaimRefreshDuration)`
  (5 s, with a 2 minute claim refresh so a live node keeps its claims), which is how long a crashed node's claimed messages
  wait before the other node gets them.
- The page is `web/ReconciliationController` (Thymeleaf `templates/reconciliation`, vanilla JS in `static/reconciliation`,
  no auth by design). It lists imports from `recon_files` through `ReconciliationImports.recentImports` and treats
  `WAITING_TIMER`/`WAITING_SIGNAL` with no open step as waiting for approval: a `WorkflowStatus` names no signal, and
  step 6 is E1's only wait. Add another wait to `ReconciliationImport` and that must change. Tests:
  `ReconciliationControllerTest` (MockMvc, mocked facade), `ReconciliationPageIT` (Docker; its own class because
  `ReconciliationApplicationIT` asserts table-wide counts). Port: `server.port` is `${RECONCILIATION_HTTP_PORT:8080}`;
  `@SpringBootTest` uses a mock servlet environment, and `ReconciliationApp` nodes start with `WebApplicationType.NONE`,
  so two nodes in one JVM never bind a port.
- The Essentials admin console (admin API and UI starters plus the two unreleased durable workflows admin starters) is
  served at `/essentials/admin`, linked from the page header (`adminConsolePath`, from `essentials.admin-ui.base-path`).
  Its security is `web/DemoAdminSecurity`: one local user with every role, only with
  `reconciliation.demo-admin.enabled=true` (default false, warns at startup; laptop only). Without it the no-access
  defaults apply and the API answers 401. The admin auto-configurations are `@ConditionalOnWebApplication`, so
  `ReconciliationApp` nodes (`WebApplicationType.NONE`) get none of them. Tests: `ReconciliationPageIT` (property on:
  Workflows nav entry, API lists the imports), `ReconciliationAdminConsoleSecuredIT` (off: refused),
  `DemoAdminSecurityTest`.
- `run-instance.sh <n>` runs one instance through `spring-boot:run` (the pom's `spring-boot-maven-plugin`), offline
  from `~/.m2`, on port `8079 + n` with `ApplicationName` `recon-n`, against `compose.yml`'s PostgreSQL on port 5433,
  with the demo admin user on. Every instance needs the same activity token key: the script keeps one in
  `target/run-instance/activity-token.key`. The demo admin switch goes in as a command-line argument; the env var
  `RECONCILIATION_DEMO_ADMIN_ENABLED` also binds (checked against Spring's resolver).
- Open accounts in bulk with `ReconciliationImports.openAccounts(List<OpeningBalance>)` (one unit of work per call).
- `ReconciliationSteps` holds E1's domain work (parse, match, preview, apply with the drift check, escalate, view
  progress, report) with no orchestration type; the activities delegate to it, and so does the baseline below.
- Package `baseline` is E1 built by hand without durable workflows, for the side-by-side in
  `docs/design/durable-workflows-e1-baseline-comparison.md`: a `ReconciliationProcess` aggregate on the event log, one
  durable queue (`ReconciliationProcessHandlers`, one message per step, timers as delayed messages), and
  `RollbackOnlyPreviews` (the dry run's own unit of work plus an append-refusing interceptor). Every handler locks the
  process's stream head row, loads it, returns when the step is no longer due, works, records and queues the next
  message in the delivery's unit of work. It must import no `components.workflows` type. Tests:
  `BaselineReconciliationIT`, `BaselineReconciliationCrashIT` (Docker), `ReconciliationProcessTest`.
