# Durable Queues Improvement Plan

Follow-up to `docs/archive/durable-queues-port-report.md`. Every claim in the report was checked against the 0.60.0 source, and the stale-statistics claim was reproduced on PostgreSQL 17.11. This plan turns the verified findings into fixes. For each fix it says how to investigate or measure it first. It also covers three questions the report did not: how to cut the connection cost of `SingleOperationTransactionDurableQueuesInterceptor`, whether the polling optimizer should be on by default, and what the shard-owned implementation should fix or could lend to the classic queue.

Compatibility rule for every item: central APIs change only additively in a minor release. A changed default, such as turning on the optimizer, is a behaviour change. It goes in the release notes and keeps an opt-out.

## Verification status of the report

| Report item | Status after verification |
| --- | --- |
| 1. Claim by primary key | Reproduced for the unordered claim, but only when the table was **drained and then analyzed** (`reltuples = 0`, `relpages > 0`). A table analyzed when brand new and empty plans fine. The rewrite does little for the ordered claim (see A2). |
| 2. Fixed-rate polling cap | Confirmed in code: `CentralizedMessageFetcher.java:158`, with slots capped by `calculateAvailableWorkerSlotsPerQueue`. |
| 3. Empty queues polled at full rate | Confirmed for the builder without a `MultiTableChangeListener`. The Spring starter always creates a listener, so Spring users already have the optimizer. (An earlier version of this plan said each poll also ran the stuck-message reset. That was wrong: the method is called on every poll, but it runs its SQL at most once per `messageHandlingTimeout` per queue.) |
| 4. Virtual threads | The code claim is correct, but the likely bottleneck is connections, not threads (see D). |
| 5. `getDeliveryMode()` | Confirmed: `DefaultQueuedMessage.java:111`. |
| 6. Dead-letter stack trace, `minimumIdle` | Confirmed: `UnitOfWorkFactory.java:124` wraps the exception, and nothing overrides HikariCP's `minimumIdle`. |

Stale-statistics reproduction, unordered claim, 20 000 rows queued:

| Variant | limit 128 | limit 8 | fresh statistics |
| --- | --- | --- | --- |
| Current `FROM cte u WHERE q.id = u.id AND q.queue_name = …` | 185 ms | 17 ms | 1.4 ms |
| Drop the `queue_name` re-check only | 192 ms | 20 ms | 0.9 ms |
| `WHERE q.id IN (SELECT id FROM cte)` | 187 ms | 19 ms | 1.4 ms |
| `WHERE q.id = ANY(ARRAY(SELECT id FROM cte))` | **4.2 ms** | **3.0 ms** | 0.9 ms |

Ordered claim under the same conditions: 1 026 ms with the current form, 827 ms with `ANY(ARRAY(…))`.

## Progress (branch `queue_improvements`)

