# durable-workflows

Durable workflows on the event log. **Not released:** `skipPublishing` keeps it off Maven Central until the event log
leaves preview (decision P4). Design: `docs/design/durable-workflows.md` (its "Settled in phase 0" section overrides
earlier sections). Plan and phase status: `docs/plans/durable-workflows-implementation-plan.md`.

- Package `dk.trustworks.essentials.components.workflows`: core API in the root (`WorkflowDefinition`, `Fact`, `Effect`,
  `DurableWorkflows`, `WorkflowRegistry`), `activity`, `dsl` (step DSL), `upgrade`, `shadow`, `engine` (transition loop,
  `HistoryStore`, history records).
- State after phase 2: the in-memory transition loop, the shadow runner, the registration checks, the step DSL and
  the determinism guards (double run, swallowed-suspension detection, `DurableWorkflowRules` in `foundation-test`)
  run; everything else still throws `UnsupportedOperationException` naming the phase that builds it.
- `StepJournal` is mutated in place by `evolve`; never share one between folds (the double run folds twice). The `engine.HistoryEvent` records
  are not a JSON contract until phase 3 persists them (with golden documents).
- `RequestEquality.typeNameAndEquals()` is a phase 1 stand-in; the engine must compare JSON from phase 3 (G4).
- The verification examples E1 (reconciliation import) and E2 (trading order lifecycle, withdrawal) live in
  `src/test/java/.../examples` as specifications. All their shadow tests run since phase 2; never delete them. E1 moves to its own `examples/` module in phase 5 (three-place release
  exclusion), E2 into the trading demo in phase 11.
- Definitions are pure: no clock, no services, value-type fields only. Business-calendar dates go in the input.
- Never change `postgresql-event-log`, `postgresql-event-log-processor`, `foundation` or `eventsourced-aggregates` as
  part of a workflow phase: a gap there is its own additive change.
