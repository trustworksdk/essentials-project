# Durable Queues Improvement Plan — open items

> **ARCHIVED (2026-12-06).** Nothing left to build: D4 was closed with no measured gain, and C4's ordered-claim skip shipped in 0.61.1. The two remaining questions, batched acknowledgements (decide whether the subset is worth a second path) and F10 (measure the NOTIFY cost on the commit path), are tracked in [`../plans/README.md`](../plans/README.md) under "Open items from documents kept elsewhere". Kept for the D4 and C4 measurements.

What is left of the durable-queue improvement plan after 0.60.1. The full plan, with the verification of the original report, every measurement and the reasoning behind each item that was built or closed, is archived at [`durable-queues-improvement-plan.md`](durable-queues-improvement-plan.md). Item ids (D4, E3, …) are kept from it.

Last checked against the code: 2026-11-26 (`release/0.61.1`).

Compatibility rule for every item: central APIs change only additively in a minor release. A changed default is a behaviour change. It goes in the release notes and keeps an opt-out.

Measurement rule: no performance change is committed without before/after numbers from the existing benchmark suites (`-Dbenchmark.run=true`), run from clean worktrees with nothing else running. C4 below was reverted for breaking this rule.

## Classic queue (`postgresql-queue`)

### D4. Virtual threads for handlers

Default the worker pool to virtual threads, with a semaphore of `parallelConsumers` permits, as the shard-owned engine does in `ShardRuntime`. The plan's precondition is met: D0 (measure) and D1 (acknowledge inside the handler's unit of work) are done, so connection waits no longer hide the effect of the threads.

**Closed, not built (2026-11-28): no measured gain.** `QueueDrainThroughputIT` now drains once per handler executor in every round, alternating: the default pool of `parallelConsumers` platform threads, a pool of that many virtual threads, and one virtual thread per message (the centralized fetcher's free-slot count is the bound, so no extra semaphore is needed). The two virtual variants are passed through `consumerExecutorService`; the platform pool is the consumer's own default. 2 queues × 20 000 messages, 32 consumers each, 3 rounds.

| Executor | Pool of 10 connections, msg/s | Pool of 40 connections (`-Ddrain.poolSize=40`), msg/s |
| --- | --- | --- |
| Platform pool (default) | 12 300 / 13 587 / 13 889 | 12 808 / 35 682 / 37 951 |
| Virtual pool | 12 618 / 13 042 / 13 436 | 14 987 / 26 560 / 29 851 |
| Virtual per task | 12 465 / 13 500 / 13 193 | 28 409 / 28 189 / 13 004 |

With 10 connections the pool is the limit and the three are within about ±4%; the virtual variants only put more threads in the connection queue (average 5–6 waiting against about 1). With 40 connections the platform pool is fastest in the steadier rounds; those drains last 1–3 s, so the spread is noisy. Handlers here wait on the database, which virtual threads do not make faster.

The conclusion is therefore limited: no gain was observed up to 40 connections. The 40-connection run was still connection-bound, because the benchmark runs 64 handlers at once (2 queues × 32 consumers), each holding a connection for its unit of work while the acknowledgement takes another, so 40 connections are still fewer than the handlers need. Virtual threads were not measured with a pool larger than that, where connections would stop being the limit. The default stays.

The numbers above were recorded when every round ran the executors in the same order, so the platform pool always drained first and absorbed the warm-up. The benchmark has since been changed to run one untimed warm-up drain, rotate which executor drains first in each round, empty the `handled` table before every drain, and assert that the virtual variants really run every handler on a virtual thread (and the platform pool none). It has not been re-run since that change.

An application that wants virtual threads can pass its own executor through `consumerExecutorService`, but only with the centralized message fetcher, which is the default. The centralized fetcher only calls `submit` on that executor and bounds the number of handlers in flight by its own free-slot count, so a per-task virtual-thread executor works there. The traditional `DefaultDurableQueueConsumer` is different: it calls `scheduleAtFixedRate` on the executor to run its poll loop, so a per-task virtual executor, which cannot schedule, would throw, and it would no longer bound parallelism. In both modes the consumer calls `shutdownNow()` on the executor it was given when the consumer stops, so the executor must not be shared with anything that outlives the consumer.

### C4. Skip the ordered claim on queues without ordered messages

Each poll runs the ordered claim first, and on a queue that never receives ordered messages it returns no rows. A version that merged both claims into one statement was committed without measurement and reverted, because it undid the 0.60 split that measured 5.4× faster. The partial fill (the unordered claim fills the slots the ordered claim left) is done.

**Ordered-claim skip: built** (`OrderedClaimSkip`, release notes §1.1, on by default with `setOrderedClaimSkipRecheckInterval(Duration.ZERO)` as the opt-out). A queue whose check finds no keyed message outside the dead letter queue leaves the ordered claim out of its polls. An after-commit hook on a local keyed enqueue, retry or resurrection ends the skip at once, and the table is checked again every second, which bounds the extra wait for an ordered message from another node (the table-change notification carries no key).

Measured before and after, three alternating rounds from a clean worktree (`OrderedClaimOnUnorderedQueuesBenchmarkIT`, `SteadyStateClaimCostBenchmarkIT`): claim statements per message 0.50 → 0.25 at 200 and 2 000 msg/s; retry wave 990–1 002 → 489–507 claims, same time; ten unordered queues at 100 msg/s 13.0–13.1k → 8.2k statements (−37%), at 5 000 msg/s −11%; idle unchanged (the 1 s check replaces the claim at the 2 s backoff cap); latency unchanged against a local database. Before the change the ordered claim took 6–10 µs on the server and 80–180 µs on the client, so the saving is almost all round trip. Not yet measured: latency with network delay added. These numbers were taken on `release/0.61.1`.

### Batched acknowledgements

The shard-owned engine acknowledges in batches on the poller's connection. Since D1, a successful handler's acknowledgement runs inside the handler's own transaction, which makes the handler's effects and the acknowledgement atomic. Batching is therefore only possible for handlers that do not need that atomicity: `UnitOfWorkMode.NONE` handlers and handlers with no database side effects. Decide whether that subset is large enough to be worth a second acknowledgement path before designing it.

## Shard-owned engine (`postgresql-queue-shard-owned`)

### F10. NOTIFY cost on the commit path

One channel per queue was tried and performed worse (closed). The local hand-off already wakes the owner after commit instead of notifying inside an autocommit transaction (`ShardOwnedQueue.wakesAfterCommit`). Not yet measured: commit throughput with N concurrent producers, with NOTIFY on and off. Measure before changing anything. The related pgjdbc notification drain limit is tracked in [`../plans/README.md`](../plans/README.md) under "Open items from documents kept elsewhere".