| Item | Status |
| --- | --- |
| A1 | Done for the unordered **and** ordered outer `UPDATE`. `PostgresqlDurableQueuesClaimPlanIT` recreates the stale statistics, includes a control that runs the legacy SQL and must show the bad plan, and asserts that neither claim joins on `id`. Confirmed to fail against the old SQL. The batched statement, still marked work in progress, is unchanged. |
| A4, B1 note | Done: `LLM/LLM-postgresql-queue.md` and the module README. |
| E1 | Done. Fixing it exposed a latent crash: the resurrect log line in `PostgresqlDurableQueues` cast the `QueuedMessage` itself to `OrderedMessage`. It never ran, because the mode was always `NORMAL`. With E1 alone, every resurrect of an ordered message would have thrown `ClassCastException`. Both are fixed. |
| E2 | Done: `DeliveryErrorDescription.describe(Throwable)`. A wrapped throwable is stored as a `Root cause: …` summary (several lines when the root cause's message has them) followed by the unchanged full stack trace. An unwrapped throwable is stored exactly as before. Applies to retries, dead letters and enqueue-as-dead-letter, in both the PostgreSQL and MongoDB queues. |
| F1 | Done with option 2, plus two findings from implementing it. First, a clean handover (the previous owner released the shard) now charges nothing at all, which matters more than the narrow window. Second, a message that crashes its owner never *fails*, so the takeover itself now dead-letters rows its charges have exhausted; without that, the bump protected nothing. `ShardOwnedTakeoverAttemptsIT` covers it, and each of its four guards was checked by mutating it out. Implementing it also turned up an acquire statement that reported every takeover as unclean (a CTE read from `RETURNING` sees nothing) and a `long` fence truncated to `int` at start-up. Both are fixed. |
| F2 | Done, but narrower than the review said. Checked exceptions were already wrapped by `PostgresqlMessageQueue.deliver`. What escaped uncounted were non-critical `Error`s. Owners now catch `RuntimeException \| Error` and rethrow critical errors. |
| F3 | Done: `scheduleRetryIfOwned` and `moveToDeadLetterIfOwned`. The unfenced methods remain for pull sessions and the operator's admin move. |
| F4 | Done: a new SPI outcome, `spi.RedeliveryRequested(delay)`, which the adapter's `markForRedeliveryIn` uses. The requested delay is honoured, the attempt counts, and the request never dead-letters the message, matching the classic queue. |

`ShardOwnedFailurePathIT` covers F2–F4 (6 tests). All 6 fail against the previous code.

### Second round

| Item | Status |
| --- | --- |
| B1 | Done. A queue whose poll filled every free slot is polled again, for that queue only, as soon as half its workers are free. `PostgresqlDurableQueuesSaturationIT` (2 000 messages, 8 consumers, 200 ms polling): 49 948 ms before, which is the predicted 50 000 ms ceiling, and 3 288 ms after. |
| C1 | Replaced after measuring (see the measurement round below). The first version gave builder-made instances without a listener a 200 ms backoff that nothing could interrupt: messages from another node arrived about 100 ms later (p50 18 → 115 ms), and ordered drains slowed when every key with work was in a handler. Now the builder creates a listener by default and uses the Spring Boot starter's optimizer values, so it behaves like Spring, and without a listener nothing backs off, as on `main`. |
| C2 | Done. A message queued by this node resets its consumer's backoff in the enqueuing unit of work's `afterCommit`. |
| A2 | Done: option (a), applied per queue. On its own, the head scan regressed many-key queues (11.6 ms at 2 000 keys, 114 ms at 20 000, against 1.6 ms), so each queue switches to it only after a slow claim that came back short, and back after a slow head scan. 20 keys × 1 000: 180 ms → 0.4 ms. Parity is tested, with a mutation check, and the ordered-message suites run against both statements. Follow-up measured: with Spring's wiring, a 20-key queue switches back spuriously (the head scan's timed span hit 10–13 ms under load, with DEBUG logging on) in 3 of 5 drains, once each; never on the other shapes. Each costs one ~100 ms default claim, about 0.5% of the drain and below what the benchmark resolves, so no hysteresis was added. The timed span includes row mapping; if flips ever matter, time the statement alone first. |
| D0 | Done: `QueueDrainThroughputIT` (opt-in benchmark). 2 queues × 20 000 messages, 32 consumers each, a pool of 10, a handler that inserts a row: about 13.6k msg/s, with about 1.9 threads waiting for a connection on average. |
| D1 | Done. About 14.9k msg/s (+10%, consistent across six rounds), with about 0.8 threads waiting for a connection. The acknowledgement stays separate for redelivery requests, rollback-only units of work and `UnitOfWorkMode.NONE`. `PostgresqlDurableQueuesAcknowledgeWithHandlerIT` covers it; its two D1 tests fail with D1 disabled, and its rollback-only test passes both ways. |
| F6 | Done, as a moderate cap rather than the strict one first proposed. 4 000 small messages: about 24 rows fetched per delivered message before, about 4 after, with the same drain time (0.66–1.18 s both) and the same number of reads. Capping at the free permits alone fetched 1 row per message but doubled the reads and the drain time. The saving is I/O, not speed. |
| F7 | Done: comment corrected. `visible_at` is indexed, so the retry update cannot be HOT, and the index is needed by the head sweep. |
| F12 | Done: the two idle-cost figures describe different lanes. The unordered owner reads per shard; the ordered owner batches per queue. The text now says so. |
| F13 | Done as a warning, keeping the hostname default (a per-process id would make every crash-restart wait out the lease TTL). Each JVM stamps the membership row with a per-process token on every heartbeat; another process's stamp after this process's first heartbeat means two live processes share the instance id, which is logged (at most once a minute, naming `essentials.shard-owned-queue.instance-id`) and counted as `sharedInstanceIdHeartbeats`. A crash-restart and one process's two lanes are not reported (`ShardOwnedSharedInstanceIdIT`). Adds the nullable column `shard_queue_instance.incarnation`. |
| F10 | Closed, not done. One NOTIFY channel per queue was tried during the engine's initial development and performed worse than the single channel. |
| A3 | Closed, no change. The predicate spelling is not the cause: PostgreSQL normalises `x = FALSE` to `NOT x`, and both spellings give identical plans. With fresh statistics both use `idx_<table>_unordered_ready` (~0.07 ms); with stale statistics both use `idx_<table>_ordered_msg` and read the queue's whole backlog (10 000 rows) for a 128-row claim (1–2 ms). That index choice comes from the statistics and lasts until the next ANALYZE; the per-table autovacuum setting documented under A4 is the remedy. |
| D2 | Closed, no code change; documented instead. In a Spring application the transaction manager, not Essentials, takes the connection when a unit of work begins, so making acquisition lazy means wrapping the application's `DataSource` in `LazyConnectionDataSourceProxy`, an application-wide choice. Since D1 a successful handler's transaction always ends with the acknowledgement, so laziness only shortens the hold. Handlers that block on other systems already have `UnitOfWorkMode.NONE`. Both are in `LLM-postgresql-queue.md`. |
| D3 | Closed, no code change. Unlike the shard-owned pumps, classic-queue handlers hold a connection only while they run, so more consumers than connections means waiting, not starvation. Measured: 2 × 32 consumers on a pool of 10 drained 13–15k msg/s with about one thread waiting for a connection on average (`QueueDrainThroughputIT`). A warning keyed on consumers > pool size would fire on healthy configurations. The real failure, handlers holding connections while blocked elsewhere, is covered by the D2 note, and the pool's own pending-threads metric is the operator's signal. |
| F9 | Done. The pull-session claim joined its locking subquery back to the table and, with stale statistics, nested a loop over the shard. Measured with the real schema: 155 s instead of 7.5 ms for a 32-row claim at 20 000 rows per shard (2.8 s vs 0.9 ms at 2 000). It now selects by primary key, like A1. With fresh statistics it is 0.13 ms vs 0.22 ms before. `ShardOwnedSessionClaimPlanIT` guards it with a legacy control. |
| F8 | Closed, not done. With a fresh schema per rate (64 unordered shards, single-message enqueues from another instance) the unordered lane issues 2.65 read statements per message at 200 msg/s and 2.06 at 2 000 msg/s (about 4 100 cheap primary-key reads per second), the same on `main`. Batching would save some of those at the cost of concurrency-sensitive changes to the owner, which is not worth it. The first measurement showed 6 statements per message, which was not read cost: it exposed the takeover finding below. |
| New: takeover history | Done. A new owner's cursor started at 0, so every takeover chased the shard's whole delivered history as holes for `holeExpiry` (5 000 holes after a 5 000-message history). The cursor now starts at the shard's head. A late commit below it is delivered by a head sweep pinned to its base interval for `holeExpiry`, and the range ack is bounded below so it cannot delete that message first (mutation-checked). See the measurement below. |
| F11 | Covered by F1: a takeover now charges only the in-flight window, and only after an unclean handover, instead of rewriting every backlog row on every takeover. |
| C3 | Done, with no extra statements. Retries, delayed enqueues and delayed resurrections made by this node report their due time to the queue's optimizer in `afterCommit`, and it polls then. Backoff cap 10 s, 6 s delay: a retry 2 500 ms late → 20 ms, a delayed enqueue 3 148 ms → 29 ms. A delayed enqueue from another node still waits at most the cap. |
| C4 (skip the ordered claim) | Reverted. I merged the two claims into one statement without measuring, reversing the 0.60 split that measured 5.4× faster. Any change here needs before/after measurements against the existing benchmark suites first. |
| C4 | Partial fill done: the unordered claim fills whatever the ordered claim left. The stuck-reset item is void, since it was already throttled. Skipping the ordered claim: see the next round. |
| New: UoW callbacks | C2's test exposed a long-standing bug. `GenericHandleAwareUnitOfWork` (behind `JdbiUnitOfWorkFactory` and `EventStoreManagedUnitOfWorkFactory`) closed its handle, which clears the registered callbacks, before calling `afterCommit`/`afterRollback`, so neither ever ran. Spring's factory was unaffected. Fixed by taking a snapshot before `close()`; `GenericHandleAwareUnitOfWorkLifecycleTest` covers it. This switches on callbacks that never ran outside Spring (async snapshots, aggregate repositories), so it is the headline behaviour change in the 0.60.1 notes. |


