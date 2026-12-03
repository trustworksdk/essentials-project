# Essentials — Next Release (unreleased)

_Working draft. Collects every change since the last release tag, **`0.61.0`**, that a user of the framework,
the `essentials` plugin or the examples would notice. The version number is decided at release time; this file
then becomes `docs/releases/RELEASE-NOTES-<version>.md` (same structure as
[`RELEASE-NOTES-0.61.0.md`](RELEASE-NOTES-0.61.0.md)) and is reset to an empty skeleton._

_Add an entry in the same commit as the change. Cite the commit or PR. Write it for the person upgrading: what
changes for them, and what they must do, if anything. Purely internal refactors, test-only changes and CI
plumbing that no user sees go in §7 at most, as one line._

_A bug-fix entry also says how to observe the fix: the call, and what it returns, throws or logs before the fix
and after it. A project that worked around the bug can then check whether its workaround is still needed and
remove it, instead of keeping it because nobody can tell._

**So far:** nothing yet.

- Shard-owned engine and adapter: enqueues no longer serialise their commits on `NOTIFY`; pumps visit only the owners
  that need them and take one horizon probe per pass; idle pumps can give their connections back; a cheaper message
  format; a queue depth read costs 3 statements instead of 69 (§2.13); a head sweep is one statement, not two (§2.14).
- Event store: concurrent gap give-ups no longer deadlock; a give-up costs what it gives up rather than every gap
  outstanding; CDC hands out event JSON as stored; an out-of-order commit no longer costs every CDC subscriber a
  commit of its own (§2.12).
- Aggregates: an update no longer re-queries the newest snapshot, policies on declared aggregates apply to
  repositories built at startup (§1.1.2), and the default snapshot interval is 1000 events (§1.1.3).
- Handler dispatch (`shared`): every aggregate event applied and every handler call no longer builds log messages that
  trace logging is off for.
- Event processors: `PartitionedEventProcessor` runs its handlers on every instance on the shard-owned engine (§2.7),
  `PartitionedViewEventProcessor` does the same for views (§2.10), and both reset only while stopped on every instance;
  an `EventProcessor` overridden to competing consumers on a per-node queue is warned about at start (§2.8); an opt-in
  `FailoverRedeliveryPolicy` retries for long enough to outlast a failover (§2.18).
- Durable queues (`postgresql-queue`, `springdata-mongo-queue`): a handler slower than `message-handling-timeout` is no
  longer delivered a second time beside itself once the new opt-in claim heartbeat is enabled (`max-claim-refresh-duration`, §3). Opt-in:
  enqueues no longer serialise their commits on `NOTIFY` with `essentials.durable-queues.change-notification=after-commit`
  (§2.20). The stuck-message reset and `purgeQueue` outside a transaction run in bounded chunks (§2.21).
- Command handlers: an `AnnotatedCommandHandler` failure is logged at DEBUG, not ERROR - the sender reports it (§1.1.4).
- CDC: the inbox deletes a row once it is dispatched by default, instead of keeping it until the TTL job (§1.1.5).
- Spring Boot starters: the tracing and queue metrics interceptors are registered when the Micrometer beans are
  present, not only with `management.tracing.enabled=true`, which Spring Boot 4 no longer reads (§1.1.6).
- Fenced locks: opt-in spreading of async-acquired locks, and so of exclusive processors, over the instances (§2.9).
- Interceptors: every interceptor family can replace what it passes on - queue, message-handler, command-bus and
  event-store interceptors share one contract (§2.19); handlers now receive replacements and `PatternMatchingMessageHandler`
  honours `@InterceptorOrder` (§1.1.7).

There are no API removals. One schema change removes a redundant index on the event store's gap table (§1); another
adds a `fence_token` column to the durable subscriptions table, which ends exclusive subscriptions' resume points
freezing after a lock hand-over (§1, §3). The
shard-owned adapter writes a new message format, and **0.60.x and this release must not run side by side against the
same shard-owned queues** (§1).

---

## Table of contents

