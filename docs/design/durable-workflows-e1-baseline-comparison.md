# E1 without durable workflows: a baseline and a side-by-side comparison

The durable-workflows design claims that teams build long-running processes such as E1 (the trade reconciliation
import) by hand today, each slightly differently, and without visibility, versioning or dry-run. Until now no code in
the repository showed what "by hand" looks like. This document compares two implementations of E1 that live side by
side in `examples/durable-workflows-reconciliation`:

- **Workflow version**: `ReconciliationImport` (the step DSL) with its seven activities, run by `EventLogDurableWorkflows`.
- **Baseline**: package `...reconciliation.baseline`, built only from tools Essentials ships today: an event-sourced
  `ReconciliationProcess` aggregate on the event log, one `DurableQueues` queue whose handlers advance it, delivery
  delays for the timers, and approve/reject commands. It uses no durable-workflows type.

Both versions call the same domain code: `ReconciliationSteps` (parse, match, preview, apply with the drift check,
escalate, view progress, report), `LineMatcher`, `StagingCommands`, the `Account` aggregate, `AccountView`, the file
format and `ReconciliationSchema`. `ReconciliationSteps` was extracted from the activities for this comparison; the
activities now delegate to it unchanged in behaviour, so the two versions differ only in orchestration.

## What the baseline does, and what it does not

The baseline runs the same steps with the same chunking (1 000 commands per chunk), the same checks, the same
rollback-only dry run, the same drift check and re-preview (at most three rounds), the same report table, and the same
idempotent start by file (the file's sha256 is the import id's suffix; the file row and the process are created in
one unit of work). It is tested on PostgreSQL by:

- `BaselineReconciliationIT`: the smoke scenario of `ReconciliationImportIT` (2 500 lines against 1 500 accounts,
  applied, exact view balance, no `global_order` hole, the same file started twice gives one import), the approval
  path (checks fail, the import waits, escalates after a configured delay, is applied once approved, a second approval
  is refused), the approval expiry (reported `REJECTED`), and a malformed file (fails at once, no report).
- `BaselineReconciliationCrashIT`: two instances share a database; the instance that first reaches the inside of a
  chunk's apply (accounts adjusted, not committed) is killed there (`pg_terminate_backend` plus failing connection
  requests, the same crash as the workflow fault gate). The other instance applies the chunk once: account events =
  openings + commands, no hole, exact balances, nothing dead-lettered.
- `ReconciliationProcessTest`: the process decisions without a database.

On one run (`-Dfailsafe.forkCount=1`) both integration test classes passed: `BaselineReconciliationIT`, 4 tests in
9.2 s, and `BaselineReconciliationCrashIT`, 1 test in 13.8 s, most of it the 5 s message-handling timeout before the
survivor gets the crashed node's message.

Known differences, all deliberate and listed so the comparison is not read as equivalence:

1. **Negative balance after drift.** The workflow calls `failAndCompensate`; the baseline abandons the chunk and ends
   with a `PARTIALLY_APPLIED` report naming it. There is no compensation machinery to call by hand.
2. **Drift rounds** run per chunk as soon as that chunk drifts, not as a round over all drifted chunks after the first
   pass. The bound (three rounds per chunk) and the result are the same; the order of work differs.
3. **Applies of one import are serialized.** Every handler locks the process's stream head row first, so the process
   has one writer at a time. The dry runs still run in parallel (they run before the lock, on their own unit of work);
   the applies do not, because an apply holds that lock to its commit. The workflow version applies up to four chunks
   of one import at once. Lifting this would need the apply to commit separately from the process update, which
   reopens the race the lock closes, or a per-chunk progress table instead of the aggregate.
4. **A step that keeps failing** (the apply after 50 redeliveries, say) is dead-lettered by the queue and the process
   stays in `APPLYING`; the workflow version records the step failure and writes a `PARTIALLY_APPLIED` report. Doing
   that by hand means a `MessageDeliveryErrorHandler` or a dead-letter watcher that loads the process and finishes it.
   The baseline does not have one.
5. **Parse checkpoints** are the committed lines themselves (`max(line_no) + 1` on retry) rather than an activity
   heartbeat. That works because each batch commits on its own; there is no lease, so a parse on a crashed node waits
   for the queue's message-handling timeout instead of the parse lease.