## Measurement round (branch vs `main`, Spring Boot starter wiring)

Every queue change above was measured against `main` with the existing benchmark suites and four added ones
(`-Dbenchmark.run=true`). Each benchmark wires `PostgresqlDurableQueues` the way the Spring Boot starter does by
default (`SpringWiredDurableQueues`: LISTEN/NOTIFY polled every 50 ms; backoff 20 ms → ×1.5 → 2 s cap), so the
numbers describe what a Spring application runs. `main` ran from a separate worktree; three alternating rounds per
tree, one test fork, nothing else running.

| Benchmark | `main` | branch | Change |
| --- | --- | --- | --- |
| Unordered drain, 2 queues × 20 000, 32 consumers each, pool of 10 | 3 198 msg/s | 13 373 msg/s | 4.2× |
| Ordered drain, 20 keys × 1 000 (32 consumers) | 38.2 s | 20.1 s | −47% |
| Ordered drain, 2 000 keys × 10 | 15.2 s | 8.9 s | −41% |
| Ordered drain, 20 000 keys × 1 | 14.3 s | 9.4 s | −34% |
| Steady 200 msg/s, 8 consumers: claim statements per message | 0.50 | 0.50 | = |
| Steady 200 msg/s: latency p50 / p99 | 12 / 25 ms | 12 / 26 ms | = |
| Steady 2 000 msg/s: latency p50 / p99 | 20 s / 40 s (falls behind) | 7 / 22 ms | keeps up |
| Steady 2 000 msg/s: claim statements per message | 0.25 | 0.46 | +86%, the cost of keeping up |
| Retry wave, 1 000 messages failing once, 500 ms delay: time / claims | 5.0 s / 502 | 0.70 s / 1 012 | 7× faster, 2× the claims |
| Latency suite (ordered / unordered / mixed average) | 1.15 / 0.99 / 1.10 ms | 1.05 / 0.92 / 1.07 ms | −3 to −9% |
| Load suites (centralized / traditional), elapsed | 1.87 / 3.39 s | 1.69 / 2.72 s | −10 / −20% |
| Fetch-strategy suite, elapsed | 360 s | 381 s | +6%; per-queue polls now fill the slots the ordered claim left, so each returns more messages |
| Message from another node after 2 s idle: p50 / max | 37–52 / 58–110 ms | 38–52 / 58–112 ms | = (bimodal at ~39 or ~50 ms on both) |
| Shard-owned suites (cost, stalled key, routing space) | — | — | within ±6% |

