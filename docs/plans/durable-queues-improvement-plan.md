# Durable Queues Improvement Plan — open items

What is left of the durable-queue improvement plan after 0.60.1. The full plan, with the verification of the original report, every measurement and the reasoning behind each item that was built or closed, is archived at [`../archive/durable-queues-improvement-plan.md`](../archive/durable-queues-improvement-plan.md). Item ids (D4, E3, …) are kept from it.

Last checked against the code: 2026-11-26 (`release/0.61.1`).

Compatibility rule for every item: central APIs change only additively in a minor release. A changed default is a behaviour change. It goes in the release notes and keeps an opt-out.

Measurement rule: no performance change is committed without before/after numbers from the existing benchmark suites (`-Dbenchmark.run=true`), run from clean worktrees with nothing else running. C4 below was reverted for breaking this rule.

## Classic queue (`postgresql-queue`)

### D4. Virtual threads for handlers

Default the worker pool to virtual threads, with a semaphore of `parallelConsumers` permits, as the shard-owned engine does in `ShardRuntime`. The plan's precondition is met: D0 (measure) and D1 (acknowledge inside the handler's unit of work) are done, so connection waits no longer hide the effect of the threads.

- Benchmark first, with no code change: `ConsumeFromQueue.consumerExecutorService` already accepts a caller's executor. Run `QueueDrainThroughputIT` with a virtual-thread executor and compare it with the D1 baseline (about 14.9k msg/s, about 0.8 threads waiting for a connection, 2 queues × 32 consumers, pool of 10).
- Expect connections, not threads, to remain the limit. Change the default only if the benchmark shows a gain.
- Check that thread-local unit-of-work state still works. It should, because each handler runs on its own virtual thread.
- Watch for pinning: a handler that blocks inside `synchronized` code pins its carrier thread.

### C4. Skip the ordered claim on queues without ordered messages

Each poll runs the ordered claim first, and on a queue that never receives ordered messages it returns no rows. A version that merged both claims into one statement was committed without measurement and reverted, because it undid the 0.60 split that measured 5.4× faster. The partial fill (the unordered claim fills the slots the ordered claim left) is done.

**Ordered-claim skip: built** (`OrderedClaimSkip`, release notes §1.1, on by default with `setOrderedClaimSkipRecheckInterval(Duration.ZERO)` as the opt-out). A queue whose check finds no keyed message outside the dead letter queue leaves the ordered claim out of its polls. An after-commit hook on a local keyed enqueue, retry or resurrection ends the skip at once, and the table is checked again every second, which bounds the extra wait for an ordered message from another node (the table-change notification carries no key).

Measured before and after, three alternating rounds from a clean worktree (`OrderedClaimOnUnorderedQueuesBenchmarkIT`, `SteadyStateClaimCostBenchmarkIT`): claim statements per message 0.50 → 0.25 at 200 and 2 000 msg/s; retry wave 990–1 002 → 489–507 claims, same time; ten unordered queues at 100 msg/s 13.0–13.1k → 8.2k statements (−37%), at 5 000 msg/s −11%; idle unchanged (the 1 s check replaces the claim at the 2 s backoff cap); latency unchanged against a local database. Before the change the ordered claim took 6–10 µs on the server and 80–180 µs on the client, so the saving is almost all round trip. Not yet measured: latency with network delay added. These numbers were taken on `release/0.61.1`.

### Batched acknowledgements

The shard-owned engine acknowledges in batches on the poller's connection. Since D1, a successful handler's acknowledgement runs inside the handler's own transaction, which makes the handler's effects and the acknowledgement atomic. Batching is therefore only possible for handlers that do not need that atomicity: `UnitOfWorkMode.NONE` handlers and handlers with no database side effects. Decide whether that subset is large enough to be worth a second acknowledgement path before designing it.

## Shard-owned engine (`postgresql-queue-shard-owned`)

### F10. NOTIFY cost on the commit path

One channel per queue was tried and performed worse (closed). The local hand-off already wakes the owner after commit instead of notifying inside an autocommit transaction (`ShardOwnedQueue.wakesAfterCommit`). Not yet measured: commit throughput with N concurrent producers, with NOTIFY on and off. Measure before changing anything. The related pgjdbc notification drain limit is tracked in [`README.md`](README.md) under "Open items from documents kept elsewhere".
