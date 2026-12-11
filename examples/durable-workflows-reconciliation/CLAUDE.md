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
- `ReconciliationImportIT` is the one-instance smoke test (Docker). Part B2 adds the scale run, kills and background
  load.