Two apparent regressions were investigated and are not caused by the code:

- **Shard-owned idle statements** (`ShardOwnedOrderedIdleCostIT`): a median of 120 vs 216 in the campaign. The same
  branch commit run from a clean worktree gives a median of 105 (90–138), the same as `main` (111). Runs from
  `/workspace` are inflated and erratic, most likely by the IDE's language server compiling there. Every branch figure
  above carries that small handicap.
- **Cross-node latency**: a median p50 of 41.5 vs 50 ms in one series. A bisect across every commit gives 37–54 ms
  with no trend, and the branch head measures 39 / 39 ms. The value is bimodal, depending on how the listener's 50 ms
  poll lines up with the 20 ms fetch tick.

Measured and changed as a result:

- **C4** (merged claim statement) was reverted: it was committed without measurement and reversed a measured 0.60
  design.
- **C1** (backoff without a listener) cost +100 ms for a message from another node, and stalled ordered drains. The
  builder now wires a listener like the starter, and without one nothing backs off.

### Shard-owned takeover fix, measured (branch vs `main`, clean worktrees, two alternating rounds)

| Benchmark | `main` | branch |
| --- | --- | --- |
| Takeover after a 5 000-message history: holes recorded | 5 000 | < 10 |
| Late commit across a takeover, delivered exactly once | yes | yes |
| Unordered steady load, 64 shards, 200 msg/s: reads per message, p99 | 2.64, 6 ms | 2.64–2.65, 5 ms |
| Unordered steady load, 2 000 msg/s: reads per message, p99 | 2.08, 7 ms | 2.05–2.06, 5–11 ms |
| Idle, 5 queues × (4 unordered shards + 64 ordered units): queries/s | 7.9–8.4 | 7.4–7.6 |
| Ordered idle statements in 3 s | 108–120 | 90–93 |
| Stalled-key cost, routing-space cost, cross-host partition timings | — | unchanged |

`main` round 1's 2 000 msg/s run was excluded: it overlapped the post-commit graph rebuild (fewer messages sent, p99 532 ms).

## Workstream A — Claim SQL (classic `postgresql-queue`)

### A1. Unordered claim: update by primary-key array

Replace the join in `DurableQueuesSql.buildUnorderedSqlStatement()` with `WHERE q.id = ANY(ARRAY(SELECT id FROM cte_unordered))` and drop the `queue_name` re-check. The `ARRAY(…)` sub-select runs exactly once, so the locked id set is fixed before the update runs. A concurrent check (6 claimers, 4 000 rows) produced 4 000 distinct claims and no double claims.

Investigate and guard:
- Add an integration test that reproduces the plan. Fill the table, delete everything, `ANALYZE`, fill again with autovacuum disabled on the table, then assert with `EXPLAIN (FORMAT JSON)` that the update side contains no `Nested Loop` with a `Join Filter` on `id`. Asserting on the plan is more robust than asserting on timing.
- Check `fetchNextBatchOfMessagesBatched` and the MSSQL queue for the same join shape.

### A2. Ordered claim: the `NOT EXISTS` barrier

Under stale statistics the per-key barrier (`NOT EXISTS … q2.key_order < q.key_order`) becomes a nested loop that discards 2.56 M rows for 20 000 messages. The A1 rewrite removes only the outer-join share of that.

Investigate:
- EXPLAIN the barrier with fresh and with stale statistics, at 2 000 keys × 10 and at 20 keys × 1 000.
- Candidate rewrites:
  1. A `LATERAL … LIMIT 1` probe of `idx_<table>_ordered_msg` per candidate. Shard-owned already uses this pattern to force a stable nested loop with an index probe (`ShardOwnedStorage.java:1150-1179`).
  2. `DISTINCT ON (key) … ORDER BY key, key_order` to select each key's head first, then filter that head by readiness.
- Accept a rewrite only if it is no slower with fresh statistics and is bounded with stale ones. Guard it with the same plan-shape integration test as A1.

