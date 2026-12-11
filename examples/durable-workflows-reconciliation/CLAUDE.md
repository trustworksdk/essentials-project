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
  `global_order` hole). `ApplyChunkActivity` compares the previewed event orders and reports drift without changing
  anything.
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
  `global_order` hole before step 7, every balance in the caught-up view, and a fixed pool of 12 never exhausted.
  Holes after step 7 come from rolled-back applies and are allowed. `-Dreconciliation.gate.lines=...` changes the
  size. Kills and a second instance are phase 7.
- Open accounts in bulk with `ReconciliationApp.openAccounts(List<OpeningBalance>)` (one unit of work per call).