6. **No signal before the wait.** An approval sent before the import reaches `AWAITING_APPROVAL` is refused (`false`);
   the workflow accepts a signal for any running instance (`DurableWorkflows.signal` refuses only an unknown or
   completed one).

## Size

Counting method: lines of Java in `src/main`, excluding the license header, blank lines, comment and javadoc lines,
`package` and `import` lines. Shared domain code (`ReconciliationSteps` 154, `LineMatcher`, `StagingCommands`, the
`account` and `file` packages, `ReconciliationSchema`) is excluded from both.

| | Workflow version | Baseline |
|---|---|---|
| Process logic | `ReconciliationImport` 95 | `ReconciliationProcess` 186 + `ProcessEvent` 17 + `ReconciliationProcessHandlers` 179 = 382 |
| Step adapters | 7 activities 113 + `ReconciliationMessages` 27 = 140 | none (handlers call `ReconciliationSteps` directly) |
| Dry-run guard | in the engine (`@WorkflowActivity(rollbackOnly = true)`) | `RollbackOnlyPreviews` 39 |
| **Orchestration total** | **235** | **421** |
| Wiring and entry point (not orchestration) | `ReconciliationApplication` 27 + `ReconciliationImports` 59 + `CausationRecordingMapper` 8 = 94, plus 19 lines of `application.yml` | `BaselineReconciliationApp` 190 |

The two wiring rows are not like for like. The workflow version is a Spring Boot application: the PostgreSQL,
event-log and durable-workflows starters create the pool, schema, event log, event store, account view, queues and
engine, so its own wiring is only what is particular to the example. The baseline wires the same infrastructure by
hand, without Spring, and its 190 lines also hold its entry points (open accounts, import, approve, reject). Before it
moved to Spring Boot the workflow version was hand-wired the same way, in 253 lines; `ReconciliationApp` in test
sources is now only a helper that boots one node of the multi-node gates as its own Spring Boot context.

## Files and concepts a reader must understand

**Workflow version.** One method, `ReconciliationImport.run`, read top to bottom; the step DSL (`ctx.step`,
`forEachChunk`, `awaitSignal` with a timeout, `failAndCompensate`, `StepFailedException`); `ActivityOptions` and
`RetrySchedule`; the `@WorkflowActivity` attributes (`transactional`, `rollbackOnly`, `maxConcurrent`); and the
determinism rules a definition must keep (no I/O, no clock, no randomness in `run`; changes go through a new version).
The engine is a concept to trust rather than code to read.