**A2 measurements (second round).** Full claim statement, 20 000 ordered messages, limit 128, PostgreSQL 17:

| Barrier | 2 000 keys × 10, stale | 2 000 keys, fresh | 20 keys × 1 000, stale | 20 keys, fresh |
| --- | --- | --- | --- | --- |
| Current `NOT EXISTS (earlier key_order)` | 1.6 ms | 1.4 ms | 179 ms | **180 ms** |
| `key_order = (SELECT min(key_order) …)` | 44 ms | 43 ms | 196 ms | 211 ms |
| `(key, key_order) IN (SELECT key, min(key_order) … GROUP BY key)` | 7.9 ms | 7.3 ms | 5.7 ms | 3.2 ms |

Findings:
- **The worst case is long keys, not stale statistics.** With 20 keys there are only 20 eligible heads, so the limit is never reached. The claim walks every candidate with one index probe each (20 000 probes, 180 ms) on every poll while such a backlog exists, even with fresh statistics. Few keys with many messages each is a typical event-processor shape, and B1 polls a busy queue more often.
- The stale-statistics case is state-dependent. The first reproduction (no column statistics yet) took about 1 s; with column statistics from an earlier `ANALYZE` it took 1.6 ms. The statement's real problem is plan instability.
- `IN … GROUP BY key` is bounded in every state measured, but it costs 5× more in the common many-short-keys case. It also aggregates every ordered row in the queue, so it grows with the backlog.
- `min()` and `NOT EXISTS … OFFSET 0` are rejected: no better, or worse.

Options, to decide before implementing:
1. A recursive "loose index scan" that visits each key's head through `idx_<table>_ordered_msg`: cost proportional to the number of keys, independent of messages per key.
2. Pick per poll: the current statement, falling back to `IN … GROUP BY` when the previous claim on the queue returned fewer rows than its limit.
3. Accept it, document it, and steer long-key workloads to the shard-owned engine, which has no claim.

### A3. Index choice inside the claim's select

Even after A1, the claim's inner select under stale statistics scans `idx_<table>_ordered_msg` and reads all 20 000 rows, instead of using the partial index `idx_<table>_unordered_ready`. That accounts for the remaining 3–4 ms. Investigate whether the partial index's predicate fails to match because the query writes `= FALSE` where the index says `NOT …`. If so, aligning the predicate text is a cheap win. Measure with the A1 test setup.

### A4. Operational guidance

Document that a queue table which drains to empty is exposed to stale statistics, and that per-table autovacuum analyze settings help (`autovacuum_analyze_scale_factor = 0`, a small `autovacuum_analyze_threshold`). This is a stopgap until A1 and A2 ship, not a replacement for them.

## Workstream B — Fetcher scheduling

### B1. Poll again when a poll fills every free slot

Replace `scheduleAtFixedRate` in `CentralizedMessageFetcher` with a self-scheduling loop:
- After a poll, if any queue got as many messages as it had free slots, schedule the next poll as soon as a worker finishes. The worker's `finally` block, which already decrements `activeWorkers`, signals the fetcher.
- Otherwise wait the polling interval.
- Coalesce wake-ups so that a burst of handler completions triggers one poll, not one each.

Shard-owned already does this (`ShardPump` loops while it delivers, and a handler completion signals the wakeup).

Investigate first:
- Write a throughput test with a no-op handler, 8 consumers, 20 ms polling, offering 1 000 msg/s. Today it should plateau at about 400 msg/s, the arithmetic ceiling.
- Keep the test as a regression guard in the opt-in benchmark suite (`-Dbenchmark.run=true`).
- Check that the Bug #19 guard (`Math.max(0, …)`, never over-fetch) still holds. Refilling on a freed slot fetches only what is free, so it should.

Until B1 ships, document the `parallelConsumers / pollingInterval` ceiling next to `parallelConsumers`.

## Workstream C — Idle polling cost and the polling optimizer

### C1. Turn the centralized polling optimizer on by default in the builder

Today `PostgresqlDurableQueues.java:719-720` chooses `QueuePollingOptimizer.None()` when there is no `MultiTableChangeListener`. Spring is unaffected because the starter always creates the listener bean, with a 2 s backoff cap. Plain-builder users poll every queue every 20 ms forever.

The catch: without LISTEN/NOTIFY, nothing resets the backoff when another node enqueues a message. The worst-case extra latency equals the cap, which the builder's factory sets at `pollingInterval × 20` (400 ms at 20 ms polling). Proposal:
- Use `CentralizedQueuePollingOptimizer` whether or not a listener exists.
- Without a listener, cap the backoff lower, for example 10 × the polling interval (200 ms). That cuts idle claims by roughly 10× and adds at most 200 ms to the first message after an idle period.
- Make the cap a builder setting, and allow `None()` as an explicit opt-out.

Investigate:
- Count idle statements per second per queue with `pg_stat_statements`, before and after.
- Measure first-message latency after 1 minute idle, with the message enqueued from another node and from the same node.

