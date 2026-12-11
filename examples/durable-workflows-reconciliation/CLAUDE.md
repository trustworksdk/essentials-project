# durable-workflows-reconciliation

E1 of the durable workflows design: a trade reconciliation file import, built as a runnable example on
`durable-workflows`. Not released: it is excluded in the root `pom.xml` `excludeArtifacts`, the release workflow's `-pl`
list and its own `skipPublishing` (keep all three in step). Plan and phase status:
`docs/plans/durable-workflows-implementation-plan.md`, Phase 5.

- `ReconciliationImport` is the workflow (step DSL), steps 2-9 of the design's E1 table. Step 1 (store the file, start
  the workflow) is `ReconciliationApp.importFile`, in one unit of work; the file's sha256 is the workflow id's suffix.
- `ReconciliationApp` wires everything without Spring: Hikari, the schema harness (`ReconciliationSchema` is the only
  DDL), the event log and `EventLogEventStore`, the `Account` aggregate, the CONTIGUOUS `AccountView`, durable queues
  and the engine. Several instances may share one database.
- Large data stays in the `recon_*` tables keyed by workflow id; the history carries references, counts and totals.
- `LineMatcher` folds all of an account's lines into one command, so a chunk never shares an account with another and
  a file never drifts against itself: drift comes only from load outside the import.
- `PreviewChunkActivity` is rollback-only: it adjusts loaded accounts and discards them, appending nothing (so no
  `global_order` hole). `ApplyChunkActivity` first locks every account's event-log stream head row
  (`SELECT aggregate_id, version FROM <head table> ... ORDER BY aggregate_id FOR UPDATE`; `version` is the stream's last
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
  `Accounts` during steps 4-5 (through an `EventLogObserver` passed to `ReconciliationApp.builder`), no
  `global_order` hole anywhere in the `Accounts` event table, every balance in the caught-up view, and a fixed pool of
  12 never exhausted. `-Dreconciliation.gate.lines=...` changes the
  size.
- `ReconciliationFaultGateIT` is phase 7's fault gate, first half (C1; Docker, about 75 s): two `ReconciliationApp`
  nodes (`nodeName` recon-node-a/b) share one database, each with its own pool, event log, queues and engine, on a
  100 000 line file (`-Dreconciliation.faults.lines=...`). One fault per test: a node crashed in step 2 after a
  checkpoint (the other resumes at the checkpoint, asserted through the attempts' start lines), in step 4 inside a
  rollback-only preview, in step 7 inside the apply before its commit, and a database restart in step 7. Each checks
  completion, no chunk applied twice (account events = openings + applied commands), the report, exact balances in
  the caught-up view, and no `global_order` hole. C2 (a version deployed mid-run, upgrading a waiting instance, the
  same file on two nodes, the 1 M line run) is still to come.
- Faults are placed through `ReconciliationFaults` (`ReconciliationApp.Builder.faults`), points the activities call;
  `NONE` by default. A crash is `ReconciliationApp.simulateCrash()`: connection requests fail, the node's sessions are
  ended by `application_name` with `pg_terminate_backend`, then the pool is closed and the components stopped. Never
  replace it with `close()`: a clean stop is not a crash. The database restart is `ALLOW_CONNECTIONS false` plus
  ending every session, run from the `postgres` database; a container restart would move the mapped port.
- Fault-test timings come from the builder: `parseLeaseDuration` (3 s in the fault gate, the engine's 1 minute
  otherwise; every node sharing a database must use the same) and the queues' `setMessageHandlingTimeout` (5 s, with
  `setMaxClaimRefreshDuration` so a live node keeps its claims), which is how long a crashed node's claimed messages
  wait before the other node gets them.
- Open accounts in bulk with `ReconciliationApp.openAccounts(List<OpeningBalance>)` (one unit of work per call).