**Baseline.** Four files and the Essentials pieces underneath them: `StatefulAggregateRepository` and its
commit-time append; `DurableQueues` delivery (the handler runs in a unit of work that also acknowledges the message;
an enqueue inside it joins it; delivery delays; redelivery policy; the message-handling timeout that frees a crashed
node's message); stream head row locking as the one-writer rule; the dry run on a thread of its own with an
`EventStoreInterceptor`; and the convention every handler follows (lock, load, return when the step is no longer
due, work, record, queue the next message). That convention is nowhere enforced; it is a code-review rule.

## Where the process logic lives

In the workflow version the whole sequence (steps 2 to 9, the approval branch, the drift loop, the partial report) is
one 70-line method. In the baseline it is spread over six message handlers and the aggregate's guards: the order of
steps is encoded in which handler queues which message, the branch after the checks is in the preview handler, the
escalation and expiry are in the timeout handler and in the approve/reject commands, the drift loop is split between
the apply handler (re-preview, re-queue) and `ReconciliationProcess.chunkDrifted` (the round bound), and "what comes
after the last chunk" is checked in the apply handler. Reading the process means following messages between handlers.
The aggregate does keep the decisions that need no database in one place, and they can be tested on their own.

## Failure handling

| | Workflow version | Baseline |
|---|---|---|
| Retries | Per step: `RetrySchedule` (attempts, backoff, non-retryable types such as the malformed file) | Per queue: one `RedeliveryPolicy` for every step; non-retryable cases are caught in the handler and recorded (`ImportFailed`) |
| Timeouts | `awaitSignal(…, 4 h)` and `20 h`; start-to-close and lease per activity | Delayed `ApprovalTimeout` messages; every handler checks the state still matches when the timer fires. No per-step run timeout beyond the queue's message-handling timeout |
| Crash mid-apply | The apply and the step completion commit together; the attempt's lease expires and another node retries | The apply, the `ChunkApplied` event, the next message and the queue acknowledgement commit together; the other node gets the message after the message-handling timeout (tested) |
| Crash mid-preview | The rollback-only attempt is retried | The handler's unit of work never committed, so the message is redelivered and the dry run runs again |
| Duplicate start | Same id and input returns the existing instance | `ON CONFLICT DO NOTHING` on the file row, process created only when inserted (tested) |
| Duplicate delivery | The engine ignores a stale or claimed attempt | Each handler's guard (`status`, `chunkOpen`, "already previewed") returns early; the process lock makes the check and the record atomic |
| A step that never succeeds | Recorded failure, then the partial report | Dead letter; the process is stuck until an operator resurrects the message (not handled, see difference 4) |

## Visibility

Workflow version: `status(id)` (status, current step), the full history (every step scheduled, attempted, completed
or failed, with its inputs and results), the attempt counters and failure reasons, and metrics per attempt.

Baseline: the process's event stream (`ImportStarted` … `ImportFinished`) says which steps completed and which chunks
applied, drifted or were abandoned, and `process(id).status()` gives the state. What it does not show: which step is
running now and on which node, how many attempts a step has used and why they failed (that is in `durable_queues`
rows, keyed by message, not by import), and when the next timer fires (a delayed row in the queue table). An operator
has to join the process stream with the queue table by hand.

## Versioning

Workflow version: a new definition class with a new version number; running instances stay on the old version or are
moved with a `WorkflowUpgrade`, and the engine refuses to start a node that lacks a version that is still running.

Baseline: there is no version. The process's events and the queue's messages are the contract. Adding a step means a
new message and handler, and in-flight imports pick it up only if the handler that queues it is the one they reach
next; renaming or removing a message type breaks messages already in the queue (they fail to deserialize and are
dead-lettered); changing what a handler does after a given event changes running imports mid-way. A safe change needs
the same discipline as any event-sourced schema change: keep old message types and old event types, tolerate both in
the handlers, and drain the queue before removing anything. Nothing checks that discipline.

## Dry run and tests

The **rollback-only dry run of the domain** (step 4) exists in both: the engine's `rollbackOnly` activity, and the
baseline's `RollbackOnlyPreviews`, which copies the engine's approach (own unit of work on its own thread, always
rolled back, appends refused by an interceptor before they draw a `global_order`). It took about 40 lines and the
knowledge that a savepoint is not enough because the repository appends at commit.

A **dry run of the process** is where the two differ. The workflow version runs `ReconciliationImport` as a shadow run
in `ReconciliationImportShadowTest`: activities stubbed, signals and time scripted, the whole branch structure
(applied, approval then apply, escalation then expiry) checked in milliseconds without a database, and the same shadow
run can replay a live instance's history. The baseline's `ReconciliationProcessTest` covers the aggregate's decisions
(checks, guards, drift bound, report), but the sequence lives in the handlers, which need a database, a queue and real
timers, so the approval and expiry paths are tested only in the integration test, with shortened timers.

## Fairness: what the baseline does better or more simply

- **No new concepts.** A team that knows aggregates and durable queues can read every line; there is no engine, no
  determinism rule, no replay, and no versioned definition to keep stable.
- **The process state is an ordinary aggregate.** Its events are domain-shaped (`ChunkApplied`, `ApprovalEscalated`)
  and other parts of the system can subscribe to them like any other aggregate's.
- **Exactly-once per step comes from one transaction.** Work, state change, next message and acknowledgement commit
  together. That is easy to reason about, and the crash test passes without any lease logic.
- **Fewer moving parts per step.** There are no activity adapter classes or request/result records; handlers call the
  domain directly. The adapters account for 140 of the workflow version's 235 lines.
- **Freedom to deviate.** The parse checkpoint is simply the committed lines; the dry run guard is 40 lines the team
  owns and can read.

What the comparison bears out is the design's claim in its narrower form: the baseline can be made correct, and here
it is, but its correctness rests on conventions spread over handlers (lock, guard, record, queue), it has no answer for
a step that never succeeds, no process-level versioning and no process dry run, and it is about 1.8 times the
orchestration code. Another team would make different choices at each of those points, which is the "each slightly
differently" part of the claim.