1. [Breaking — what you MUST apply](#1-breaking--what-you-must-apply)
   - [1.1 ⚠️ Silent behaviour changes](#11-️-silent-behaviour-changes)
2. [New features](#2-new-features)
   - [2.1 Shard-owned: idle pumps can give their connections back (`postgresql-queue-shard-owned`, Spring Boot starter)](#21-shard-owned-idle-pumps-can-give-their-connections-back-postgresql-queue-shard-owned-spring-boot-starter)
   - [2.2 Shard-owned: enqueues no longer serialise their commits on `NOTIFY` (`postgresql-queue-shard-owned`, adapter)](#22-shard-owned-enqueues-no-longer-serialise-their-commits-on-notify-postgresql-queue-shard-owned-adapter)
   - [2.3 Shard-owned: a pump visits only the owners that signalled, came due or are new (`postgresql-queue-shard-owned`)](#23-shard-owned-a-pump-visits-only-the-owners-that-signalled-came-due-or-are-new-postgresql-queue-shard-owned)
   - [2.4 Shard-owned: one horizon probe per pump pass (`postgresql-queue-shard-owned`)](#24-shard-owned-one-horizon-probe-per-pump-pass-postgresql-queue-shard-owned)
   - [2.5 An aggregate update no longer re-queries the newest snapshot (`eventsourced-aggregates`)](#25-an-aggregate-update-no-longer-re-queries-the-newest-snapshot-eventsourced-aggregates)
   - [2.6 Handler dispatch no longer builds log messages nobody reads (`shared`)](#26-handler-dispatch-no-longer-builds-log-messages-nobody-reads-shared)
   - [2.7 `PartitionedEventProcessor`: an event processor whose handlers run on every instance (`postgresql-event-store`, foundation, shard-owned adapter)](#27-partitionedeventprocessor-an-event-processor-whose-handlers-run-on-every-instance-postgresql-event-store-foundation-shard-owned-adapter)
   - [2.8 A handler that outlasts `message-handling-timeout` is logged (foundation, `postgresql-queue`)](#28-a-handler-that-outlasts-message-handling-timeout-is-logged-foundation-postgresql-queue)
   - [2.9 Fenced locks can be spread over the instances, opt-in (foundation, PostgreSQL/MongoDB lock managers, Spring Boot starters)](#29-fenced-locks-can-be-spread-over-the-instances-opt-in-foundation-postgresqlmongodb-lock-managers-spring-boot-starters)
   - [2.10 `PartitionedViewEventProcessor`: a view projector whose handlers run on every instance (`postgresql-event-store`, foundation, shard-owned engine and adapter)](#210-partitionedvieweventprocessor-a-view-projector-whose-handlers-run-on-every-instance-postgresql-event-store-foundation-shard-owned-engine-and-adapter)
   - [2.11 `InvokeMessageHandlerMethod` exposes the message being handled (foundation)](#211-invokemessagehandlermethod-exposes-the-message-being-handled-foundation)
   - [2.12 CDC: an out-of-order commit no longer costs each subscriber a commit of its own (`postgresql-event-store`)](#212-cdc-an-out-of-order-commit-no-longer-costs-each-subscriber-a-commit-of-its-own-postgresql-event-store)
   - [2.13 Shard-owned: a queue depth read is 3 statements, not 69 (`postgresql-queue-shard-owned`)](#213-shard-owned-a-queue-depth-read-is-3-statements-not-69-postgresql-queue-shard-owned)
   - [2.14 Shard-owned: a head sweep and its next-visible time are one statement (`postgresql-queue-shard-owned`)](#214-shard-owned-a-head-sweep-and-its-next-visible-time-are-one-statement-postgresql-queue-shard-owned)
   - [2.15 Closing books can roll at a business day's close, not at midnight (`eventsourced-aggregates`, Spring Boot starter, admin API)](#215-closing-books-can-roll-at-a-business-days-close-not-at-midnight-eventsourced-aggregates-spring-boot-starter-admin-api)
   - [2.16 Scheduled closing books can roll an aggregate the way the application does on access (`eventsourced-aggregates`)](#216-scheduled-closing-books-can-roll-an-aggregate-the-way-the-application-does-on-access-eventsourced-aggregates)
   - [2.17 Guarded closing-books rollovers refuse an aggregate from a generation that has since rolled (`eventsourced-aggregates`)](#217-guarded-closing-books-rollovers-refuse-an-aggregate-from-a-generation-that-has-since-rolled-eventsourced-aggregates)
   - [2.18 `FailoverRedeliveryPolicy`: an event processor retry budget that outlasts a failover, opt-in (`postgresql-event-store`)](#218-failoverredeliverypolicy-an-event-processor-retry-budget-that-outlasts-a-failover-opt-in-postgresql-event-store)
   - [2.19 Interceptors can replace what they pass on, in every interceptor family (foundation, `reactive`, `postgresql-event-store`, `shared`)](#219-interceptors-can-replace-what-they-pass-on-in-every-interceptor-family-foundation-reactive-postgresql-event-store-shared)
   - [2.20 Durable queues: enqueues can stop serialising their commits on `NOTIFY`, opt-in (`postgresql-queue`, Spring Boot starter)](#220-durable-queues-enqueues-can-stop-serialising-their-commits-on-notify-opt-in-postgresql-queue-spring-boot-starter)
   - [2.21 Durable queues: the stuck-message reset and `purgeQueue` work in bounded chunks (`postgresql-queue`)](#221-durable-queues-the-stuck-message-reset-and-purgequeue-work-in-bounded-chunks-postgresql-queue)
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

**If the fenced-lock tokens restart, clear the stored tokens.** Lock tokens only ever grow while the fenced-locks table
(default `fenced_locks`) keeps its rows. If that table is dropped and recreated, truncated, restored from an older backup,
or the lock manager is pointed at a different table, new lock holders get tokens lower than those stored in
`durable_subscriptions.fence_token`, and every save of an exclusive subscription is refused (one WARN per subscription:
`Did not save resumeFromAndIncluding … was written by a newer fenced lock holder (stored fence token is newer than …)`;
the stored resume point stops moving). Recovery: with the exclusive subscriptions stopped, or at least before their next
save, run `UPDATE durable_subscriptions SET fence_token = NULL` (all rows, or `WHERE subscriber_id = …` for one); the
next save of each lock holder then stores its own token.

### 1.1 ⚠️ Silent behaviour changes

None so far.

---

## 2. New features

None so far.

### 2.1 Shard-owned: idle pumps can give their connections back (`postgresql-queue-shard-owned`, Spring Boot starter)

None so far.

### 2.2 Shard-owned: enqueues no longer serialise their commits on `NOTIFY` (`postgresql-queue-shard-owned`, adapter)

None so far.

### 2.3 Shard-owned: a pump visits only the owners that signalled, came due or are new (`postgresql-queue-shard-owned`)

None so far.

### 2.4 Shard-owned: one horizon probe per pump pass (`postgresql-queue-shard-owned`)

None so far.

### 2.5 An aggregate update no longer re-queries the newest snapshot (`eventsourced-aggregates`)

None so far.

### 2.6 Handler dispatch no longer builds log messages nobody reads (`shared`)

None so far.

### 2.7 `PartitionedEventProcessor`: an event processor whose handlers run on every instance (`postgresql-event-store`, foundation, shard-owned adapter)

None so far.

### 2.8 A handler that outlasts `message-handling-timeout` is logged (foundation, `postgresql-queue`)

None so far.

### 2.9 Fenced locks can be spread over the instances, opt-in (foundation, PostgreSQL/MongoDB lock managers, Spring Boot starters)

None so far.

### 2.10 `PartitionedViewEventProcessor`: a view projector whose handlers run on every instance (`postgresql-event-store`, foundation, shard-owned engine and adapter)

None so far.

### 2.11 `InvokeMessageHandlerMethod` exposes the message being handled (foundation)

None so far.

### 2.12 CDC: an out-of-order commit no longer costs each subscriber a commit of its own (`postgresql-event-store`)

None so far.

### 2.13 Shard-owned: a queue depth read is 3 statements, not 69 (`postgresql-queue-shard-owned`)

None so far.

### 2.14 Shard-owned: a head sweep and its next-visible time are one statement (`postgresql-queue-shard-owned`)

None so far.

### 2.15 Closing books can roll at a business day's close, not at midnight (`eventsourced-aggregates`, Spring Boot starter, admin API)

None so far.

### 2.16 Scheduled closing books can roll an aggregate the way the application does on access (`eventsourced-aggregates`)

None so far.

### 2.17 Guarded closing-books rollovers refuse an aggregate from a generation that has since rolled (`eventsourced-aggregates`)

None so far.

### 2.18 `FailoverRedeliveryPolicy`: an event processor retry budget that outlasts a failover, opt-in (`postgresql-event-store`)

None so far.

### 2.19 Interceptors can replace what they pass on, in every interceptor family (foundation, `reactive`, `postgresql-event-store`, `shared`)

None so far.

### 2.20 Durable queues: enqueues can stop serialising their commits on `NOTIFY`, opt-in (`postgresql-queue`, Spring Boot starter)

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
queue table ...`. Configure every instance sharing the table with `after-commit`. Uncommitted (`classic_queue_improvements`).

### 2.21 Durable queues: the stuck-message reset and `purgeQueue` work in bounded chunks (`postgresql-queue`)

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
`MongoDurableQueues` and `ShardOwnedDurableQueues` differ. No behaviour change. Uncommitted (`classic_queue_improvements`).

---

## 3. Bug fixes

| Area | Fix | Commit |
|---|---|---|
| CDC (`postgresql-event-store`) | PostgreSQL 17.12 and 18 refuse an output plugin that is not listed in `output_plugin_libraries` (default `pgoutput, test_decoding`), so creating a `wal2json` slot fails with `library "wal2json" may not be used as an output plugin`: under `cdc.mode=require` start-up fails, under `auto` subscribers silently stay on polling. What to do: add `wal2json` to the setting (`postgresql.conf`: `output_plugin_libraries = 'pgoutput, test_decoding, wal2json'`; SQL: `ALTER SYSTEM SET output_plugin_libraries = 'pgoutput', 'test_decoding', 'wal2json'`, each name quoted on its own, then `SELECT pg_reload_conf()`), or use `pgoutput`. How to observe: `Wal2JsonLogicalDecodingPlugin.unusableReason` read only "wal2json plugin not usable"; it now names `output_plugin_libraries` and both ways to add `wal2json`. `pgoutput` is unaffected. | ported from `bbf1d28f0` |
| Exclusive subscriptions (`postgresql-event-store`) | After a lock hand-over during a database outage, an exclusive subscription's stored resume point stopped moving for as long as the new lock holder held the lock, and the next restart or hand-over redelivered every event since the hand-over (no event was skipped). Cause: the previous holder, stopped while it retried an event, held its resume point at that event, which starts a new reposition epoch, and saved it after the new holder had read the row; saves were not checked against the lock, the newer epoch won, and the reposition-epoch guard then refused every save of the new holder. Affects 0.60.0 to 0.61.0, and the same way the batched exclusive subscription and a graceful stop whose final save lands after another instance took the lock. Fix: every resume-point save of an exclusive subscription carries the token of the fenced lock it acquired (`SubscriptionResumePoint.fencedBy` / `getFenceToken`), the table stores the highest token written (new column `fence_token`, schema change `durable-subscriptions-fence-token`, see §1), a save with a newer token wins whatever its reposition epoch, one with the same token is checked against the epoch as before (a reset still wins over that holder's in-flight saves), and one with an older token is refused. Non-exclusive subscriptions and `resetStoredResumePoint` save without a token and behave as before. `EventStoreSubscription.resetFrom` on an exclusive subscription now saves the reset before it lets go of the lock (it saved after the release, so an instance that took the lock over in between could read the old resume point and resume from there - with the token rule its first save would then have overwritten the reset), so the next lock holder resumes from the reset point. Until every instance runs this release, an instance of the previous release still saves without a token (see §1). How to observe: before, the new holder logged once `Did not save resumeFromAndIncluding … the stored resume point was repositioned by another writer (stored reposition epoch is newer than 0)` and `durable_subscriptions.resume_from_and_including_global_eventorder` stayed behind its progress; after, the new holder's saves land and `fence_token` holds its lock's token. A refusal now comes from the previous holder, late, and its WARN also names the fence token. A row frozen by the bug heals at the new holder's first save after the upgrade. Pinned by `PostgresqlDurableSubscriptionRepositoryIT` and `EventStoreSubscriptionManager_2_node_exclusive_resetFrom_IT`. | this commit |
| Durable queues (`postgresql-queue`, `springdata-mongo-queue`) | A handler that ran longer than `messageHandlingTimeout` (`essentials.durable-queues.message-handling-timeout`, 30 s by default) on a live instance had its message taken back as stuck and delivered a second time while the first handler still ran - for an `OrderedMessage`, the same key in two handlers at once, across instances. Cause: a claim was recovered purely by age and nothing refreshed its `delivery_ts` while the handler ran. Now a `PostgresqlDurableQueues` instance can keep a claim heartbeat - **opt-in, off by default**, so nothing changes until it is enabled: every third of the timeout it refreshes, in one batched `UPDATE`, `delivery_ts` of the messages it is handling that have been in flight that long (fast handlers cause no write), fenced on the value it last wrote so it never extends a claim another instance has taken. It is enabled by giving `PostgresqlDurableQueuesBuilder.setMaxClaimRefreshDuration(Duration)` (new) a positive duration - how long a handler is kept alive at most, for example 10 x the timeout (`DEFAULT_MAX_CLAIM_REFRESH_TIMEOUT_MULTIPLIER`), 5 minutes with the default timeout; `null` (the default) or `Duration.ZERO` leaves it off; past it the claim is no longer refreshed, `ClaimHeartbeat` logs a WARN naming the message, and a hung handler's message is still recovered. A message claimed by an instance that dies is recovered after the timeout as before (`maxUnservedAfterInstanceLoss()` is unchanged). On PostgreSQL the heartbeat takes one connection from the `UnitOfWorkFactory`'s pool when the queues start and holds it (autocommit) until they stop, so its refresh never waits for a pool connection behind the very handlers it protects - a refresh through the shared pool starved when the slow handlers held every connection, and the messages were delivered twice anyway (`PostgresqlDurableQueuesClaimHeartbeatPoolExhaustionIT`). A failed refresh gives the connection back and the next heartbeat takes a new one. Size the pool for the running handlers (each holds a connection while it runs) + the `MultiTableChangeListener`'s connection + the heartbeat's. How to observe, with the heartbeat enabled: with a 1 s timeout and a handler that blocks 3 s, before the fix the handler is called a second time for the same message about 1-2 s in (`redeliveryAttempts` 1), the stuck-message reset logs `Took back 1 message(s) ...` and the first handler's acknowledgement fails with `Couldn't Acknowledge with id ...`; after it, the handler runs once. With the heartbeat enabled, `PostgresqlDurableQueues.messageHandlingTimeout()` returns the larger of the timeout and the max claim refresh duration (e.g. 300 s instead of 30 s), so the consumers' `HandlerTimeoutOverrun` WARN fires only when a second delivery has become possible. With it off it returns the timeout, as before. A workaround that raised the timeout far above the slowest handler can be reverted once the heartbeat is enabled: a lower timeout then only shortens recovery after an instance loss. `MongoDurableQueues` had the same bug (its `deliveryTimestamp` was only set on claim) and gets the same opt-in heartbeat, with the same option, default (off) and `messageHandlingTimeout()` result (no dedicated connection: the MongoDB driver's pool is not held by the handlers): `MongoDurableQueues.builder().setMaxClaimRefreshDuration(Duration)` (new); in Spring Boot both starters bind it from `essentials.durable-queues.max-claim-refresh-duration` (new; unset or `0` = off, a positive duration such as `5m` enables it). A refresh that fails (a database blip) is logged at WARN once per run of failures - `The claim heartbeat '...' could not refresh the claims of the messages being handled ...`, saying that a running handler's message may be taken back and delivered again after the message-handling timeout - and at DEBUG until a refresh succeeds. The heartbeat leaves a claim unwritten for at most about two thirds of the timeout plus a refresh; the rest must absorb a failed refresh, scheduling delay and clock skew between instances, so keep the instances' clocks synchronised well within a third of the timeout. `DurableQueues.messageHandlingTimeout()`'s javadoc no longer claims it is shorter than `maxUnservedAfterInstanceLoss()`. The refresh is one unordered bulk write of `updateOne`s, each fenced on `isBeingDelivered` and the exact `deliveryTimestamp` the instance last wrote. Before the fix, with a 1 s timeout and a 3 s handler, the same message was handed to a second handler about 1 s in (`redeliveryAttempts` 1), and an ordered key ran on two instances at once (`MongoDurableQueuesSlowHandlerIT`). The heartbeat logic moved to foundation (`ClaimHeartbeat`, implementation support shared by both queues). | uncommitted (`classic_queue_improvements`) |

---

## 4. The `essentials` Claude Code plugin

0.61.0 shipped plugin `0.61.0`. Plugin releases that follow it are listed here, newest first;
the full entries are in [`essentials-plugin/CHANGELOG.md`](../essentials-plugin/CHANGELOG.md).

- **0.61.0-1** — the event-store reference says CDC with `wal2json` on PostgreSQL 17.12 / 18 needs `wal2json` in
  `output_plugin_libraries`, and how to add it.

---

## 5. Examples

Not published; listed because they are the reference for how to use the framework.

- `essentials-trading-demo`: its compose files use the repository's PostgreSQL image under its new tag
  `essentials-postgres:17.5-2` (see §7).

---

## 6. Documentation

None so far.

---

## 7. Build and tooling

- The repository's PostgreSQL test image (`docker/postgresql`, now `essentials-postgres:17.5-2`) runs the server its tag
  names: it shipped the builder's whole PostgreSQL tree, so the 17.5 image ran 17.12, and all CDC integration tests failed
  because 17.12 refuses `wal2json` as an output plugin. Its extensions are now compiled against exactly the base image's
  server version, pg_cron is 1.6.8 (1.6.4 does not compile on 18), its initdb script creates pg_cron only when the server
  preloads it, and the CDC tests use this image instead of a second one of their own; their setup adds `wal2json` to
  `output_plugin_libraries` where the server has that setting. Any base works:
  `-Dessentials.postgres.base-image=postgres:18-bookworm`.
