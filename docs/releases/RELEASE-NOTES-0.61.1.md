# Essentials 0.61.1 — Release Notes

_Covers everything since `0.61.0`: 17 commits, 222 files, +17k/−1,518 lines._

0.61.1 is the first patch release of the 0.61 line. It stays on the 0.61.0 platform (Java 25, Spring Boot 4.1, Jackson
3 only) and removes no public API. Most of it is bug fixes (§3): exclusive subscriptions whose resume point froze
after a fenced-lock hand-over, an asynchronous subscription that could skip an event for good after an I/O retry, a
durable-queue handler slower than `message-handling-timeout` delivered a second time beside itself (fixed by an opt-in
claim heartbeat), shard-owned messages that showed no error until they were dead-lettered, and a `LocalEventBus` that
parked a publishing thread for 100 ms or more.

That last fix is the one most applications will notice. Every Spring application on the event-store starter that uses
classic `PostgresqlDurableQueues` paid a fixed wait of at least 100 ms whenever two threads published to the event bus
at the same moment, which happens routinely under concurrent load. Measured in the trading demo on this release:
market-buy request p99 302 ms → 7 ms, placed-to-booked p50 1 461 ms → 337 ms. An application on CDC and the
shard-owned queue was not affected (booked p50 unchanged at 161 ms). §3 gives the numbers measured on the fix alone.

**What you must do.** For most applications: move `essentials.version` to `0.61.1` and read §1.1. Deployments running
`essentials.schema.mode=validate` must apply the new schema change `durable-subscriptions-fence-token`, and, on the
shard-owned queue, re-apply `engine-schema`, before the first start (§1); in the default `create` mode both are
applied on start. The fence token that now guards an exclusive subscription's resume point only takes full effect once
every instance runs 0.61.1. One behaviour change compiles clean: a classic queue that holds no ordered message skips
the ordered claim, so an ordered message queued by another node can wait up to 1 s longer (§1.1, opt-out). §1 also
says what to do if the fenced-lock table is ever recreated.

**The persisted format does not change.** Events, queue payloads and documents written by 0.61.0 read back unchanged.
The schema gains two nullable columns, `durable_subscriptions.fence_token` and `last_error` on the shard-owned live
tables, so instances of 0.61.0 keep working against the altered tables during a rolling upgrade.

Beside the fixes come three additive features (§2): opt-in, enqueues that stop serialising their commits on `NOTIFY`
(`essentials.durable-queues.change-notification=after-commit`) and an interruptible notify-polling wait that lets a
NOTIFY wake a backed-off subscription at once; always on, a stuck-message reset and a `purgeQueue` outside a
transaction that work in bounded chunks. The `essentials` Claude Code plugin ships as `0.61.1` (§4).

---

## Table of contents