### C2. Reset backoff on a local enqueue

`messageAdded` is only ever called from the LISTEN/NOTIFY path (`PostgresqlDurableQueues.java:565,576`). An enqueue in the same JVM should reset that queue's optimizer after commit, which removes the C1 latency penalty for local producers. A `UnitOfWork` after-commit callback is the natural hook.

### C3. Delayed and retried messages

A retry with a delay sends a notification when the row is updated, not when the message becomes due. With backoff at its cap, a due message can wait up to the cap. Two options:
- When a poll returns nothing, let the optimizer cap its next delay at the earliest `next_delivery_ts` in the queue. Shard-owned computes this "next visible" interval on the server.
- Accept the latency and document it.

Investigate: retry with a 5 s delay on an idle queue, then measure how late the redelivery is compared with the requested delay.

### C4. Fewer statements per poll

- **Stuck-message reset:** `resetMessagesStuckBeingDeliveredAcrossMultipleQueues` runs on every poll. It only needs to run about once per `messageHandlingTimeout / N`. Rate-limit it.
- **Two claim statements:** the ordered claim runs first and returns 0 rows on queues that never get ordered messages. Options:
  - Remember per queue that no ordered message has been seen. Reset that flag on an enqueue with a key and after any resurrect or retry of a keyed message, and re-check every N polls to stay safe across nodes.
  - Merge both claims into one statement. This is harder and depends on A2.
- **Partial fill:** if the ordered claim returns fewer rows than there are free slots, the unordered claim is skipped that poll, so unordered messages on mixed queues are partly starved. Run the unordered claim for the remaining slots.

Measure: `pg_stat_statements` calls and total time per statement at 0, 100 and 5 000 msg/s on 10 queues, before and after.

## Workstream D — Handler transactions and connections

### Why this matters

`SingleOperationTransactionDurableQueuesInterceptor.intercept(HandleQueuedMessage)` wraps every handler in `withUnitOfWork`. `GenericHandleAwareUnitOfWork.start()` (`GenericHandleAwareUnitOfWorkFactory.java:134`) opens a JDBI handle and begins a transaction immediately, and holds it for the whole handler. On success, the fetcher then acknowledges the message in a second unit of work, with a second connection checkout and a second commit.

With 128 consumers and a 10-connection pool, about 118 handlers are waiting on HikariCP at any moment. That fits the report's drain figures better than thread overhead does. Moving to virtual threads alone (report item 4) would just make more threads wait on the same 10 connections.

### D0. Measure before changing anything

- Rerun the drain benchmark (10 queues × 128 consumers, pool 10) with HikariCP metrics on: `hikaricp_connections_pending`, `hikaricp_connections_acquire_seconds` and `hikaricp_connections_usage_seconds`.
- Repeat with pool sizes 10, 32 and 140. If throughput scales with pool size, connections are the bottleneck.
- Check whether the Rust no-op handler ran inside a transaction. If it did not, the report's 6.6k vs 16.9k msg/s comparison is not like for like.
- Profile the drain with JFR (allocation, lock contention, `jdk.ThreadPark`) to put the CPU cost on JSON mapping, unit-of-work setup or thread hand-off.

### D1. Acknowledge inside the handler's unit of work

Move the success-path acknowledgement into the same unit of work as the handler, as the last step of the interceptor chain. Because nested `withUnitOfWork` joins the existing unit of work, `acknowledgeMessageAsHandled` joins the handler's transaction.

Effects:
- One connection checkout and one commit per message instead of two.
- The handler's database side effects and the acknowledgement become atomic. Today a crash between the commit and the acknowledgement redelivers a message whose effects have already been committed.

Constraints:
- `isManuallyMarkedForRedelivery()` must still retry rather than acknowledge.
- Handlers with `UnitOfWorkBoundaryOwningQueuedMessageHandler` (`UnitOfWorkMode.NONE`) keep the separate acknowledgement.
- Retry and dead-letter must stay in their own unit of work, because the handler's transaction has rolled back by then.
- Spring-managed units of work (`SpringTransactionAwareJdbiUnitOfWorkFactory`) need the same behaviour. Test both factories.

Investigate:
- An integration test that kills the handler thread between the handler's commit and the acknowledgement, and asserts that it is no longer possible to commit the effect without the acknowledgement.
- Benchmark the drain before and after.

### D2. Acquire the connection lazily

Make `GenericHandleAwareUnitOfWork` open its handle on the first `handle()` call instead of in `start()`. A handler that never touches the database, or touches it only at the end after a slow external call, would then hold no connection while it waits. This is the general form of what `UnitOfWorkMode.NONE` asks handlers to do by hand.

Risks:
- Code that relies on `start()` beginning a transaction, for example lifecycle callbacks that expect an open handle.
- The Spring factories, which take the connection from the `DataSourceTransactionManager`. `LazyConnectionDataSourceProxy` is Spring's equivalent. Shard-owned's `ShardRuntime.java:72` documents why it rejects that proxy, so read that first.