1. [Breaking — what you MUST apply](#1-breaking--what-you-must-apply)
   - [1.1 ⚠️ Silent behaviour changes](#11-️-silent-behaviour-changes)
2. [New features](#2-new-features)
   - [2.1 Durable queues: enqueues can stop serialising their commits on `NOTIFY`, opt-in (`postgresql-queue`, Spring Boot starter)](#21-durable-queues-enqueues-can-stop-serialising-their-commits-on-notify-opt-in-postgresql-queue-spring-boot-starter)
   - [2.2 Durable queues: the stuck-message reset and `purgeQueue` work in bounded chunks (`postgresql-queue`)](#22-durable-queues-the-stuck-message-reset-and-purgequeue-work-in-bounded-chunks-postgresql-queue)
   - [2.3 Notify-polling: a NOTIFY can end the wait between polls, opt-in (`postgresql-event-store`, Spring Boot starter)](#23-notify-polling-a-notify-can-end-the-wait-between-polls-opt-in-postgresql-event-store-spring-boot-starter)
3. [Bug fixes](#3-bug-fixes)
4. [The `essentials` Claude Code plugin](#4-the-essentials-claude-code-plugin)
5. [Examples](#5-examples)
6. [Documentation](#6-documentation)
7. [Build and tooling](#7-build-and-tooling)

---

## 1. Breaking — what you MUST apply

**Under `essentials.schema.mode=validate`: apply the new schema change `durable-subscriptions-fence-token` before the
first start (`postgresql-event-store`).** It adds a nullable column `fence_token BIGINT` to the durable subscriptions
table (default name `durable_subscriptions`), which fences resume-point saves of exclusive subscriptions by their lock
token (§3). Under `create` (the default) the column is added on start, only when it is missing, so a running instance is
not locked out of the table. Under `validate` the first start is refused, naming `durable-subscriptions-fence-token` as
not applied: run with `emit` to write the script and apply it, or run the statement yourself
(`ALTER TABLE durable_subscriptions ADD COLUMN IF NOT EXISTS fence_token BIGINT`) and then the script's ledger insert.
The column is nullable, so instances of the previous release keep working against the altered table during a rolling
upgrade. Their saves carry no token and are checked by the reposition epoch alone, as before, so **the hazard the
column fixes (§3) persists until every instance runs this release**.

**Under `essentials.schema.mode=validate`, shard-owned queues: re-apply the `engine-schema` change before the first
start (`postgresql-queue-shard-owned`).** It now also adds a nullable column `last_error text` to both live tables
(`ALTER TABLE shard_queue_unordered ADD COLUMN IF NOT EXISTS last_error text`, the same for `shard_queue_ordered`), so
`validate` reports the change as applied with other statements until it is re-applied: run with `emit` to write the
script and apply it. Under `create` (the default) the columns are added on start, only when missing. The column is
nullable with no default, so adding it only changes the catalog, and instances of the previous release keep working
against the altered tables during a rolling upgrade; they just store no error (§3).

**If the fenced-lock tokens restart, clear the stored tokens.** Lock tokens only ever grow while the fenced-locks table
(default `fenced_locks`) keeps its rows. If that table is dropped and recreated, truncated, restored from an older backup,
or the lock manager is pointed at a different table, new lock holders get tokens lower than those stored in
`durable_subscriptions.fence_token`, and every save of an exclusive subscription is refused (one WARN per subscription:
`Did not save resumeFromAndIncluding … was written by a newer fenced lock holder (stored fence token is newer than …)`;
the stored resume point stops moving). Recovery: with the exclusive subscriptions stopped, or at least before their next
save, run `UPDATE durable_subscriptions SET fence_token = NULL` (all rows, or `WHERE subscriber_id = …` for one); the
next save of each lock holder then stores its own token.

### 1.1 ⚠️ Silent behaviour changes

- **Classic durable queues (`postgresql-queue`): a queue that holds no ordered message stops running the ordered
  claim on every poll.** Each poll used to claim ordered messages first and unordered ones second; on a queue that
  never receives an `OrderedMessage` the first statement always came back empty and cost one database round trip on
  the poller's single thread. Now a check finds that the queue holds no ordered message outside its dead letter
  queue, and polls leave that statement out until the next check, once a second. Measured with the
  `SteadyStateClaimCostBenchmarkIT` and the new `OrderedClaimOnUnorderedQueuesBenchmarkIT` (three alternating rounds
  each): claim statements per delivered message drop from 0.50 to 0.25 at 200 and 2 000 msg/s, all statements on ten
  unordered queues at 100 msg/s drop by 37%, and delivery latency is unchanged against a local database. The saving
  grows with the round-trip time to the database.

  What can change for you: an ordered message that **another** node queues or resurrects - or that is inserted by
  SQL - onto a queue that held no ordered message is noticed at the next check, so it can be delivered up to the
  re-check interval (1 s) later than before. An ordered message this node queues, retries or resurrects is delivered
  at once, and queues that hold ordered messages never skip. To restore the previous behaviour, set
  `PostgresqlDurableQueuesBuilder.setOrderedClaimSkipRecheckInterval(Duration.ZERO)`, or in Spring Boot
  `essentials.durable-queues.ordered-claim-skip-recheck-interval=0`. A shorter interval narrows the extra wait at
  the cost of one more existence check per queue per interval. That check uses the index on
  `(queue_name, key, key_order)` and filters out dead letters row by row, so on a queue holding many ordered
  dead-letter messages and no live ones it reads all of those dead-letter rows - as the ordered claim it replaces did
  on every poll.

---

## 2. New features

### 2.1 Durable queues: enqueues can stop serialising their commits on `NOTIFY`, opt-in (`postgresql-queue`, Spring Boot starter)

`PostgresqlDurableQueues` wakes the consumers on other instances through LISTEN/NOTIFY. Until now, and still by
default, a per-row `INSERT OR UPDATE` trigger on the queue table sends the notification inside the enqueuing
transaction, so every enqueue's commit takes PostgreSQL's global notify lock. With many small concurrent enqueue
transactions - the outbox shape - they queue up on that lock: in the `ClassicQueueCostIT` benchmark 8 one-message
producers spent about 65 % of active backend time waiting on it.

New: `PostgresqlDurableQueuesBuilder.setChangeNotification(QueueChangeNotification.AFTER_COMMIT)`, in Spring Boot
`essentials.durable-queues.change-notification=after-commit` (default `table-trigger`, unchanged behaviour). The trigger
is dropped, and after a transaction that queued a deliverable message commits, one background thread per
`PostgresqlDurableQueues` sends one `pg_notify` per queue name for everything queued since its previous send, in one
statement outside the caller's transaction. In the benchmark the lock wait went to 0 % and throughput doubled. The
payload is accepted by older releases' consumers, and consumers of this release accept both payloads.

Enable it once every instance that shares the queue table runs this release (an older instance re-installs the
trigger when it starts; nothing breaks, it just costs the lock again). What you lose: code subscribed to
`QueueTableNotification` on the `MultiTableChangeListener` no longer sees per-row events (claims, retries, dead
letters, delayed messages), and rows inserted with hand-written SQL are not announced - they are found by polling,
within the backoff cap (`max-polling-interval`, 2 s by default). Dropping the trigger is a schema change
(`change-notification-trigger-removal`): with `essentials.schema.mode=validate`, run the emitted script first. No effect
without a `MultiTableChangeListener`.

Whether the trigger exists is a property of the shared table, so one instance left at `table-trigger` (or still on an
older release) re-installs it and takes the benefit away from every `after-commit` instance. That is now visible: an
`AFTER_COMMIT` instance looks the trigger up when it starts and every five minutes, on its notifier thread (never per
enqueue or poll), and logs a WARN naming the table once each time it finds it back - `This instance uses
QueueChangeNotification.AFTER_COMMIT, but the change-notification trigger 'notify_on_<table>_changes' is installed on the
queue table ...`. Configure every instance sharing the table with `after-commit`.

### 2.2 Durable queues: the stuck-message reset and `purgeQueue` work in bounded chunks (`postgresql-queue`)

Two statements of `PostgresqlDurableQueues` had no upper bound on the rows they touched, so a large backlog became one
long statement holding row locks that the claim and acknowledgement paths of every instance wait for.

- **Stuck-message reset.** The reset that takes back messages whose delivery is older than
  `messageHandlingTimeout` now takes back at most 1 000 messages per run
  (`PostgresqlDurableQueues.DEFAULT_STUCK_MESSAGE_RESET_CHUNK_SIZE`), and skips a row another transaction holds (an
  acknowledgement, or the claim heartbeat refreshing it) instead of waiting for it. A run that takes back a full chunk
  leaves its once-per-timeout throttle where it was, so the next poll resets the next chunk: a backlog of more than
  1 000 stuck messages, for example after an instance with many claimed messages dies, is taken back over a few
  consecutive polls rather than in one statement. Each run logs its own `Took back N message(s) ...` INFO line. When
  nothing is stuck, nothing changes: still one statement per queue per timeout.
- **`purgeQueue`.** Called outside a unit of work (or Spring transaction), it now deletes the queue's messages in
  chunks of at most 1 000 (`DEFAULT_PURGE_QUEUE_CHUNK_SIZE`), each in its own short transaction, until a chunk deletes
  nothing, and returns the total as before. Only messages queued before the purge started are deleted - judged by
  their `added_ts`, which the enqueuing instance stamps from its own clock, so clock skew between instances blurs that
  line by the skew - so messages queued while it runs are kept and the purge ends even while producers keep queueing.
  It is no longer all-or-nothing: if a chunk fails, the chunks before it stay deleted. Called inside a unit of work,
  it still joins it and deletes in one statement, atomic with the caller's work - which is how `Inbox`/`Outbox`
  `deleteAllMessages()` and event-processor resets behave when they run in a transaction.
  `SingleOperationTransactionDurableQueuesInterceptor` no longer opens a unit of work around `PurgeQueue`;
  `purgeQueue` manages its transactions itself. A custom `DurableQueuesInterceptor` that intercepts `PurgeQueue` and
  needs a unit of work must open it itself.

`DurableQueuesSql` keeps `getResetMessagesStuckBeingDeliveredSql()` and
`getResetMessagesStuckBeingDeliveredAcrossMultipleQueuesSql()` unchanged but deprecated; the engine uses the new
`getResetMessagesStuckBeingDelivered[AcrossMultipleQueues]ChunkSql()` and `getPurgeQueueChunkSql()`. Nothing to do on
upgrade. They now carry `@Deprecated(since = "0.62.0")`.

The `DurableQueues.purgeQueue(PurgeQueue)` contract now says what every implementation guarantees: inside a unit of
work it is atomic with it; outside one it may purge non-atomically (a failure can leave the queue partly purged, so
retry it), and messages queued while it runs may survive. It also documents where `PostgresqlDurableQueues`,
`MongoDurableQueues` and `ShardOwnedDurableQueues` differ. No behaviour change.

### 2.3 Notify-polling: a NOTIFY can end the wait between polls, opt-in (`postgresql-event-store`, Spring Boot starter)

With notify-polling on, a NOTIFY used to shorten only the *next* wait of a backed-off polling subscription: the wait in
progress ran to its end, so on a quiet system `max-delay` was both the cap on the query rate and the wake-up latency.
The new opt-in `essentials.eventstore.subscription-manager.notify-polling.interruptible-wait=true` (without Spring:
`NotifyPollingSettings.withInterruptibleWait(true)`, or the new fifth record component) ends the wait as soon as the
aggregate type's notify epoch moves. `max-delay` can then be raised (for example to `5s`) to lower the query rate of a
quiet subscription without raising its wake-up latency, which becomes the listener's polling interval plus one poll.

- **What you must do:** nothing. It is off by default, and only applies when `notify-polling.enabled=true`. With
  notify-polling off nothing changes.
- **Wake-up latency floor:** NOTIFYs are read by the shared `MultiTableChangeListener`, every
  `essentials.multi-table-change-listener.polling-interval` (default 50 ms), so a wake-up takes up to that long.
  Lowering the interval (for example to `PT0.01S`) runs no extra SQL - a listener poll only reads what the server has
  already pushed to the socket - but it is shared, so the durable queues' NOTIFY wake-ups get faster too.
- **Bounded:** NOTIFYs collapse into one epoch change, and an early wake-up comes at most once per
  `notify-polling.initial-delay` per subscription, so a burst of appends cannot turn into a poll storm. The wait runs on
  the subscription's existing polling thread (no thread is added) and ends at once when the subscription is stopped.
- **SPI, additive:** `EventStorePollingOptimizer` gains two default methods, `eventStorePollingStarting()` (called
  before every poll; does nothing by default) and `awaitNextPoll(long delayMs)` (sleeps `delayMs` by default), so a
  custom optimizer is unaffected. `NotifyEpochSource.awaitEpochChange(...)` and the new `NotifyEpoch` are the wait primitive.
- **Measured** (`NotifyWakeUpLatencyBenchmarkIT`; full tables in `docs/archive/subscription-improvements.md`, "S2:
  implemented and measured 2026-11-27"): at one append every 10 s per aggregate type and `max-delay=5s`, p95 wake-up
  latency 56 ms (17 ms with a 10 ms listener interval) against 903 ms for Phase 1 at `max-delay=1s`, and 0.79 polls per
  second per subscription against 1.36 (plain polling: 1.99).
- **Listener reconnect:** NOTIFYs sent while the `MultiTableChangeListener`'s LISTEN connection is down are lost. Once it
  re-establishes the connection, the listener now publishes a `ListenConnectionReestablished` on its event bus (new type in
  `foundation`, published once per reconnect, before any notification from the new connection), and `NotifyEpochSource`
  advances every table's epoch on it, so every waiting subscription polls once at once instead of sleeping out up to
  `max-delay`. Cost: one extra poll per subscription per reconnect. An application subscriber on the bus that assumes
  every event it receives is a `TableChangeNotification` or `PersistedEvents` must ignore the new type. A NOTIFY lost any
  other way (a bus dropping notifications on overflow) still costs up to `max-delay`, so keep `max-delay` an acceptable
  worst-case latency. Pinned by `NotifyInterruptibleWaitIT`.
- **Decorating optimizers:** a wrapper around an optimizer must forward both new methods to its delegate. Forwarding
  neither makes the wake-up latency the full `max-delay`; forwarding only `awaitNextPoll` makes the subscription poll every
  `initial-delay` instead of backing off. Nothing logs either.
- **Known limit:** the wake-up is only as fast as the NOTIFY. When other aggregate types with the notify trigger take
  tens of thousands of appends per second on the same database, the listener falls seconds behind and a subscription
  wakes on its backoff timeout instead, up to `max-delay`. Keep notify-polling for aggregate types that are appended to
  rarely, or use a smaller `max-delay`.

---

## 3. Bug fixes

| Area | Fix | Commit |
|---|---|---|
| Shard-owned queues (`postgresql-queue-shard-owned`, adapter, admin API) | A shard-owned message that kept failing showed no error until it was dead-lettered: the live tables had no `last_error` column, the owner's retry stored none, a pull session's `fail` discarded it, and a takeover that dead-lettered a message whose attempts were used up stored only the generic `EXHAUSTED_BY_TAKEOVERS` text. Now the owner's retry and a session's `fail` store the error on the live row (rendered like a dead letter's: `<type>: <message>`, with a `Root cause: ...` summary first when the exception wraps another), and the takeover dead-letter keeps the stored error, falling back to the generic text only when none was recorded; the texts of that generic message and of `EXHAUSTED_IN_A_RELEASED_HANDLER` no longer claim that no error is kept. The error is read by id only: the new `MessageQueue.lastError(MessageId)` (a `default` returning empty, so other implementations keep compiling), `DurableQueues.getQueuedMessage(...).getLastDeliveryError()` on the adapter, and the admin API's single-message view; a page of messages (`getQueuedMessages`, `messages`) carries no errors, and the delivery path never reads the column. Written only on failure paths. Schema step: §1. Observe: `ShardOwnedFailurePathIT`, `ShardOwnedPullSessionIT`, `ShardOwnedTakeoverAttemptsIT`, `DeadLetterErrorTextOnShardOwnedIT` (RW-3, F5) | |
| Shard-owned queues (`postgresql-queue-shard-owned`), foundation | Cross-instance wake-ups arrived late under load. `ShardWakeupListener` read LISTEN notifications with pgjdbc's `getNotifications(200)`, which hands nothing back while notifications keep arriving less than ~1 ms apart, so an owner on another instance was woken only by the 500 ms backstop poll or later (messages late, never lost). Measured on this release with `ShardWakeupListenerDrainIT` (opt-in, `-Dbenchmark.run=true`), wake-up latency p99 before → after: 200 msg/s 3.4 → 1.4 ms, 1 000 msg/s 202 ms → 0.3 ms, 3 000 msg/s 37 s → 0.6 ms. The listener now drains through the new public foundation class `PostgresqlNotificationDrain` (`open(Connection)`, `next(timeoutMillis)`, `close()`), which turns pgjdbc's 1 ms socket peek off by reflection and falls back to polling with `SELECT 1` (one WARN per JVM) if pgjdbc's internals change. Ported from the event-log branch (`4410621a8`, `28b03e3ff`). | |
| Shard-owned queues (`postgresql-queue-shard-owned`) | On a connection pool that hands out connections with auto-commit off (`spring.datasource.hikari.auto-commit=false`), `ShardWakeupListener` ran its `LISTEN` in a transaction that was never committed, so it received no notification at all: cross-instance wake-ups silently never happened, and owners on other instances were woken only by the backstop poll. The listener now switches auto-commit on for as long as it listens and back off before it returns the connection to the pool. Observe: `ShardWakeupListenerAutoCommitOffIT`, which fails on the previous code. Ported from the event-log branch (`923cb5679`, shard-owned part). | |
| Scheduler (foundation) | During a shutdown the fenced-lock manager can call a callback's `lockReleased` before the async acquiring tick's `lockAcquired` has run (the overlap `LockCallback` documents). `DefaultEssentialsScheduler` stopped in that window scheduled its jobs when the late `lockAcquired` arrived, after its own `stop()`: pg_cron jobs were inserted into `cron.job` and stayed there after the JVM was gone, and an executor job failed with a `NullPointerException` (the executor was already shut down). Rare - the shutdown has to land while the tick acquires the lock. `lockAcquired` now schedules nothing unless the scheduler is started and the lock is still held, and logs at INFO that it skipped. Observe: `EssentialsSchedulerShutdownOverlapIT.a_lockAcquired_arriving_after_stop_released_the_lock_schedules_nothing` (foundation-test) (RW-17) | |
| Inbox / Outbox (foundation) | The same shutdown overlap in `MessageConsumptionMode.SingleGlobalConsumer`: when `lockReleased` ran before the async acquiring tick's `lockAcquired`, the late `lockAcquired` started the exclusive `DurableQueueConsumer` after `stopConsuming()`, so the Inbox or Outbox was consumed without its fenced lock, and with a null message consumer, until the `DurableQueues` stopped. Both callbacks now run under one monitor, and `lockAcquired` starts nothing once the lock is no longer held. Observe: `DurableQueueInboxesTest`/`DurableQueueOutboxesTest.a_SingleGlobalConsumer_lockAcquired_arriving_after_stopConsuming_released_the_lock_starts_no_consumer` (RW-17) | |
| Exclusive subscriptions, view processors (`postgresql-event-store`) | The same shutdown overlap in `ExclusiveAsynchronousSubscription`, `ExclusiveBatchedAsynchronousSubscription`, `ExclusiveInTransactionSubscription`, `ViewEventProcessor` and `PartitionedViewEventProcessor`: when `lockReleased` ran before the async acquiring tick's `lockAcquired`, the late `lockAcquired` subscribed (or started the view's queue consumer and subscriptions, or the partitioned view's forwarding readers) after the component's own `stop()`, with no lock held and nothing left to stop it. While the JVM or Spring context stayed up, events could be handled twice: once by the leaked subscriber and once by the new lock holder (resume-point saves are fenced by the lock token since this release). Each `lockAcquired` now does nothing unless the component is started and the lock is still held; `ExclusiveInTransactionSubscription`'s callbacks now share a monitor. Observe: `ExclusiveSubscriptionLateLockAcquiredTest`, `ViewEventProcessorLockCallbackTest.a_lock_acquired_arriving_after_stop_released_the_lock_starts_no_consumer_and_no_subscriptions`, `PartitionedViewEventProcessorTest.a_lock_acquired_arriving_after_stop_released_the_lock_starts_no_reader_subscriptions` (RW-17) | |
| CDC (`postgresql-event-store`) | PostgreSQL 17.12 and 18 refuse an output plugin that is not listed in `output_plugin_libraries` (default `pgoutput, test_decoding`), so creating a `wal2json` slot fails with `library "wal2json" may not be used as an output plugin`: under `cdc.mode=require` start-up fails, under `auto` subscribers silently stay on polling. What to do: add `wal2json` to the setting (`postgresql.conf`: `output_plugin_libraries = 'pgoutput, test_decoding, wal2json'`; SQL: `ALTER SYSTEM SET output_plugin_libraries = 'pgoutput', 'test_decoding', 'wal2json'`, each name quoted on its own, then `SELECT pg_reload_conf()`), or use `pgoutput`. How to observe: `Wal2JsonLogicalDecodingPlugin.unusableReason` read only "wal2json plugin not usable"; it now names `output_plugin_libraries` and both ways to add `wal2json` (an empty setting is reported as empty, and both suggested fixes list the configured names without blanks). `pgoutput` is unaffected. | ported from `bbf1d28f0`; `d71591b49` |
| Exclusive subscriptions (`postgresql-event-store`) | After a lock hand-over during a database outage, an exclusive subscription's stored resume point stopped moving for as long as the new lock holder held the lock, and the next restart or hand-over redelivered every event since the hand-over (no event was skipped). Cause: the previous holder, stopped while it retried an event, held its resume point at that event, which starts a new reposition epoch, and saved it after the new holder had read the row; saves were not checked against the lock, the newer epoch won, and the reposition-epoch guard then refused every save of the new holder. Affects 0.60.0 to 0.61.0, and the same way the batched exclusive subscription and a graceful stop whose final save lands after another instance took the lock. Fix: every resume-point save of an exclusive subscription carries the token of the fenced lock it acquired (`SubscriptionResumePoint.fencedBy` / `getFenceToken`), the table stores the highest token written (new column `fence_token`, schema change `durable-subscriptions-fence-token`, see §1), a save with a newer token wins whatever its reposition epoch, one with the same token is checked against the epoch as before (a reset still wins over that holder's in-flight saves), and one with an older token is refused. Non-exclusive subscriptions and `resetStoredResumePoint` save without a token and behave as before. `EventStoreSubscription.resetFrom` on an exclusive subscription now saves the reset before it lets go of the lock (it saved after the release, so an instance that took the lock over in between could read the old resume point and resume from there - with the token rule its first save would then have overwritten the reset), so the next lock holder resumes from the reset point; the event handler's `onResetFrom` is now called after that save, while the lock is still held and before the subscription stops (it was called after the release), so no instance delivers from the reset point before it returns - a lock release arriving meanwhile waits for it. Until every instance runs this release, an instance of the previous release still saves without a token (see §1). How to observe: before, the new holder logged once `Did not save resumeFromAndIncluding … the stored resume point was repositioned by another writer (stored reposition epoch is newer than 0)` and `durable_subscriptions.resume_from_and_including_global_eventorder` stayed behind its progress; after, the new holder's saves land and `fence_token` holds its lock's token. A refusal now comes from the previous holder, late, and its WARN also names the fence token. A row frozen by the bug heals at the new holder's first save after the upgrade. Pinned by `PostgresqlDurableSubscriptionRepositoryIT` and `EventStoreSubscriptionManager_2_node_exclusive_resetFrom_IT`. | `af8da527a`, `c8fc24375` |
| Spring event-store unit of work (`spring-postgresql-event-store`) | `SpringTransactionAwareEventStoreUnitOfWorkFactory` never called `PersistedEventsCommitLifecycleCallback#afterRollback`, for any rollback, so a callback that undoes in-memory work for events it saw in `beforeCommit` was never told they were rolled back, and `EventStoreEventBus` never published `PersistedEvents` with `CommitStage.AfterRollback` in a Spring application. The JDBI path (`EventStoreManagedUnitOfWork`) always did. Fix: after a rollback every registered callback's `afterRollback` receives the events persisted in the unit of work, including any a completed `beforeCommit` round had already moved on (the same as the JDBI path). How to observe: before, a subscriber to `PersistedEvents` on `EventStoreEventBus` saw no `CommitStage.AfterRollback` after a Spring transaction that appended events rolled back; after, it receives them. Pinned by `SpringTransactionAwareEventStoreUnitOfWorkFactory_RollbackOnlyIT`. | `0d102d5ed` (RW-1) |
| Redelivery-policy builders (foundation), shard-owned adapter | The WARN (and the startup-report finding) for an incomplete `RedeliveryPolicy`/backoff builder and for a `ShardOwnedDurableQueues` built without a `UnitOfWorkFactory` said `build()` would throw, or the builder would require a factory, "from 0.61". 0.61.0 shipped with both still only WARNing, so the message promised something that did not happen. The text now says a later release will make them fail; the javadoc and the LLM docs say the same. Behaviour is unchanged: both still only WARN. How to observe: the WARN read `… From 0.61 build() will throw an IllegalArgumentException instead.` / `… from 0.61 the builder will require one.`; it now reads `… A later release will make build() throw …` / `… a later release will make the builder require one.` | `0d102d5ed` |
| MongoDB queue documentation (`springdata-mongo-queue`) | `LLM/LLM-springdata-mongo-queue.md` said that with a `SpringMongoTransactionAwareUnitOfWorkFactory` each message is handled inside a `UnitOfWork` of its own. It is not: the factory only lets a `queueMessage` join the caller's `UnitOfWork`, and the handler's MongoDB writes commit one by one, apart from the acknowledgement. The code is unchanged; the doc now says so and shows how a handler opens its own transaction. If you relied on the documented behaviour, wrap the handler body in `unitOfWorkFactory.usingUnitOfWork(...)` or a `TransactionTemplate`. How to observe: a handler that writes two documents and then throws keeps the first write. Making the factory wrap the handler is roadmap item RW-4 (a later minor release, opt-in). | `0d102d5ed` (RW-4, docs part) |
| Aggregates (`eventsourced-aggregates`), Spring unit of work (foundation), `shared` | A subclass of a concrete `modern.AggregateRoot` (`class SpecialOrder extends Order`, where `Order implements WithState<…, OrderState>`) could not be created: resolving its state type read only the class's own interfaces. The same limit applied to a subclass of a concrete `SpringTransactionAwareUnitOfWorkFactory` that does not repeat `UnitOfWorkFactory<…>` itself. Fix: both now resolve the type argument through superclasses and sub-interfaces, mapping type variables on the way, with the new `GenericType.resolveTypeArgument(Class, Class, int)` (returns `Optional<Class<?>>`; additive). `GenericType.resolveGenericTypeForInterface` is unchanged. `EventStreamDeciderCommandTypes.resolveCommandTypeArgument` delegates to it and stays deprecated for removal. How to observe: `new SpecialOrder(…)` threw `IllegalStateException: … doesn't implement generic Interface …WithState …`; it now gets an `OrderState`. A workaround that overrode `resolveStateImplementationClass()` or `resolveUnitOfWorkType()` only for this can be removed. | `0d102d5ed` (RW-5) |
| Fenced locks (foundation) | `acquireLockAsync` called while the lock manager is not started, for a lock name with no kept registration (for example, a component started before the lock manager, or recreated after its predecessor called `cancelAsyncLockAcquiring`), was dropped with only a DEBUG line: the component never got its lock and nothing said so. Behaviour is unchanged - the next `start()` still does not acquire it - but the call is now logged at WARN, naming the lock and the callback, and the javadoc says so. What to do: start the lock manager before the components that acquire locks, or call `acquireLockAsync` again after it started. How to observe: the WARN `Lock Manager isn't started - ignoring async lock acquiring for lock '…'`. | `0d102d5ed` (RW-12) |
| Fenced locks (foundation) | A stop and start of the lock manager after the lock confirmation ended - the documented recovery - logged one WARN per resumed lock registration suggesting a leaked registration, and every callback built with `LockCallback.builder()` was named `LockCallback$1`. On that path the resumes are now logged at INFO; the WARN stays for any other restart. The log line names the callback by its `toString()`, and builder-made callbacks now print their consumers, whose class names say which component created them. How to observe: after a recovery restart, `Resuming async lock acquiring for lock '…'` is INFO instead of WARN and names e.g. `…ViewEventProcessor$$Lambda…` instead of `…LockCallback$1`. | `0d102d5ed` (RW-15) |
| Fenced locks (foundation) | `release()` on a `FencedLock` returned by `lookupLock` (or on a stale instance from an earlier acquisition) while this instance holds the lock does nothing, as since 0.60.1, but did so silently; code such as `lookupLock(name).ifPresent(FencedLock::release)` kept the lock without a trace. It is now logged at WARN, and the javadoc of `FencedLock.release()` and `lookupLock` says only the instance the acquire returned (or `lockAcquired` was given) releases the lock. How to observe: the WARN `Not releasing lock '…': this lock manager holds it, but under another FencedLock instance …`. | `0d102d5ed` (RW-16) |
| Shard-owned queue metrics (`postgresql-queue-shard-owned`, documentation) | The `ShardOwnerMetrics` javadoc called `sweepRecoveries` "the one to watch", but it also counts messages that committed between a cursor read and the head sweep after it - harmless, most often in the start-up sweep - so a dashboard alerting on its value fired falsely. The javadoc (`ShardOwnerMetrics`, `QueueStatistics`) and `LLM/LLM-postgresql-queue-shard-owned.md` now say not to alert on its value: on the ordered lane alert on `sweepRecoveriesBehindCursor` (`ShardOwnedQueue.metrics().snapshot()`), on the unordered lane on `sweepRecoveries` rising as a share of `delivered`. The counters are unchanged. | `0d102d5ed` (NW-4, docs part) |
| Notify-polling (`postgresql-event-store`, Spring Boot starter) | With notify-polling on (`essentials.eventstore.subscription-manager.notify-polling.enabled=true`), one slow asynchronous subscriber on the `MultiTableChangeListener`'s event bus delayed every subscription wake-up - in Spring that bus is the application's shared `EventStoreEventBus`, so any application subscriber on it counted. Cause: the listener published one bus event per appended transaction, and once the slow subscriber let the bus's buffer (1 024 events) fill up, the listener's poll thread parked on every publish; and `NotifyEpochSource` was itself an asynchronous subscriber, so it received each notification only after the slowest subscriber had made room. Measured: after a 5 s burst of single-event appends with one 1 ms/event subscriber on the bus, an append made after the burst woke its subscriptions 64 s later; it now does so in 44 ms. The durable queues' wake-ups go through the same listener and were delayed the same way. Fix: the listener now publishes at most one notification per event-stream table per poll (every notification of such a table carries the same payload, so nothing is lost; the new `EventStreamTableNotificationDuplicationFilter` does this, and `EventStoreNotifyPollingBootstrap` registers it), and `NotifyEpochSource` subscribes synchronously, so the epoch advances on the listener's poll thread before the bus hands the notification on. What changes for you: an application subscriber that listens for `EventStreamTableChangeNotification` on the bus now receives one per table per listener poll instead of one per appended transaction. Other tables' notifications, the durable queues' included, are published as before. The collapsing needs duplicate filtering, which is on by default (`essentials.multi-table-change-listener.filter-duplicate-notifications`); with it off, a WARN says so at start-up. Without Spring, register the tables through `EventStreamTableNotificationDuplicationFilter.registerWith(listener)` and pass its `listenTo` to `enableNotifyTriggers` (see its Javadoc). A bus already kept full by other traffic can still hold up the listener's next poll; the epoch for the poll in progress has advanced by then. How to observe: with an asynchronous subscriber on the bus that blocks, before the fix `NotifyEpochSource.currentEpoch(table)` stopped advancing once about 1 300 notifications were waiting; after, it advances on every listener poll that received a notification for the table. Pinned by `NotifyPollingWakeUpWithSlowBusSubscriberTest`. | `0d102d5ed` |
| Inbox / Outbox (foundation) | With `MessageConsumptionMode.SingleGlobalConsumer`, an Inbox or Outbox kept a reference to its cancelled durable queue consumer after its fenced lock was released, so `isConsumingMessages()` still returned true afterwards, and a later `lockReleased` (for example one overlapping a shutdown) cancelled the stale consumer again instead of logging the WARN `FencedLock '…' for Inbox '…' was RELEASED - didn't find an Exclusive DurableQueueConsumer!` (`… for Outbox …` likewise). The reference is now cleared when the lock is released. How to observe: after `lockReleased`, `isConsumingMessages()` returned true; it now returns false. Pinned by `SingleGlobalConsumerLockReleasedTest`. | `235422b7d` |
| Foundation (`PostgresqlNotificationDrain`) | `PostgresqlNotificationDrain.next(timeoutMillis)` with a timeout of 0 blocked until a notification arrived in its pinned-peek mode (pgjdbc reads 0 as "no timeout"), while its query-poll mode returned after a single poll. It now throws `IllegalArgumentException` for a timeout that is not positive. The class is internal infrastructure, used by the shard-owned queue's `ShardWakeupListener`; its javadoc now says it is not consumer API and carries no compatibility guarantee, so applications should not depend on it. How to observe: `next(0)` on an idle channel did not return; it now throws. Pinned by `PostgresqlNotificationDrainTest`. | `235422b7d`, `aedc702ac` (javadoc) |
| Shard-owned queues (`postgresql-queue-shard-owned`) | A message dead-lettered by a takeover because its attempts were used up keeps its last recorded error (above), but the `QueueObserver.deadLettered` call for it was given a cause with the generic `EXHAUSTED_BY_TAKEOVERS` text, so metrics and tracing named a different error than the dead-letter table. The observer's cause now carries the error the dead letter was stored with: the row's own last error, or the generic text when none was recorded. How to observe: an observer's `deadLettered` cause message read the `EXHAUSTED_BY_TAKEOVERS` text; it now equals the dead letter's `last_error`. Pinned by `ShardOwnedTakeoverExhaustionRetryIT`. | `235422b7d` |
| Shard-owned queues (`postgresql-queue-shard-owned`) | `ShardWakeupListener` returned its connection to the pool still listening on `shard_queue_wakeup` (when it stopped, or after a failure on a connection still usable). The next borrower of that pooled connection never reads notifications, so PostgreSQL queued every wake-up notification for it, filling the server's notification queue over time (a WARN at half full; `NOTIFY` is refused when full). The listener now runs `UNLISTEN shard_queue_wakeup` before the connection goes back to the pool. How to observe: `SELECT pg_listening_channels()` on the connection the listener used returned `shard_queue_wakeup` after the listener stopped; it now returns no rows. Pinned by `ShardWakeupListenerUnlistenIT`. | `c008d6c1d` |
| Exclusive subscriptions (`postgresql-event-store`) | `EventStoreSubscription.resetFrom` on an exclusive subscription (`ExclusiveAsynchronousSubscription`, `ExclusiveBatchedAsynchronousSubscription`) reset the event processor - for a view processor, purging the view - even when the new resume point could not be stored: refused because another instance had saved under a newer fence token (it had taken the lock over), or failed with an error. The view was then rebuilt from a point no instance would resume from. Such a reset is now logged at WARN and skipped: neither the processor nor the event handler's `onResetFrom` is called, the subscription goes on from the resume point it had, so request the reset again if it is still wanted. How to observe: a `resetFrom` whose save was refused purged the view and called `onResetFrom`; it now logs the WARN `Did not reset the resume point to fromAndIncluding …: the reset was not saved - it failed, or a newer fenced lock holder has written the resume point. Nothing was reset; …` and leaves the view as it was. Pinned by `EventStoreSubscriptionManager_2_node_exclusive_resetFrom_IT`. | `c008d6c1d` |
| Exclusive subscriptions (`postgresql-event-store`, `postgresql-distributed-fenced-lock`) | The fence token stored with an exclusive subscription's resume point (`durable_subscriptions.fence_token`, new in this release) outlived a deleted fenced-lock row. Deleting the row (`DBFencedLockManager.deleteAllLocksInDB()`, a `DELETE` on the lock table) or switching the lock manager or its table restarts the lock's tokens at the initial value, so the stored, higher token refused every resume point save of every later lock holder: the resume point stopped moving for good and each restart redelivered everything since. Now, each time an exclusive subscription acquires its lock, `PostgresqlDurableSubscriptionRepository` overwrites a stored token that is higher than the lock's with the lock's token, in one statement that first verifies the `PostgresqlFencedLockManager`'s lock row has exactly that token and is held by this lock manager instance, so a stale holder whose lock was taken over can never take the row back. Once per lock acquisition, never per save or event. The lock table must be in the same database as the durable subscriptions table. With a lock manager other than `PostgresqlFencedLockManager` nothing is overwritten; when the stored token is higher than the lock's, a WARN names both tokens and tells you to stop the subscription on every node and clear the stored token with `UPDATE durable_subscriptions SET fence_token = NULL WHERE subscriber_id = '…' AND aggregate_type = '…'`. If the check itself fails, it is logged at WARN with the same statement and never thrown; the subscription then runs as it would without the check. Additive API: `DurableSubscriptionRepository.overwriteHigherStoredFenceToken` (a `default` that does nothing) and `PostgresqlFencedLockManager.getFencedLocksTableName()`. How to observe: after `deleteAllLocksInDB()` the resume point stopped being saved; it is now saved again, with a WARN when the stored token is overwritten. Pinned by `EventStoreSubscriptionManager_2_node_exclusive_resetFrom_IT#after_the_lock_row_is_deleted_the_next_lock_holder_saves_its_resume_point` and `PostgresqlDurableSubscriptionRepositoryIT` (`test_a_stale_lock_holder_does_not_overwrite_the_stored_fence_token` and two more). | `da8a21666` |
| Asynchronous subscriptions (`postgresql-event-store`) | An event whose handling hit an I/O failure (database unreachable) could be skipped for good. `PersistedEventSubscriber` - the subscriber behind every non-batched asynchronous subscription, exclusive or not, and so behind `EventProcessor` and `ViewEventProcessor` with the default batch size of 1 - retried the event after a backoff on a timer and let the delivery thread go meanwhile, so the events already requested (up to the polling batch size) were handled before it, out of order, and each moved the resume point past the event still being retried. A resume point saved in that window (the manager's periodic save, a fenced-lock release) made whoever resumed from it skip the event: after a crash, or, for an exclusive subscription, on the node that took the fenced lock over when the database came back. Present in earlier releases too (0.50.0 already had it, as do 0.60.0 and 0.61.0). Fix: the delivery thread now waits until the event's handling has ended - handled, given up on by the `SubscriptionErrorPolicy`, or abandoned by a stop - before the next event is handed on, so events are handled in order and the resume point never passes an event still owed. Only the failure path changes: an event handled on the first attempt does not wait. The batched subscriber (`BatchedPersistedEventSubscriber`, used for `EventProcessor.getForwardBatchSize()` / `ViewEventProcessor.getDirectHandlingBatchSize()` above 1, and by `PartitionedEventProcessor` / `PartitionedViewEventProcessor`) had the same flaw per batch: while one batch waited for its I/O retry, the batches already collected were handled and moved the resume point past it. It now starts a batch only once the handling of the batch before it has ended, retries included; no thread waits for that - the end of one batch starts the next. A stop during the backoff ends the retry at its next attempt, and the batches still waiting are left to the restarted subscription. When the subscription's event stream completes, the batched subscriber's handler thread is now shut down only once every batch still waiting has been handled (it was shut down right after the last batch was scheduled, which was enough while every batch was scheduled at once). How to observe: during a database outage events were handled out of order, and after a fenced-lock hand-over one event (or one batch) could be missing for good (`EventStoreSubscriptionManager_2_node_exclusivelySubscribeToAggregateEventsAsynchronously_IT`: 211 of 212 events delivered); now the events and batches after a failed one wait for it. Pinned by `PersistedEventSubscriberResumePointTest#an_event_waiting_for_its_io_retry_is_not_overtaken_by_the_events_after_it`, `#batched_a_batch_waiting_for_its_io_retry_is_not_overtaken_by_the_batches_after_it`, `#batched_stop_at_a_batch_that_failed_after_an_io_retry_holds_the_resume_point_at_it` and `#batched_stopping_the_subscriber_during_an_io_retry_backoff_handles_none_of_the_batches_after_it`. | `3fcbc0f0c`, `5048f314b` |
| Durable queues (`postgresql-queue`, `springdata-mongo-queue`) | A handler that ran longer than `messageHandlingTimeout` (`essentials.durable-queues.message-handling-timeout`, 30 s by default) on a live instance had its message taken back as stuck and delivered a second time while the first handler still ran - for an `OrderedMessage`, the same key in two handlers at once, across instances. Cause: a claim was recovered purely by age and nothing refreshed its `delivery_ts` while the handler ran. Now a `PostgresqlDurableQueues` instance can keep a claim heartbeat - **opt-in, off by default**, so nothing changes until it is enabled: every third of the timeout it refreshes, in one batched `UPDATE`, `delivery_ts` of the messages it is handling that have been in flight that long (fast handlers cause no write), fenced on the value it last wrote so it never extends a claim another instance has taken. It is enabled by giving `PostgresqlDurableQueuesBuilder.setMaxClaimRefreshDuration(Duration)` (new) a positive duration - how long a handler is kept alive at most, for example 10 x the timeout (`DEFAULT_MAX_CLAIM_REFRESH_TIMEOUT_MULTIPLIER`), 5 minutes with the default timeout; `null` (the default) or `Duration.ZERO` leaves it off; past it the claim is no longer refreshed, `ClaimHeartbeat` logs a WARN naming the message, and a hung handler's message is still recovered. A message claimed by an instance that dies is recovered after the timeout as before (`maxUnservedAfterInstanceLoss()` is unchanged). On PostgreSQL the heartbeat takes one connection from the `UnitOfWorkFactory`'s pool when the queues start and holds it (autocommit) until they stop, so its refresh never waits for a pool connection behind the very handlers it protects - a refresh through the shared pool starved when the slow handlers held every connection, and the messages were delivered twice anyway (`PostgresqlDurableQueuesClaimHeartbeatPoolExhaustionIT`). A failed refresh gives the connection back and the next heartbeat takes a new one. Size the pool for the running handlers (each holds a connection while it runs) + the `MultiTableChangeListener`'s connection + the heartbeat's. How to observe, with the heartbeat enabled: with a 1 s timeout and a handler that blocks 3 s, before the fix the handler is called a second time for the same message about 1-2 s in (`redeliveryAttempts` 1), the stuck-message reset logs `Took back 1 message(s) ...` and the first handler's acknowledgement fails with `Couldn't Acknowledge with id ...`; after it, the handler runs once. With the heartbeat enabled, `PostgresqlDurableQueues.messageHandlingTimeout()` returns the larger of the timeout and the max claim refresh duration (e.g. 300 s instead of 30 s), so the consumers' `HandlerTimeoutOverrun` WARN fires only when a second delivery has become possible. With it off it returns the timeout, as before. A workaround that raised the timeout far above the slowest handler can be reverted once the heartbeat is enabled: a lower timeout then only shortens recovery after an instance loss. `MongoDurableQueues` had the same bug (its `deliveryTimestamp` was only set on claim) and gets the same opt-in heartbeat, with the same option, default (off) and `messageHandlingTimeout()` result (no dedicated connection: the MongoDB driver's pool is not held by the handlers): `MongoDurableQueues.builder().setMaxClaimRefreshDuration(Duration)` (new); in Spring Boot both starters bind it from `essentials.durable-queues.max-claim-refresh-duration` (new; unset or `0` = off, a positive duration such as `5m` enables it). On MongoDB the refresh is one unordered bulk write of `updateOne`s, each fenced on `isBeingDelivered` and the exact `deliveryTimestamp` the instance last wrote. On MongoDB before the fix, with a 1 s timeout and a 3 s handler, the same message was handed to a second handler about 1 s in (`redeliveryAttempts` 1), and an ordered key ran on two instances at once (`MongoDurableQueuesSlowHandlerIT`). A refresh that fails (a database blip) is logged at WARN once per run of failures - `The claim heartbeat '...' could not refresh the claims of the messages being handled ...`, saying that a running handler's message may be taken back and delivered again after the message-handling timeout - and at DEBUG until a refresh succeeds. The heartbeat leaves a claim unwritten for at most about two thirds of the timeout plus a refresh; the rest must absorb a failed refresh, scheduling delay and clock skew between instances, so keep the instances' clocks synchronised well within a third of the timeout. `DurableQueues.messageHandlingTimeout()`'s javadoc no longer claims it is shorter than `maxUnservedAfterInstanceLoss()`. The heartbeat logic moved to foundation (`ClaimHeartbeat`, implementation support shared by both queues). | `ed4b182af`, `36f480078`, `38396c863` |
| Shard-owned queue, both lanes (`postgresql-queue-shard-owned`) | A message whose handler failed could be delivered again at once by the same owner: a second time without waiting out its redelivery backoff (unordered lane), or - when the failure dead-lettered it - once more after it had been dead-lettered (both lanes); and on the ordered lane a retry that succeeded could be delivered once more after it. Cause: the owner's head sweep (also its cursor read and its hole chase) could read the row before the handler's failure write committed, and hand it to the handler again once the handler had returned; the in-memory retry and the row's `visible_at` come due at the same moment, so a pump pass that dispatched the retry and then swept from the head hit it. Rare and timing-dependent; it surfaced as an intermittent `ShardOwnedTakeoverAttemptsIT` failure with 4 deliveries where 3 attempts were allowed. Fix: the owner remembers when each failure was recorded and does not deliver a row from a read that started before then; the retry stays in memory and the policy's backoff applies. How to observe: before, a handler that always throws under a `RedeliveryPolicy` with `maxAttempts` N was occasionally called N+1 times, the extra call after the dead letter, and the owner then logged `seq … exhausted its attempts but was no longer in the table, so it was not dead-lettered`; after, it is called N times. Ordered lane: the owner forgot a dead-lettered message while a read started before the move could still return its row, and took that row for the dead letter resurrected; and it forgot a retried message when the retry was dispatched, so a read while the retry's handler ran (a head sweep, routine for an ordered retry) queued it again behind its own delivery - delivered a second time when the handler succeeded, or after its dead letter. Fix: a dead-lettered message is forgotten only once a full pump pass has gone by, and a retried message stays known until acknowledged or moved. How to observe (ordered): before, a handler that succeeds on a retry was occasionally called once more for the same message (same `MessageId`), and an exhausted message produced the same WARN as above; after, neither. Pinned by `ShardOwnedFailureRecordedDuringReadIT` and `ShardOwnedOrderedFailureRecordedDuringReadIT`. Nothing to do. | `fa3e09c8a` |
| Event bus (`reactive`), Spring Boot event-store starter, classic durable queues | Two threads that published to the same `LocalEventBus` at the same moment, while the bus had an asynchronous subscriber, made one of them stop for 100 ms or more. Reactor's sink refuses an emit that overlaps another one with `FAIL_NON_SERIALIZED`, and `LocalEventBus` handled that like a full buffer: it parked the publishing thread for 100 ms, then 200 ms, 400 ms and so on (capped at 1 s), retrying without limit, until its emit got through alone. Every Spring application on the event-store starter that uses classic `PostgresqlDurableQueues` was hit: the queues' table-notification subscriber is asynchronous on the shared `EventStoreEventBus`, and the unit of work publishes its `PersistedEvents` to that bus before and after every commit, so HTTP request threads and queue workers that committed at the same time paid the park. What you notice: a steady extra 100-300 ms on the slowest requests and on queue throughput under concurrent load. Measured in the trading demo: market-buy request p99 302 ms → 19 ms, placed-to-booked p50 2 041 ms → 368 ms. Fix: emits into the sink are now serialized by a lock, so a publisher waits only for the other thread's emit (microseconds) and never parks for it; should a non-serialized emit still occur, it is retried at once instead of after a park. The backoff for a genuinely full buffer (`FAIL_OVERFLOW`, `overflowMaxRetries`) is unchanged and parks outside the lock. No configuration and no code change is needed. How to observe: before the fix, thread dumps of busy request or queue-worker threads showed `LocalEventBus.retryEmitWithBackoff` in `LockSupport.parkNanos`, and the slowest of 8 threads × 500 concurrent `publish` calls took over 1 s; after, that method is gone and the slowest call stays under 50 ms. Pinned by `LocalEventBusConcurrentPublishTest`. | `a0c58c7e5` |

---

## 4. The `essentials` Claude Code plugin

0.61.0 shipped plugin `0.61.0`. This release ships plugin **`0.61.1`**, which targets Essentials 0.61.1 and pins
`essentials.version` to it in every project `/essentials:init` generates and every move `/essentials:upgrade` plans.
The plugin-only releases since 0.61.0, which documented this release's changes ahead of it, are listed below, newest
first; the full entries are in [`essentials-plugin/CHANGELOG.md`](../../essentials-plugin/CHANGELOG.md).

- **0.61.0-7** — the event-store reference covers notify-polling's opt-in interruptible wake-up
  (`notify-polling.interruptible-wait`, the listener-interval latency floor, the `EventStorePollingOptimizer` default
  methods `eventStorePollingStarting()` / `awaitNextPoll(long)`), the non-Spring wiring through
  `EventStreamTableNotificationDuplicationFilter.registerWith(listener)`, and that a re-established LISTEN connection
  wakes every waiting subscription.
- **0.61.0-6** — the durable-queues and Spring Boot starter references document the ordered-claim skip and
  `essentials.durable-queues.ordered-claim-skip-recheck-interval` (§1.1).
- **0.61.0-5** — the durable-queue references document the opt-in claim heartbeat (`max-claim-refresh-duration`), the
  opt-in after-commit change notification (`change-notification=after-commit`), and the bounded `purgeQueue` and
  stuck-message reset.

- **0.61.0-3** — references follow this release's later documentation and fixes: a lost fenced lock can be won
  straight back; forward `isAwaitedAsGap` and `transientGapsReadFrom()` both or neither; the Leadership Election
  example checks the lock manager is started; `PostgresqlNotificationDrain`; a lower HikariCP `minimumIdle` for
  queue-only services; set the driver's socket timeout so a stalled connection cannot hold a poll; a shard-owned live message's
  `lastError` and the takeover dead-letter keeping it.
- **0.61.0-2** — references follow this release's documentation fixes: no "from 0.61" promises for the
  redelivery-policy and shard-owned builder checks; the MongoDB queue handler does not run in a `UnitOfWork`;
  `GenericType.resolveTypeArgument`; the fenced-lock async-acquiring notes and `LockCallback` threading contract; which
  shard-owned sweep counter to alert on.
- **0.61.0-1** — the event-store reference says CDC with `wal2json` on PostgreSQL 17.12 / 18 needs `wal2json` in
  `output_plugin_libraries`, and how to add it.

---

## 5. Examples

Not published; listed because they are the reference for how to use the framework.

- `essentials-trading-demo`: its compose files use the repository's PostgreSQL image under its new tag
  `essentials-postgres:17.5-2` (see §7).

---

## 6. Documentation

- Fenced locks (`LLM/LLM-foundation.md`, `components/foundation/README.md`): a lost lock can be won straight back. After
  a database outage longer than `lockTimeOut`, the instance that lost a lock (its `LockCallback` got `lockReleased`) can
  win it again through its still-running `acquireLockAsync`, under the next fence token. The docs implied the other
  instance always takes over. Behaviour is unchanged; a callback that treats `lockReleased` as "another instance holds
  the lock now" should not, and must handle `lockAcquired` again after `lockReleased` (NW-5).
- Event store decorators (`AwaitedGapInspector` javadoc, `LLM/LLM-postgresql-event-store.md`): forward
  `isAwaitedAsGap` and `transientGapsReadFrom()` both or neither. `transientGapsReadFrom()` may return a gap handler
  only if `isAwaitedAsGap` reads that handler's transient gaps on every call; otherwise a `CdcEventStore` over the
  decorator skips them, and `awaitProcessed` can report an event the subscriber still awaits as a gap as processed.
  Only matters for an `EventStore` you wrote that decorates one of Essentials'; when in doubt, return empty (RW-7).
- Leadership Election example (`LLM/LLM-foundation.md`): `start()` now checks `lockManager.isStarted()`, logs a WARN and
  stays not running when the lock manager is not started (for example `start-life-cycles=false` without a manual start,
  or `emit` mode); before, it reported itself running while no leader was ever elected. The text also says that the
  example's `stop()` release is not bounded by `essentials.life-cycles.shutdown-timeout` (against an unreachable database
  it waits out the connection-pool timeout) and how to bound it with `stop(Runnable)`. An application that copied the
  example should make the same two changes. `DefaultLifecycleManagerTest` now pins the start/stop order the example
  relies on: `DefaultLifecycleManager`'s phase stays below `SmartLifecycle.DEFAULT_PHASE` (RW-19).
- Fenced locks (`components/foundation/README.md`): the README's account of an `acquireLockAsync` that replaces a
  registration kept by `stop()` now matches `LLM/LLM-foundation.md`: the release also takes the lock from any other
  caller in the same JVM holding it, a failing release is logged and the new callback registered anyway, and the resumes
  after an ended lock confirmation are logged at INFO (RW-20).
- Durable queues (`LLM/LLM-postgresql-queue.md`, `components/postgresql-queue/README.md`): services that only consume
  queues can lower HikariCP's `minimumIdle` (`spring.datasource.hikari.minimum-idle`), which defaults to the pool size
  and so keeps every connection open while the queues are idle; the docs give the trade-off and why to keep it at least
  one above the starter's LISTEN connection. No default changes (E3).
- Durable queues (`LLM/LLM-postgresql-queue.md`, `LLM/LLM-springdata-mongo-queue.md`): queue statements run with no
  timeout of their own, so a fetch on a stalled connection waits as long as the driver does - forever by default in
  both pgjdbc and the MongoDB driver. The docs now say to set the driver's socket timeout (`socketTimeout`,
  `socketTimeoutMS`); a per-consumer fetch timeout is planned for a minor release (RW-6).

---

## 7. Build and tooling

- CI: the `verify` and `unit` jobs restore the local Maven repository by key prefix and save it even after a failed
  run, instead of `setup-java`'s all-or-nothing cache that was saved only on success, and Maven retries a 429
  from Central 6 times 10 s apart. Runs failed with `status code: 429, reason phrase: Too Many Requests` resolving
  dependencies when the poms had changed or the previous run had failed.
- Test and javadoc only: `EssentialsRunReport` documents its lock order (the registry of registered reports first, then a
  report's own lock, never the other way round), and `EssentialsRunReportTest` pins it by registering and closing a
  second report in a loop while another thread renders the registered one (RW-8).
- Test only: two fenced-lock races no test reached are now covered - an `acquireLockAsync` replacing a resumed acquiring
  while another node holds the lock (`DBFencedLockManagerIT`, PostgreSQL and MongoDB), and a cancel landing after the
  tick recorded the lock, where both release it; the confirmation thread's name infix is a shared constant (RW-18).
- Test only: the event store's start-up schema re-apply takes no lock on any event stream table, causation index and
  notify triggers included, so a starting instance cannot deadlock with a unit of work appending to several aggregate
  types in either order. `EventStoreSchemaReapplyConcurrencyIT` now asserts the re-apply never waits for such an append;
  the existing test only checked both sides succeed, which still passed when PostgreSQL broke a real deadlock and the
  applier retried (NW-3, ruled out).
- Test and javadoc only: the opt-in batched fetch (`PostgresqlDurableQueuesBuilder.setUseBatchedFetch`) was documented
  as "work in progress - doesn't handle competing consumers yet". It does: `BatchedFetchStrategyIT` now runs the
  batched claim from four threads on two instances against one table at once and finds no message claimed twice
  (removing the statement's `FOR UPDATE SKIP LOCKED` makes it fail). The javadoc now says what the strategy does.
- Test only: `PostgresqlFencedLockSpreadingIT.a_lock_whose_preferred_owner_never_takes_it_...` waited a fixed 13
  rebalance intervals for rebalancing to finish, though 15 of its 30 locks prefer the other member and at most one is
  released per interval; it failed on CI with "not fulfilled within 5 seconds". It now waits for the releases to stop
  and then asserts none happens over 13 intervals.
- Internal only: a shard-owned row-lease pull session's `fail` without an error (`ShardOwnedStorage.failSessionRow`)
  now leaves `last_error` out of its statement instead of writing `COALESCE(NULL, last_error)`; the stored error is
  unchanged either way (`235422b7d`).
- Test only: `SubscriptionResetOnPoisonNotifierIT` no longer polls for a resume point the replay re-advances within
  75 ms; it reads the stored reset when the subscription reports it (CI failure on `f86018aaf`).
- The repository's PostgreSQL test image (`docker/postgresql`, now `essentials-postgres:17.5-2`) runs the server its tag
  names: it shipped the builder's whole PostgreSQL tree, so the 17.5 image ran 17.12, and all CDC integration tests failed
  because 17.12 refuses `wal2json` as an output plugin. Its extensions are now compiled against exactly the base image's
  server version, pg_cron is 1.6.8 (1.6.4 does not compile on 18), its initdb script creates pg_cron only when the server
  preloads it, and the CDC tests use this image instead of a second one of their own; their setup adds `wal2json` to
  `output_plugin_libraries` where the server has that setting. Any base works:
  `-Dessentials.postgres.base-image=postgres:18-bookworm`.