Treat D2 as an investigation spike: list every caller of `handle()` and the lifecycle callbacks, then prototype it behind a flag.

### D3. Check connection budget at startup

Shard-owned's `PoolBudget` refuses, at startup, a pool that its pumps would exhaust. The classic queue could warn (not fail, since that would be a behaviour change) when the sum of `parallelConsumers` across consumers, plus the fetcher and the listener, exceeds the pool's maximum size. It cannot always read the pool size. Use `HikariDataSource` when available and skip the check otherwise.

### D4. Virtual threads for handlers

Default the worker pool to virtual threads with a semaphore of `parallelConsumers` permits, as shard-owned does (`ShardRuntime.java:205`). Users can already pass their own executor through `ConsumeFromQueue.consumerExecutorService`, so a benchmark needs no code change. Do D0 and D1 first, so the effect of virtual threads is not hidden behind connection waits. Thread-local unit-of-work state must still work, and it should because each handler runs on its own virtual thread.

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

## Workstream E — Small fixes

- **E1. `getDeliveryMode()`**: return `IN_ORDER` when `getMessage()` is an `OrderedMessage`, or carry the row's `delivery_mode` through. Update the unit test. The Rust interop test that pins the current behaviour has to change at the same time.
- **E2. Readable dead-letter errors**: when storing `last_delivery_error`, unwrap `UnitOfWorkException`, or store the root cause's summary first, followed by the full trace. Keep the full chain so nothing is lost.
- **E3. HikariCP `minimumIdle`**: document a lower `minimumIdle` for services that only consume queues. Do not change any default.

## Workstream F — Shard-owned implementation

Shard-owned already avoids most of the report's weaknesses:
- It has no claim join.
- It refills a slot as soon as a handler finishes.
- It wakes on LISTEN/NOTIFY, with a backstop poll and a backing-off sweep.
- It runs handlers on virtual threads.
- It wraps no unit of work around handlers.
- It acknowledges in batches.
- It reports `getDeliveryMode()` correctly.

The review did find the following. F1–F3 were confirmed by reading the code; the rest come from the code review and should be confirmed by the test listed with each.

### Correctness (fix first)

- **F1. Attempt count is lost on takeover.** The delivery read returns only `(seq, payload, payload_type)` (`ShardOwnedStorage.java:1001-1006`). Attempts are counted only in memory (`ShardOwner.java:110,579`), so they restart at 1 under a new owner. `scheduleRetry` then overwrites the database value with that lower count. As a result, `bumpAttemptsOnTakeover` (`ShardOwnedStorage.java:853-859`), which exists to stop a JVM-crashing poison message from looping forever, achieves nothing. Every rebalance also grants fresh attempts.
  - Test: fail a message N−1 times, force a takeover, and assert that the next failure dead-letters it.
  - Fix options. The delivery read must not grow: `MessageHandler`'s javadoc keeps `attempts` out of the hot `SELECT` on purpose. So read the stored count on the failure path, which may be slow, the first time a message fails under an owner. The open question is what the stored count means. `bumpAttemptsOnTakeover` adds 1 to **every** unacknowledged row of the shard, so once the count is honoured, each rebalance costs every backlog message an attempt. With the adapter's default budget, a message that waits through two rolling deploys and then fails once would be dead-lettered.
    1. **Honour the count as it is.** Poison messages that crash the JVM are stopped, but rebalances consume attempts.
    2. **Honour the count, and bump only rows the previous owner could have had in flight.** That is the first `parallelConsumers` visible rows above the acknowledged floor, plus rows with a scheduled retry. Rebalances become nearly free; the cost is that the bump becomes a heuristic.
    3. **Count takeovers in a separate column.** Exact, but it is a schema change: an additive `ALTER TABLE … ADD COLUMN IF NOT EXISTS` through `ShardOwnedSchema`.
- **F2. Throwables outside `RuntimeException` are never counted.** `runHandler` catches only `RuntimeException` (`ShardOwner.java:542`). An `Error` or a sneaky-thrown checked exception frees the slot with no attempt recorded, so the message loops with no dead-letter.
  - Fix: route `Throwable` to `onFailure`, then rethrow critical errors (`Exceptions.rethrowIfCriticalError`, as the classic fetcher does).
  - Check `OrderedShardOwner` for the same pattern.
- **F3. Failure-path writes are not fenced.** `scheduleRetry` and `moveToDeadLetter` (`ShardOwnedStorage.java:~1356-1410`) have no `stillOwnedClause`, unlike acknowledgements. An owner that has lost its lease can delay or dead-letter a row that the new owner is delivering.
  - Fix: apply the fence clause and treat 0 rows updated as "no longer owner".
  - Test: inject a failure after a fence bump.
- **F4. Manual redelivery loses the delay and counts as a failure.** In `adapter/ShardOwnedDurableQueueConsumer`, `ManualRedeliveryRequested` drops the requested delay and records a failed attempt, so `markForRedeliveryIn` can dead-letter a healthy message. Carry the delay through and do not count the attempt. Parity with the classic queue is the spec.
- **F5. Retrying messages show no error.** Only the type and message of the top-level exception are kept (`ShardOwner.java:587`), and only when the message is dead-lettered. `scheduleRetry` writes no error, and the live table has no `last_error` column. Decide whether to add a nullable column through a schema contributor change. Either way, store the root cause.

### Performance (measure first)

- **F6. Reads far more rows than it dispatches.** `readFromCursor` reads up to `readBatchSize` (500) rows, payloads included, but dispatches only as many as there are free permits (default 8). Each handler completion triggers a read. Limit the read to `min(readBatchSize, availablePermits)`, or keep a bounded read-ahead buffer.
  - Measure: rows and `shared_blks_hit` per call in `pg_stat_statements`, the `cursorReadsPerMessage` metric, and a run with 64 KB payloads.
- **F7. The retry update is not a HOT update.** The javadoc says it is, but `visible_at` is indexed. Check `n_tup_hot_upd` against `n_tup_upd` after a retry storm, then fix either the comment or the index design.
- **F8. Unordered lanes have no batched read.** Only `OrderedShardOwner` implements `BatchReadableOwner`. Count statements per wakeup with 64 unordered shards per pump before implementing it.
- **F9. Pull-session claim under stale statistics.** `claimForSession` (`ShardOwnedStorage.java:448-454`) has the classic claim's shape. Run the EXPLAIN reproduction from A1 against it.
- **F10. NOTIFY cost.**
  - One global channel means every process wakes for every queue. Consider one channel per queue.
  - The local hand-off path notifies even though the local owner already has the rows. Skip that notification.
  - Measure commit throughput with N concurrent producers, with NOTIFY on and off.
- **F11. Takeover write amplification.** `bumpAttemptsOnTakeover` rewrites every backlog row of the shard. After F1, consider bumping only rows that were in flight. Check `pg_stat_wal` across a rebalance with a large backlog.

### Hygiene

- **F12.** The module's `CLAUDE.md` gives two idle-cost figures that contradict each other: "~4 q/s per owned shard" and "84 statements / 3 s per queue". Measure the real figure and fix the text.
- **F13.** `instanceId` defaults to the hostname, so two JVMs on one host count as one instance and skew `fairShare`. Default to hostname plus PID, or a random suffix.

### What the classic queue can borrow from shard-owned

| Shard-owned mechanism | Classic queue item |
| --- | --- |
| Loop while delivering; signal the poller when a handler finishes | B1 |
| Backoff that resets on any delivery; deadline from the server-computed next-visible time | C1, C3 |
| `LATERAL … LIMIT` to force a stable plan | A2 |
| Virtual-thread handlers behind a semaphore; no unit of work around the handler | D1/D2 (D4 closed, no measured gain) |
| `PoolBudget` startup check | D3 |
| Batched acknowledgements on the poller's connection | Follow-up to D1. Only for handlers that do not need an atomic acknowledgement. |

## Sequencing

1. **Quick, low-risk fixes:** A1 with its plan-shape test, E1, E2, A4 documentation, and the B1 ceiling note.
2. **Shard-owned correctness:** F1–F4, each with a failing test written first.
3. **Measurement round:** D0, the C1/C4 statement counts, and the F6/F9/F10 measurements. Record baselines with `scripts/test-timings.sh --csv` and the benchmark suite.
4. **Throughput:** B1, C1 + C2, then C4.
5. **Connections:** D1. D4 is closed (no measured gain up to 40 connections; see the D4 note). D2 stays a spike until D0 shows it is needed.
6. **Harder SQL work:** A2 and A3, and C3.

## Appendix — stale-statistics reproduction

Scratch PostgreSQL 17 with the 0.60 table DDL and the three indexes from `PostgresqlDurableQueues.contribute`, created `WITH (autovacuum_enabled = false)` so the stale statistics persist:

```sql
-- 1. fill 20 000 rows into one queue, then drain
INSERT INTO dq (id, queue_name, message_payload, message_payload_type, added_ts, next_delivery_ts, delivery_mode)
SELECT gen_random_uuid()::text, 'q0', '{}'::jsonb, 'T', now() - interval '1 hour',
       now() - interval '1 hour' + g * interval '1 ms', 'NORMAL'
FROM generate_series(1, 20000) g;
DELETE FROM dq;
-- 2. analyze while empty: reltuples = 0, relpages > 0
ANALYZE dq;
-- 3. burst arrives (repeat the INSERT), then EXPLAIN ANALYZE each claim variant inside BEGIN … ROLLBACK
```

Analyzing a table that has never held rows does **not** reproduce the problem. With `relpages = 0`, PostgreSQL estimates the row count from the table's actual size on disk.
