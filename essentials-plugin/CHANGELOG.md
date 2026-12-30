# Changelog

Each entry is a release, headed by its `plugin.json` version: the Essentials release the plugin
targets, with a `-N` suffix for plugin-only releases.

## 0.61.1-27 — targets Essentials 0.61.1

- **Docs** — new `LLM-durable-workflows.md`, the reference for durable workflows on the event log: the step DSL,
  activities, signals, compensation, versioning, shadow runs, settings and gotchas. The modules are unreleased and not on
  Maven Central; the doc and the module index say so.

## 0.61.1-26 — targets Essentials 0.61.1

- **Spring Boot 4.1.4.** `stack-pins.md` moves `spring-boot-starter-parent` 4.1.2 → 4.1.4, the version the Essentials
  repository now builds and tests with, so `/essentials:init` renders it and `s1-boot-patch` (Advisory) also reports a
  project on 4.1.2 or 4.1.3. Among others it manages Spring Framework 7.0.12, Spring Security 7.1.4, Tomcat 11.0.30
  and Netty 4.2.22.Final.

## 0.61.1-25 — targets Essentials 0.61.1

- **Docs** — the Kafka publisher samples in `LLM-postgresql-event-store.md` (`EventProcessor`) and `LLM-foundation.md`
  (`Outbox`) wait for the broker to accept the record, and the text names the producer timeouts that wait needs. The
  earlier samples ignored the result of the send, so a failed send lost the message.

## 0.61.1-24 — targets Essentials 0.61.1

- **Docs** — `LLM-postgresql-event-store.md` gives the key `EventProcessor`, `PartitionedEventProcessor` and
  `ViewEventProcessor` queue an event under after 0.61.1, `<aggregateType>|<aggregateId>`, and what to do with the queues
  and the old instances before upgrading.

## 0.61.1-23 — targets Essentials 0.61.1

- **Docs** — `LLM-components.md` lists the modules of the new event store engine (`postgresql-event-log`,
  `postgresql-event-log-processor`, `postgresql-event-log-migration`) and `spring-boot-starter-postgresql-event-log`
  in its module, use-case and starter tables, marked as preview.

## 0.61.1-22 — targets Essentials 0.61.1

- **Docs** — `LLM-postgresql-event-log.md` says that a message an `EventLogInboxProcessor` queues also carries its
  event's id under `MessageMetaData.CAUSED_BY_EVENT_ID`, unless the event's metadata already holds that key.

## 0.61.1-21 — targets Essentials 0.61.1

- **Docs** — `LLM-postgresql-event-log.md` says that the event-log migration also refuses while a session has the
  PostgreSQL setting `track_activities` off, and what to do about it.

## 0.61.1-20 — targets Essentials 0.61.1

- **Docs** — `LLM-spring-postgresql-event-store.md` says that `PersistedEventsCommitLifecycleCallback.afterRollback` is
  also called after a commit that failed, which the database can still have committed.

## 0.61.1-19 — targets Essentials 0.61.1

- **Docs** — `LLM-foundation.md` says that `HandleAwareUnitOfWork.rollbackToSavepoint` also takes back a
  `markAsRollbackOnly` made since the savepoint, and which rollback-only marks stay.

## 0.61.1-18 — targets Essentials 0.61.1

- **Docs** — `LLM-postgresql-event-log.md` names the grant the event-log migration's role needs when sessions of any
  other role are hidden from it (`pg_read_all_stats`), and what `preflight()` and `copyEpoch()` do while they are.

## 0.61.1-17 — targets Essentials 0.61.1

- **Docs** — `LLM-postgresql-event-log.md` gives the new key of the messages an `EventLogInboxProcessor` queues,
  `<aggregateType>|<aggregateId>`: handlers still see the plain aggregate id, and events of two aggregate types sharing an
  id have no order between them, so a handler that reads and saves one row for both must guard against a lost update.
- **Markdown formatting** — this changelog and several bundled reference docs gain blank lines around headings and lists,
  and the starter reference's second "Event Log Starter (preview)" heading, the one over the dependencies, is now "Event
  Log Starter (preview) dependencies". No skill, rule or script changed.

## 0.61.1-16 — targets Essentials 0.61.1

- **Docs** — `LLM-postgresql-event-log.md` names a wrapper around the shared `JSONEventSerializer` as the supported
  place to convert old event shapes on the event log: the starter gives one serializer bean to the event store and to
  the processors, which do not run `EventStoreInterceptor`s.

## 0.61.1-15 — targets Essentials 0.61.1

- **Docs** — `LLM-foundation.md` documents the unit of work's savepoints (`HandleAwareUnitOfWork.savepoint`,
  `rollbackToSavepoint`, `releaseSavepoint`): a rollback to one also unregisters the resources registered and drops
  the events persisted since, which a savepoint on the JDBI `Handle` does not.

## 0.61.1-14 — targets Essentials 0.61.1

- **Stack pins** — `mongodb.version` 5.17.0 (was 5.13.0), the MongoDB Java driver Essentials now builds and tests
  against. Driver releases before 5.16.0 are affected by CVE-2026-141347, and those before 5.15.0 also by
  CVE-2026-129931 and CVE-2026-129933; 5.8.0 up to 5.14.0 by CVE-2026-118581. New Mongo projects start on 5.17.0.

## 0.61.1-13 — targets Essentials 0.61.1

- **Event bus subscribers** — the reactive reference documents `@EventHandlerOrder`, which orders synchronous event
  handlers. The postgresql-event-store reference corrects its `EventStoreEventBus` example (every subscriber receives
  every commit stage), and says that events a `BeforeCommit` subscriber appends are published at `BeforeCommit` in a
  further round. No skill, rule or script changed.

## 0.61.1-12 — targets Essentials 0.61.1

- **Shard-owned queues: removals join the caller's transaction** — the postgresql-queue-shard-owned reference says that
  `ShardOwnedDurableQueues.deleteMessage`, `acknowledgeMessageAsHandled` and `purgeQueue` run on the caller's
  `UnitOfWork` or Spring transaction and roll back with it, and that the removed row stays locked until it ends.

## 0.61.1-11 — targets Essentials 0.61.1

- **Closing the books for EventStreamDeciders and Kotlin deciders** — the eventsourced-aggregates reference documents
  `ClosingBooksEventStreamDeciderCommandHandler` and the shared `ClosingBooksGenerationStreams`; the Kotlin event-sourcing
  reference gains a Closing the Books section: `ClosingBooksDeciderCommandHandlerAdapter`, `eventListGenerationStreams`,
  the optional `eventsourced-aggregates` dependency, and why the adapters are registered on the command bus directly.
  No skill, rule or script changed.

## 0.61.1-10 — targets Essentials 0.61.1

- **New event store engine: views fed by several aggregate types** — the postgresql-event-log reference's Gotchas, and
  trap `ESS-152`, say that an `EventLogViewProcessor` runs one subscription per aggregate type concurrently, so a
  handler that reads and saves a whole row can overwrite another subscription's change without any error, and how to
  prevent it (JPA `@Version`, or writing only the handler's own columns). No skill, rule or script changed.

## 0.61.1-9 — targets Essentials 0.61.1

- **Closing the books with a decider** — the eventsourced-aggregates reference documents `ClosingBooksDeciderCommandHandler`
  for typed `Decider`s: generation 1 opened by the first command that emits events, appends at the expected event
  order, a rollover with closing and opening events (`ClosingBooksDeciderRollover`), the optional on-access policy,
  the scheduled-scan hooks and the validator's `ClosingBooksRolloverProvider`; and the deprecation of
  `ClosingBooksCommandHandlers.deciderBasedCommandHandler`. No skill, rule or script changed.

## 0.61.1-8 — targets Essentials 0.61.1

- **Durable queues: graceful consumer stop** — the PostgreSQL queue, MongoDB queue and Spring Boot starter references document
  `consumerStopTimeout` / `essentials.durable-queues.consumer-stop-timeout` (default 10 s): a stopping consumer lets its
  running handlers finish before interrupting them, capped by the lifecycle shutdown timeout. No skill, rule or script
  changed.

## 0.61.1-7 — targets Essentials 0.61.1

- **Shard-owned queues: dead-letter classification** — the shard-owned queue reference documents the engine's
  `spi.DeadLetterRequested` (dead-letters on this attempt; counted, observed, the key blocked behind it) next to
  `RedeliveryRequested`, and says that the `DurableQueues` adapter now classifies a handler's failure as
  `PostgresqlDurableQueues` does: the policy's verdict first, then the built-in permanent-error list over the cause
  chain, with the same `alwaysRetryOn(...)` opt-out, so an `IllegalArgumentException` is dead-lettered on its first
  delivery. The one remaining difference is documented too: a stored payload that fails to deserialize is retried on
  the shard-owned adapter until the policy runs out. The postgresql-queue reference's "Dead-Letter Classification" says
  the shard-owned queues behave the same, apart from that.
- **`NoClassDefFoundError` is not dead-lettered** — the foundation and postgresql-queue references no longer list it
  among the permanent errors a queue dead-letters: it is a `LinkageError`, which every queue consumer rethrows as a
  critical error before classifying, so it propagates instead. No skill, rule or script changed.

## 0.61.1-6 — targets Essentials 0.61.1

- **Event log: where a new processor starts** — the event-log reference documents the `startFrom()` hook on all four
  processor base classes (`StartFrom.beginning()` by default; `StartFrom.head()` is the counterpart of the classic
  `isStartSubscriptionFromLatestEvent()`), that it applies only while the subscription has no progress row, and that a
  rebuild of a head view replays every event; the porting steps map the classic flag to it. No skill, rule or script
  changed.

## 0.61.1-4 — targets Essentials 0.61.1

- **Admin console: contributed views** — the admin reference has a new section, "Admin UI: contributed views": how
  another jar adds a view to `spring-boot-starter-admin-ui` with a `ContributedAdminView` bean (id, nav label, required
  roles, same-origin script and stylesheet paths under `/essentials-admin/contrib/<id>/`, order, capabilities) and
  `EssentialsAdmin.registerView(id, {title, subtitle, render})`, the helpers on `window.EssentialsAdmin`, and that
  role gating is presentation only. No skill, rule or script changed.

## 0.61.1-3 — targets Essentials 0.61.1

- **Event log: lock stream heads before appending** — the event-log reference documents
  `EventLog.lockStreamHeads` / `EventLogEventStore.lockStreamHeads` and the "lock heads, compare, then append" pattern
  for check-for-drift-then-apply flows, and a gotcha: drift detected by a failing optimistic append leaves
  `global_order` holes that pause `CONTIGUOUS` subscribers. No skill, rule or script changed.

## 0.61.1-2 — targets Essentials 0.61.1

- **Event log: a rollback retires its hole at once** — the event-log reference says a same-JVM rollback, through
  `commitCallback()` or the Spring synchronization, calls the new `EventLog.afterRollback(types)`, so the hole it leaves
  retires on probes run at once instead of within `hole-probe-wait-max`, and that code which rolls back its own
  connection calls it itself. No skill, rule or script changed.

## 0.61.1-1 — targets Essentials 0.61.1

The event-log (new event store engine) reference work below was made on the engine's feature branch under the
never-released versions 0.61.0-2 to 0.61.0-15, and ships as one release on top of 0.61.1. Its trap for an unported
classic processor is `ESS-148` (the branch had numbered it `ESS-145`, which 0.61.1 took).

- **Event log: `@MessageHandler(unitOfWork = …)` per processor** — the event-log reference has a table of what each
  processor base class does with `REQUIRED` and `NONE`: a reactor opens a unit of work per `REQUIRED` call from the
  `UnitOfWorkFactory` in `EventLogProcessorDependencies` and none for `NONE`; a view processor refuses `NONE` at start;
  the inbox processor honours both. No skill, rule or script changed.
- **Event log: `MessageHandlerInterceptor`s in every processor** — the event-log reference no longer lists
  `MessageHandlerInterceptor`s as not carried over: every processor base class runs them around each `@MessageHandler`
  call, from `EventLogProcessorDependencies` (every interceptor bean, with the starter), with the message an interceptor
  sees, payload replacement and an unwrapped handler exception. No skill, rule or script changed.
- **Event log: parked aggregates retry by themselves** — the event-log reference says a parked aggregate is retried by
  the engine (`parked-retry-initial` 1 s doubling to `parked-retry-max` 5 min, forever) unless its head is terminal (a
  `ParkEventException`, or a payload that is not JSON), lists the new settings, the parked meters
  (`…parked.heads`, `…parked.retries`, `…parked.oldest.age`), the observer callbacks `onParkedRetry` / `onParkedHeads`,
  the bulk admin operations and the `EventLogParkedHealthIndicator` with its properties. The gotcha that an exclusive
  in-transaction subscription's parked retry must finish within `lease-local-stop` is gone: a parked retry no longer
  holds the progress row while its handler runs.
- **Event log: when to use it** — the reference leads with what the phase-10 gate measured against the classic engine
  with CDC (median commit-to-handled latency, WAL, no logical replication; throughput and p99 on a par) and adds the
  2026-11-20 CPU follow-up to the known limits.
- **Admin API: 69 operations** — the admin API, components and starter references count the two new event-log
  operations (retry all and discard all parked events). No skill, rule or script changed.
- **Event log: preview in 0.62.0** — 0.61.0 shipped without the new event store engine, so the event-log reference,
  the module index, the traps index and the docs skill now say it is a preview from 0.62.0 instead of 0.61.0. No
  skill, rule or script changed.
- **Event log: releasing a parked aggregate** — the event-log reference says a held event that fails on a retry or
  discard becomes the new parked head, and that a retry hands over at most `pageSize` events per transaction.
- **Event log: a long transaction and the watermark** — the event-log reference lists the new
  `essentials.eventlog.reader.oldest_candidate_age` gauge and explains which transactions hold a type's `CONTIGUOUS`
  subscribers back (only writers holding a lock on its event table, after 1 s) and how to find one in `pg_locks`.
- **Event log: tenants in processors, reset of a view** — the event-log and starter references say the processor base classes read each
  aggregate type's tenant with its `TenantSerializer` from the event store's configuration (a `TenantId` without a
  `TenantSerializer` bean). The admin reset also refuses a `ViewProjection` bean's subscription (use its
  `rebuild(truncate)`), and the reference says a reset undoes nothing a handler wrote. The `stop()` gotcha says a re-subscribe of any key, not
  only an exclusive one, is refused while the old delivery thread runs. Meters are removed when the last instance stops
  (`onStarted`/`onStopped`). The migration's epoch waits for prepared two-phase transactions too. No skill, rule or script changed.
- **Event log: parked retries and the lease** — a new gotcha: an exclusive in-transaction subscription's parked retry
  must finish within `lease-local-stop`, since it holds the progress row the lease renewal waits on; a periodic
  subscription's retry holds no lock while its handler runs. No skill, rule or script changed.
- **Event log: admin reset and stop() corrected** — the admin reset refusal is documented per processor kind (an
  inbox processor has no `rebuild()`), and only for processors that run in the application serving the admin call;
  after a `stop()` that timed out, a re-subscribe of the same exclusive key and `deleteRetiredInstance` are refused
  with `IllegalStateException` (the reference said they wait). No skill, rule or script changed.
- **Event log: review fixes** — the event-log reference counts four processor base classes everywhere (the partitioned
  view processor was missing from the base-class sentences, the consistency table and the module index), names the
  `pg_stat_activity` view (this database's writers only) as the watermark source, and its partitioned example clears
  through `context.handle()` and is a `@Service`. It documents what the engine's review fixes changed for users: typed
  aggregate ids in processors, the guarded connection in `onRebuild` and `ViewProjection.rebuild(Truncate)` plus
  `PageTransaction.guarded(OpenPage)`, the admin reset refusing processor-owned subscriptions, the lag gauge on
  standbys, a throwing observer being ignored, and `isRunning()` after a timed-out `stop()`. The starter page lists the
  in-memory projector and auto-flush beans and the partitioned processor in the start-up refusal; the admin-api page's
  Endpoints table gains the shard-owned queue and aggregate lifecycle and archive tags. No skill, rule or script changed.
- **Event log: processor event type filter** — the event-log reference documents that every processor base class
  subscribes only to the event types its `@MessageHandler` methods handle when all handled payload types are final, and
  the `eventTypeFilter()` hook that widens it. The start-up refusal now names `pg_stat_activity`, the view the engine
  reads running writers from. No skill, rule or script changed.
- **Event log: observability** — the event-log reference gains an Observability section: the
  `MicrometerEventLogObserver` meters (`essentials.eventlog.subscription.lag`, `.failed`, `.parked`, `.lease_lost`,
  `.page`, `essentials.eventlog.lease.renewal_failed`) and when the starter installs them
  (`essentials.event-log.metrics.enabled`), the tracing and append-timing interceptors the starter now declares under the
  old starter's properties, the per-subscriber TRACE logger `dk.trustworks.essentials.components.eventlog.Subscription.<subscriber>`,
  and causation bound by every processor base class. No skill, rule or script changed.
- **Event log: atomic partitioned-view rebuild** — the event-log reference now states that
  `EventLogPartitionedViewProcessor.rebuild()` clears the view, purges its queue and resets the reading side in one
  transaction on the shard-owned queue too, since the shard-owned `purgeQueue` joins the caller's unit of work. No skill,
  rule or script changed.
- **Event log: `EventLogPartitionedViewProcessor`** — the event-log reference documents the new base class that ports a
  classic `PartitionedViewEventProcessor`: each page of events is queued on `<name>:queue` in the page transaction, so
  every event is queued exactly once, with the classic queue key and metadata keys; every instance consumes the queue;
  `rebuild()` with `onRebuild(ProjectionContext)` clears the view, purges the queue and resets the reading side. The
  porting table lists it, and the starter's unported-processor start-up error now names it for a classic partitioned
  view. No skill, rule or script changed.
- **Event log: three traps retired** — the traps index retires the event-log traps for a hand-written inbox forwarder,
  the `onRebuild` hook and `EventLogReactor`'s at-least-once delivery: each describes behaviour that is the same as, or
  safer than, the classic engine, so none is a pitfall. The event-log reference's porting section now states the three
  facts plainly — `EventLogInboxProcessor` forwards exactly once, `onRebuild` runs once per rebuild with no aggregate
  type, and a reactor is at least once like the classic `EventProcessor`. No skill, rule or script changed.
- **Event log: a handler's connection error is parked** — the event-log reference now says that an exception a
  handler throws from a connection of its own (SQLState `08*`, `SQLTransientConnectionException`) is retried and then
  parked like any other handler failure; only the engine's own page connection or statements are retried
  indefinitely. The traps index retires the trap that described the old stall. No skill, rule or script changed.
- **Event log: a clear start-up error for unported processors** — with `essentials.event-log.enabled=true` the starter
  now fails start-up with a message naming each classic `EventProcessor`, `ViewEventProcessor` or
  `InTransactionEventProcessor` bean and the event-log base class to port it to, instead of a bare missing-bean error.
  `ESS-148` and the event-log and starter references say so. No skill, rule or script changed.
- **New event store engine, preview** — a new reference, `LLM-postgresql-event-log.md`, covers the event log engine
  shipping as a preview in the next Essentials release: when to choose it over the classic event store, enabling it with
  `spring-boot-starter-postgresql-event-log`, the processor base classes `EventLogViewProcessor` (with `rebuild()` and
  `onRebuild`), `EventLogReactor` and `EventLogInboxProcessor`, `CONTIGUOUS` and `FRESH` consistency and page
  transactions, porting from the `EventProcessor` family, the settings (including `hole-probe-wait-max`), the admin
  operations, the migration module and the known limits. The spring-boot-starter-modules and admin-api references gain
  the starter and the seven `event-log-subscriptions` operations, and the traps index gains `ESS-148` and four
  event-log traps since retired.
  No skill, rule or script changed.
- **Admin API operation count** — the admin-api, components and spring-boot-starter-modules references said the
  admin contract has 40 operations; it has 67 (the shard-owned queue and event-log subscription operations were not
  counted). No skill, rule or script changed.

## 0.61.1 — targets Essentials 0.61.1

- **Targets Essentials 0.61.1.** The `essentials.version` pin moves to `0.61.1`; generated projects and
  `/essentials:upgrade` use it, and the bundled LLM docs link to the `0.61.1` tag.
- **`/essentials:upgrade` carries the 0.61.0 → 0.61.1 migration plan.** Besides the pin it lists, before the first
  start under `essentials.schema.mode=validate`, the schema change `durable-subscriptions-fence-token` (`ESS-143`) and
  the shard-owned `engine-schema` re-apply (`ESS-144`); for review, the default-on ordered-claim skip of classic queues
  and how to turn it off (`ESS-146`); and afterwards, clearing the stored fence tokens if the fenced-lock tokens ever
  restart (`ESS-145`). New traps `ESS-143`–`ESS-146` link to `docs/releases/RELEASE-NOTES-0.61.1.md`. No skill, rule
  or script changed.

## 0.61.0-7 — targets Essentials 0.61.0

- **Event-store reference: notify-polling wiring and failure modes** — the non-Spring recipe now registers the
  event-stream tables through `EventStreamTableNotificationDuplicationFilter.registerWith(listener)` and its `listenTo`
  (without it a slow asynchronous bus subscriber delays every wake-up); a decorating `EventStorePollingOptimizer` must
  forward both `eventStorePollingStarting()` and `awaitNextPoll(long)`; and a re-established LISTEN connection now wakes
  every waiting subscription, while `max-delay` stays the worst-case latency for NOTIFYs lost any other way. Documents
  framework behaviour of the next Essentials release. No skill, rule or script changed.
- **Event-store reference: notify-polling's opt-in interruptible wake-up (S2)** — `notify-polling.interruptible-wait`,
  the listener-interval latency floor, and the `EventStorePollingOptimizer` default methods `eventStorePollingStarting()`
  / `awaitNextPoll(long)`. Documents a framework feature of the next Essentials release. No skill, rule or script changed.

## 0.61.0-6 — targets Essentials 0.61.0

- **Durable-queues and Spring Boot starter references: the ordered-claim skip** - a classic PostgreSQL queue that holds
  no ordered message skips the ordered claim on its polls and re-checks once per
  `essentials.durable-queues.ordered-claim-skip-recheck-interval` (`setOrderedClaimSkipRecheckInterval(Duration)`,
  default 1s, `0` disables); an ordered message queued by another node can wait up to one interval longer.

## 0.61.0-5 — targets Essentials 0.61.0

- **Durable-queue references: the opt-in claim heartbeat of `PostgresqlDurableQueues` and `MongoDurableQueues`** — the
  foundation, postgresql-queue, springdata-mongo-queue and Spring Boot starter references document
  `setMaxClaimRefreshDuration(Duration)` / `essentials.durable-queues.max-claim-refresh-duration`: off by default, a
  positive duration (for example 10 x `messageHandlingTimeout`) keeps a running handler's claim alive that long, so a
  handler slower than the timeout is not redelivered beside itself; `messageHandlingTimeout()` reports the larger of the
  two only while it is on. On PostgreSQL the heartbeat holds one pool connection of its own, so size the pool for the
  running handlers + the change listener + the heartbeat. They also give the heartbeat's timing margin (keep clocks
  synchronised well within a third of the timeout). No skill, rule or script changed.
- **Durable-queue references: opt-in after-commit change notification** — the postgresql-queue and Spring Boot starter
  references document `QueueChangeNotification.AFTER_COMMIT` / `essentials.durable-queues.change-notification=after-commit`:
  when to enable it (every instance upgraded and configured `after-commit`), what it removes (the notify-lock wait on
  enqueue commits), what is lost (per-row `QueueTableNotification`s, wake-ups for hand-inserted rows), and the WARN an
  `AFTER_COMMIT` instance logs when it finds the trigger re-installed. No skill, rule or script changed.
- **Durable-queue reference: bounded `purgeQueue` and stuck-message reset** — the postgresql-queue reference says that
  `purgeQueue` outside a unit of work deletes in chunks of 1 000, one transaction each (no longer all-or-nothing; one
  atomic `DELETE` inside a caller's unit of work), and that the stuck-message reset takes back at most 1 000 messages
  per run, skipping locked rows. No skill, rule or script changed.

## 0.61.0-3 — targets Essentials 0.61.0

- **Foundation reference: a lost fenced lock can be won straight back** - after a database outage longer than the
  lock timeout, the instance that lost a lock can win it again through its still-running `acquireLockAsync`, under the
  next fence token; `lockReleased` does not mean another instance holds the lock.
- **Event-store reference: forward `isAwaitedAsGap` and `transientGapsReadFrom()` both or neither** - a decorator that
  names a gap handler its `isAwaitedAsGap` does not read makes `awaitProcessed` miss that handler's transient gaps.
- **Foundation reference: the Leadership Election example** checks that the lock manager is started (WARN, stays not
  running otherwise) and says its shutdown release is not bounded by the Essentials shutdown timeout.
- **Foundation reference: `PostgresqlNotificationDrain`** - for a hand-written LISTEN loop on a dedicated pgjdbc
  connection; pgjdbc's `getNotifications(timeout)` holds back a dense notification stream (Essentials 0.61.1).
- **Durable-queues reference: a lower HikariCP `minimumIdle` for queue-only services** - the pool keeps every
  connection open by default; the trade-off and the LISTEN connection to leave room for.
- **Durable-queues and MongoDB-queue references: a stalled connection holds a poll** - set the driver's socket timeout
  (pgjdbc `socketTimeout`, MongoDB `socketTimeoutMS`); both wait forever by default.
- **Shard-owned reference: a failing message keeps its error on its live row** - read by id through
  `MessageQueue.lastError(MessageId)` / `getQueuedMessage(...).getLastDeliveryError()`, not on a page of messages; a
  takeover dead-letter keeps it; re-apply `engine-schema` under `validate` (Essentials 0.61.1).

## 0.61.0-2 — targets Essentials 0.61.0

- **Foundation and shard-owned references: no "from 0.61" promise** — the references said an incomplete
  `RedeliveryPolicy` builder and a shard-owned builder without a `UnitOfWorkFactory` fail to build from 0.61. 0.61.0
  shipped with both still only WARNing; the references now say a later 0.6x minor release will refuse them. No skill,
  rule or script changed.
- **MongoDB queue reference: the handler does not run in a `UnitOfWork`** - the reference said a
  `SpringMongoTransactionAwareUnitOfWorkFactory` handles each message in a `UnitOfWork` of its own; it does not, it only
  lets an enqueue join the caller's. The reference now says a handler that needs atomic writes opens a transaction
  itself.
- **`shared` reference: `GenericType.resolveTypeArgument`** - the new resolver that finds a type argument through
  superclasses and sub-interfaces (Essentials 0.61.1).
- **Foundation reference: fenced-lock async acquiring** - an `acquireLockAsync` while the lock manager is not
  started is lost and logged at WARN; the `LockCallback` threading contract during shutdown; `release()` on a
  `lookupLock` copy releases nothing (Essentials 0.61.1).
- **Shard-owned reference: which sweep counter to alert on** - not `sweepRecoveries` by its value (it counts harmless
  rows too); `sweepRecoveriesBehindCursor` on the ordered lane.

## 0.61.0-1 — targets Essentials 0.61.0

- **Event-store reference: CDC with `wal2json` on PostgreSQL 17.12 / 18** — such a server needs `wal2json` in
  `output_plugin_libraries`; the reference says how to add it. No skill, rule or script changed.

## 0.61.0 — targets Essentials 0.61.0

- **Targets Essentials 0.61.0.** The `essentials.version` pin moves to `0.61.0`; generated projects and
  `/essentials:upgrade` use it, and the bundled LLM docs link to the `0.61.0` tag.
- **`/essentials:upgrade` carries the 0.60 → 0.61 migration plan.** At the deploy: stop every 0.60.x instance on the
  same shard-owned queues, since 0.61 writes a message format 0.60.x cannot read (`ESS-140`), and under
  `essentials.schema.mode=validate` apply the `transient-gaps-index-dropped` change first (`ESS-141`). New trap
  `ESS-142` explains the WARN an `EventProcessor` overridden to `GlobalCompetingConsumers` on a queue without
  cross-instance key order now logs. The traps link to the new `docs/releases/MIGRATION-0.61.md`.

## 0.60.1-14 — targets Essentials 0.60.1

- **Docs: an `EventProcessor` overridden to `GlobalCompetingConsumers` is warned about, not refused.** The bundled
  `LLM-postgresql-event-store.md` said such a processor on a queue without cross-instance key order (`PostgresqlDurableQueues`,
  MongoDB) refuses to start since 0.61. It now starts and logs a WARN at start, so existing applications keep running;
  `PartitionedEventProcessor` still refuses on such a queue.

## 0.60.1-13 — targets Essentials 0.60.1

- **Docs: interceptors that replace what they pass on.** The bundled `LLM-shared.md` states one contract for every
  interceptor family (set the replacement on the operation before `proceed()`, the default behaviour reads the
  operation); `LLM-foundation.md`, `LLM-reactive.md` and `LLM-postgresql-event-store.md` list each family's setters and
  copy helpers (`HandleQueuedMessage.setMessage`, `InvokeMessageHandlerMethod.setMessage`,
  `CommandBusInterceptorChain.setCommand`, `PersistedEvent.withEvent`) and the built-in interceptor ordering. New trap
  `ESS-139`: a message-handler or command-bus interceptor that changes the payload's type fails with
  `ClassCastException` - the handler was chosen before the chain ran. `LLM-reactive.md`'s `CommandBusInterceptorChain`
  sketch now matches the interface (`matchedCommandHandler()`, no type parameter).

## 0.60.1-12 — targets Essentials 0.60.1

Fixes from a full review of the plugin: what generated projects do at runtime, script robustness on real
machines, contradictions in the instructions, and how much text each command and skill loads.

**Generated projects**

- **WebFlux no longer blocks the event loop.** Both web stacks render `spring.threads.virtual.enabled: true`, so
  Spring Boot runs every controller method that returns a plain value on a virtual thread instead of a Netty
  event-loop thread. Before, every command and query in a WebFlux project ran its JDBC and unit of work on the
  event loop: it passed every test and stalled under load. New S5 clause in the stack contract; `stack-lint`
  rule `s5-webflux-virtual-threads` and an `/essentials:upgrade` Group C row report an existing project that
  lacks it. `Mono`/`Flux` and Kotlin `suspend` handlers are not offloaded and must move blocking calls off the
  loop themselves; an application `Executor` bean silently stops the offloading until
  `spring.task.execution.mode: force` is set. The Kotlin guide no longer calls a `suspend` handler fine for
  blocking work.
- **A command that arrives before its entity is retried, not dead-lettered.** Service-entity command handlers
  throw `IllegalStateException` for a missing entity. They threw `IllegalArgumentException`, which the durable
  queue behind `sendAndDontWait` treats as permanent, so an automation or translation command that simply
  arrived early was dead-lettered on its first delivery.
- **The translation webhook fails closed and has its own path per event.** `POST /webhooks/<system>/<Event>`
  answers 401 until `webhooks.<system>.shared-secret` is configured, then requires a matching
  `X-Webhook-Secret` header (a placeholder, with a TODO to adopt the provider's signature scheme). Before, the
  endpoint dispatched any request straight to the command bus, and a second translation slice for the same
  system failed at startup with an ambiguous mapping. New S9 bullet.
- The Maven wrapper verifies the Maven download's SHA-256 (new pin row).
- The development database password applies only in the `dev` profile, which `spring-boot:run` activates; a
  packaged application without `DATABASE_PASSWORD` no longer falls back to it.
- Spring Modulith is no longer imported: nothing used it.
- `.gitignore` covers `.env`, `.env.*` (keeping `.env.example`) and `*.log`. `IntegrationTestBase` validates the
  table names it truncates. The translation templates no longer describe the publisher as an Outbox.

**Scripts**

- **Agent worktrees no longer double every slice.** The four manifest walkers (`slice-lint`, `slice-index`,
  `slice-source`, `slice-law`) share one prune rule: every dot-directory, `target` and `node_modules`; `build`,
  `out` and `dist` only outside a Java/Kotlin source root, so a package such as `adapters/out` is still read.
  Before, a copy under `.claude/worktrees/` made `slice-lint` report every slice as a Blocking duplicate and the
  pre-commit hook refused every commit.
- **Non-UTF-8 input no longer crashes the scripts with exit 1** (which callers read as "findings"): a non-UTF-8
  `slice.yaml` is a parse finding, diffs and sources are decoded with replacement, and `stack-lint` reports a
  file it cannot read under "not run" instead of passing it silently. An unexpected `review-scan` error exits 2.
- `slice-lint` treats a `jsonschema` older than 4.0 as absent (exit 2); before, it silently validated against
  Draft 7 and changed its findings.
- `review-scan` and `stack-lint` no longer drop the rest of a hunk, or misnumber lines, after a form feed or a
  Unicode line separator.
- The Slice Atlas Diff lens works on Python 3.11.0–3.11.3; its page data can no longer be corrupted by manifest
  text; `slice-index html` and `slice-enrich apply` report unwritable output or a malformed accepted set with
  their documented exit codes instead of a traceback.
- macOS: the shell scripts users run were already bash 3.2/BSD-safe; the maintainer scripts that need bash 4.4
  now say so up front, and a static portability test guards them. `doctor.sh` has an `upgrade` profile.
- `check-citations` has a `repo-path` rule: a `docs/` or `LLM/` path in the plugin's markdown that the Essentials
  repository no longer has (the file moved, or a release file is gone) is a finding, and a `cite-ok` marker does
  not silence it. When the repository moved its release notes to `docs/releases/`, one such path was left in
  `/essentials:upgrade` and nothing failed; it now cites `docs/releases/RELEASE-NOTES-0.60.1.md`.

**Commands and skills**

- `/essentials:upgrade` runs `doctor --for upgrade` first and falls back to `python3` where `uv` is missing; it
  shows `--check` as its argument hint.
- `/essentials:upgrade` helps with the findings an existing project already has. Before the first fix it shows
  how many Blocking, Should-fix and Advisory fixes it will offer. It can work on an `essentials-conformance-<date>`
  branch with one commit per fix. Should-fix and Advisory fixes come up to four at a time, each with its own
  yes, and all the Advisory fixes can be skipped at once. Whatever stays open (skipped fixes, judgement rows,
  findings in slice source) can be written to a backlog file at a path you choose. Each entry names the
  command that fixes it later. When the closing `verify` fails, the run first checks whether the project
  already failed before it started, and only then bisects the fix commits to the one to revert.
- `/essentials:slice-check` ends its report by naming the command that owns each open finding: `--fix-manifests`,
  `/essentials:slice-enrich`, `/essentials:upgrade`, `--fix-source`, or a change request through
  `essentials-change`. When you decide to live with a finding, it prints the `slice-check-accepted.yaml` entry
  to paste, with your reason and review date; it still never writes that file. `--fix-manifests` now refuses a
  dirty working tree, as the reconciliation procedure always required.
- Gate 7 (one event variant per file, §R3) is now checked by `slice-source.py` instead of by eye: a file in
  `events/` with two or more event types is a Blocking `7 variants per file` finding, listing each type and
  whether it is nested. `--fix-source` splits such a file only when every type is top-level. A nested variant
  (`OrderEvent$OrderPlaced`) is reported and never moved, because the event store saved each event under that
  class name, and moving the class would leave every stored event of that type unreadable.
- `/essentials:review` lists every gate `slice-source.py` covers when the script cannot run (gates 8 and 11(c)
  went missing).
- `/essentials:intro` points newcomers at the new plain-language glossary, `docs/concepts.md` in the Essentials
  repository. It explains event, command, decider, projection, aggregate, slice, CQRS, bounded context and the
  plugin's own terms (slice law, write styles, S1-S11, ESS ids). `LLM.md` links it too, so the bundled
  `references/llm/LLM.md` carries the link.
- `/essentials:init`'s final report suggests the easiest first step: describe a feature in plain words and let
  `essentials-change` scaffold the slice, then a first sequence (a command slice, a view slice over what it
  records, run, call both endpoints). Before, it named only `/essentials:add-slice`, which asks for a slice kind
  and a bounded context before a newcomer knows what those are.
- `LLM.md` says what the event store's guarantees mean for a handler (views lag the append, delivery is at least
  once, so handlers must be idempotent) and names a starting write style: a decider, as the plugin scaffolds.
- Contradictions fixed: one language-detection rule; `essentials-change` tells an Essentials project that is not
  on the slice law so instead of staying silent; § 5.4 finds a new event's view consumers through `who-reacts`;
  the translation skill names DurableQueues and the Inbox correctly.
- Smaller context: `slice-check` loads the law scoped to the project instead of the whole law, the schema and the
  manifest guide (about 200 KB before the first gate, down to well under half), its gate table moved to
  `references/slice/slice-check-gates.md` (anchors kept); `review` reads only the traps sections in scope (about
  9 KB instead of 45 KB); the lint-gate material shared by `init` and `upgrade` moved to
  `references/init-assets/lint-gate.md`; the slice-map data contract moved to
  `references/slice/slice-map-contract.md`; the view and command skills load lane-specific material only for the
  active lane.

## 0.60.1-11 — targets Essentials 0.60.1

- **Tracing and queue metrics interceptors** — the spring-boot-starter-modules reference says the durable-queue and
  event-store tracing interceptors are registered when a Micrometer `Tracer`, `Propagator` and `ObservationRegistry` are
  present, and `DurableQueuesMicrometerInterceptor` whenever a `MeterRegistry` is, each with an opt-out switch
  (`essentials.durable-queues.tracing-enabled`, `essentials.durable-queues.queue-metrics-enabled`,
  `essentials.eventstore.tracing-enabled`), instead of only with `management.tracing.enabled=true`, which Spring Boot 4
  no longer reads. No skill, rule or script changed.

## 0.60.1-10 — targets Essentials 0.60.1

- **Event processor retry default** — the postgresql-event-store reference no longer says the default retry budget of
  an `EventProcessor` or `ViewEventProcessor` outlasts a failover: the default stays about 10 s (20 redeliveries, 200 ms
  growing ×1.1 to 3 s), and `FailoverRedeliveryPolicy` is an opt-in override of `getInboxRedeliveryPolicy()` /
  `getDurableQueueRedeliveryPolicy()` for a processor whose handler waits for another processor's work. Corrects the
  0.60.1-2 entry. No skill, rule or script changed.

## 0.60.1-9 — targets Essentials 0.60.1

- **Release documents moved** — the Essentials repository now keeps its release notes and migration guides under
  `docs/releases/` and its design documents under `docs/design/`. `migration-plan.py` cites them at their new paths
  and still links to the path each file has at the cited release tag; the bundled references link to the tagged
  paths the same way. No skill, rule or command changed.
- **Failed-batch replay on an I/O failure** — the postgresql-event-store reference says that when the one-event-per-unit-of-work
  replay of a skipped batch fails with an I/O or connection error, the subscription stops at the batch and forwards
  all of it again once resumed, instead of skipping it. No skill, rule or script changed.
- **Closing-books refusal** — the eventsourced-aggregates reference warns that a `ClosingBooksGenerationMovedException`
  from a guarded closing-books method leaves the unit of work rollback-only: catch it outside the unit of work, reload
  and retry in a new one. No skill, rule or script changed.
- **Failed-batch hand-off policy** — the postgresql-event-store reference describes the overload
  `BatchedPersistedEventHandler#handOffFailedBatch(events, failure, subscriptionErrorPolicy)`, which the batched
  subscriber calls with the policy that gave up on the batch and which by default delegates to the two-argument one.
  An `EventProcessor` reads whether that policy skips from it, whichever `EventStoreSubscriptionManager` built the
  subscription, so the reference no longer lists a manager other than `DefaultEventStoreSubscriptionManager` as a case
  where a failed batch is skipped whole. It also names the methods `ViewEventProcessor` uses: `handOffFailedEvent` and
  the two-argument `handOffFailedBatch`. No skill, rule or script changed.
- **Declared aggregate policies take precedence** — the eventsourced-aggregates reference says that with the Spring
  Boot starter's default policy registries the annotation on a declared aggregate class wins over an explicit
  `register(...)` or a policy `BeanPostProcessor` registration of the same class, whichever came first, and that an
  application-supplied policy registry decides this itself. No skill, rule or script changed.
- **MongoDB starter fenced-lock defaults** — the spring-boot-starter-modules reference gives the MongoDB starter's
  `essentials.fenced-lock-manager.lock-time-out` default as `15s` and `lock-confirmation-interval` as `4s`, the values
  in that starter's `EssentialsComponentsProperties`; it said `12s` and `5s`. No skill, rule or script changed.
- **What `awaitProcessed` waits for** — the postgresql-event-store reference states the bounded wait as the processors
  implement it: checks every 25 ms, the deadline compared between checks (so a call can overrun its timeout by the
  check in progress), `awaitProcessedAsync`'s timeout counted from subscription, `AwaitProcessedTimeoutException` on
  timeout, `IllegalArgumentException` for a negative timeout or a `null` argument. It no longer says an exclusive
  `EventProcessor` subscription held by another instance is read from its last saved resume point: one that never held
  the lock in this JVM has no resume point and times out; only one that held it and lost it reads the saved one. No
  skill, rule or script changed.
- **Markdown lint** — blank lines added around a heading and two lists in the eventsourced-aggregates,
  postgresql-event-store and traps references. Formatting only; no content, skill, rule or script changed.

## 0.60.1-8 — targets Essentials 0.60.1

- **Guarded closing-books rollovers** — the eventsourced-aggregates reference describes
  `ClosingBooksLogicalAggregateRepository.closeAndOpenNextGenerationGuarded(id, currentAggregate, hint, factory)` and
  the coordinator's guarded `closeAndOpenNextGeneration(AggregateGeneration)` and
  `evaluatePolicy(AggregateGeneration loadedFrom, …)`, which throw `ClosingBooksGenerationMovedException`, closing
  nothing, when the aggregate's generation is no longer the open one, and says the unguarded
  `closeAndOpenNextGeneration` closes whichever generation is open under the generation lock. No skill, rule or script
  changed.

## 0.60.1-7 — targets Essentials 0.60.1

- **Default inbox retry budget** — the postgresql-event-store reference says the queue's
  `maxUnservedAfterInstanceLoss()` is twice the `message-handling-timeout` on `PostgresqlDurableQueues`, since the
  stuck-message reset runs at most once per timeout, so the default budget is about 5 minutes with the PostgreSQL
  starter's defaults; it said about 3 minutes. No skill, rule or script changed.

## 0.60.1-6 — targets Essentials 0.60.1

- **Business-calendar period source** — the eventsourced-aggregates reference says a business calendar with a boundary
  other than `END_OF_DAY` fails `build()` and startup validation except boundary `NONE` under a policy other than
  `TIME_BOUNDARY`/`EVENT_COUNT_OR_TIME_BOUNDARY`, where the calendar is never read, so such an aggregate may inherit a
  global `period-source=business-calendar`; it said every boundary other than `END_OF_DAY` failed.
  No skill, rule or script changed.

## 0.60.1-5 — targets Essentials 0.60.1

- **Closing-books scheduled scan** — the eventsourced-aggregates reference says the scan calls the aggregate loader
  inside the generation lock and the rollover's unit of work, from the generation it decides on: the rollover's
  `context.aggregate()` belongs to `context.currentGeneration()` and may be mutated, and a closing event recorded on
  it is persisted with the rollover when the loader's repository joins the unit of work, as a
  `StatefulAggregateRepository` does. A generation rolled or closed after the scan read it is left alone.
  No skill, rule or script changed.

## 0.60.1-4 — targets Essentials 0.60.1

- **Shard-owned `leaseTtl`** — the shard-owned reference's settings table says `leaseTtl` is how long after its
  owner dies without releasing a shard becomes takeable, and that a survivor takes it on its next heartbeat tick,
  so it stays unserved for up to `leaseTtl` plus one heartbeat interval; it said the shard stayed unserved for
  `leaseTtl`. No skill, rule or script changed.

## 0.60.1-3 — targets Essentials 0.60.1

- **`Money` JSON** — the types-jackson and types-integrations references show `Money`'s `amount` as a JSON number
  (`{"amount":99.99,"currency":"USD"}`), which is what the serializer writes; they showed it quoted. The
  types-jackson reference says `MoneyDeserializer` keeps the amount at the scale it was written with, also reads a
  quoted number, needs both properties in any order and ignores other properties.
  No skill, rule or script changed.

## 0.60.1-2 — targets Essentials 0.60.1

- **`PartitionedViewEventProcessor` and the partitioned reset** — the event-store reference describes the view
  counterpart of `PartitionedEventProcessor` and that both partitioned processors reset only while stopped on every
  instance (trap `ESS-137`), with reset methods that are `final`: a subclass acts on a reset by overriding
  `onSubscriptionsReset`. `slice-check`, `slice-map` and enrichment recognise `PartitionedEventProcessor` and
  `PartitionedViewEventProcessor` as event processors; a slice built on one was not counted as a processor before.
  The reference also describes the partitioned view's opt-in to forward event payloads instead of references, and
  that switching a `ViewEventProcessor` to it needs its queue drained first: the queue key changes, so a left-over
  redelivery or dead letter is applied out of order.
- **Framework docs for the next Essentials release** — the shard-owned reference describes elastic pump
  connections, waking owners after commit instead of `NOTIFY` in the enqueue transaction, pumps that visit
  only owners that signalled or came due, and one horizon probe per pass; the event-store reference the
  `EventProcessor` batched forward; the foundation reference `JSONSerializer.readProperties` and
  `resolveClass`. The `InboxConfig.builder()` examples compile: that builder's methods take no `set` prefix.
  The event-store reference describes `PartitionedEventProcessor` (handlers on every instance, on a queue that keeps
  key order across instances) and the start-up refusal of competing inbox consumers on a per-node queue, and that a
  processor's default retry budget now outlasts a failover (`FailoverRedeliveryPolicy`).
  The shard-owned reference's `holeExpiry` row says a message committed after it is delivered late by the head
  sweep, no longer that it may be lost.
  The foundation reference describes opt-in lock spreading (`essentials.fenced-lock-manager.spread-locks`), its
  rate-limited rebalancing (`spread-locks-rebalance-interval`) and their costs.
  The reactive reference says `AnnotatedCommandHandler` logs a rethrown handler failure at DEBUG, not ERROR.
  The foundation reference describes `IdentifiedByKeyAndOrder`; the shard-owned reference `enqueueIfAbsent`.
  No skill, rule or script changed.

## 0.60.1-1 — targets Essentials 0.60.1

Field feedback from running `/essentials:slice-check` and `/essentials:upgrade` on a real 27-context project.

- **Findings are graded by consequence.** An §R4 import is **Blocking** only when the imported thing can
  change state or decide (a decider, evolver or state, a handler, a processor, a write repository, a
  routing marker, an endpoint); a read-only one (a record, a config record, a catalogue, a pure function) is
  **Should-fix**. Every finding also names its **impact** — wrong today, wrong on the next caller,
  structure/coupling, documentation — and the report sorts by severity, then impact
  (`rules/slice-design.md` § Reporting severities).
- **Gate 8 runs in `slice-source.py`**, not by hand: `8(a)`/`8(b) slice import`, `8(c) bc-private import`,
  `8(d) command in domain`. Imports resolve to source directories, so application-level packages beside
  the bounded contexts (a root `config/`, a shared kernel) are never reported as contexts, and the two
  sanctioned uses (constructing a command for the bus, naming an `AggregateType` constant) are exempt.
- **New source facts and gates.** `writeSites` lists every mutating call on an entity's write repository,
  `DocumentDbRepository` fields included, with the caller's slice and role; gate 15(a) and the new gate 19
  start from it. `11(c) undeclared write` (Should-fix) reports a slice writing an entity its manifest does
  not list under `writes`, so the maps stop missing it. `14 lane without write model` (Should-fix) reports
  a declared lane in a context with no write model.
- **Accepted deviations.** A project may keep `slice-check-accepted.yaml` at its root (gate, match, reason,
  accepted, review-by). `slice-source.py` moves matching findings to `accepted`, and lists expired entries and
  entries that match nothing. `slice-check` applies the same file to the findings it judges, and reports
  them in an `Accepted` block. The plugin never writes the file.
- **`slice-source.py --fail-on blocking|should-fix|advisory`** (default `advisory`, any finding exits 1, as
  before) lets CI gate on a severity. `--today` pins the date the acceptance record is checked against.
- **Law additions:** application-level packages are out of scope; code-defined reference data belongs in
  `types/` (data loaded at startup is a published read seam); § Changing another bounded context's state
  (send the owner's command or publish an event, never a state-changing port); § Side effects after a state
  change (the dual write, with the per-lane outbox); and a `DocumentDbRepository` paragraph on the
  service-entity read side, where getters read by views are expected and the finder rule still bites.
- **Gate texts that did not fit real code:** gate 17's Blocking marker row applies only to commands a
  decider handles (a plain `AnnotatedCommandHandler` command routes by type); a marker with documented audit
  fields is Advisory; gate 15(a) exempts an idempotent startup seed (Advisory when documented, Should-fix
  when not); gate 11(a) treats `serves` as query names, as `manifest-guide.md` defines them; a handler
  checking a precondition the entity method does not guard is a Should-fix, impact *wrong on the next
  caller*. New gate 19 (Should-fix) reports an external call in the same flow as a state change.
- **`/essentials:upgrade`.** A hook counts as active only when it is wired and executable (the hook git
  actually runs, and the project hook). A self-test stages a broken manifest in a temporary index and checks
  that the hook fails. When `.git/hooks` holds other tools' hooks, upgrade recommends the forwarder instead of
  `core.hooksPath`. A devcontainer gets the activation line for its post-create script. Upgrade also checks
  that CI runs `slice-lint`, since CI is the gate nobody can bypass. A release move that crosses into 0.60.1
  lists the views that will log the new unhandled-event-types WARN (`unhandledVariants`), before the move.
- The slice-law view budget is raised to fit the new sections (`scripts/slice-law.py`).

## 0.60.1 — targets Essentials 0.60.1

- **`/essentials:slice-map-html` — the Slice Atlas.** A new command writes one self-contained page
  (no server, no CDN, opens from `file://`) that shows the whole slice architecture from the manifests,
  computed entirely by scripts — no model tokens go into the drawing. Five lenses:
  - **Atlas** — semantic zoom from bounded contexts, to journeys linked by events, to a classic Event
    Modeling board per journey (trigger, command and view, and one event lane per stream), with each
    slice's given / when / then scenarios at the deepest zoom, or its invariants and test kinds when it
    declares none.
  - **Diff** — what changed against a baseline: on a feature branch the merge base with the default
    branch, or `--diff <ref>`. Added, removed and changed slices, edges and messages, and the issues the
    change introduced or fixed.
  - **Lineage** — pick a field and see every command, event and read model that carries it; a
    read-model column no inbound event supplies is flagged.
  - **Coupling matrix** — slices against the aggregates and read models they write, own and read,
    with cross-context coupling off the diagonal, and a context × context event matrix.
  - **Metro map** — each journey a coloured line, shared slices as interchanges.

  Every lens shares an issues dock that flies to the issue and marks it, search, a detail card (manifest,
  payloads, read-model table, scenarios, the slice's `CLAUDE.md`), and the whole view in the URL hash, so
  a link in a PR comment reopens it. Light and dark follow the system with a toggle, in the Trustworks
  palette. A map with unparsed manifests is still written — each one a red error card under an
  "incomplete" banner — and exits 1. The page is built by the new `slice-index.py atlas`, which CI can run
  directly (`--before-map` takes a cached baseline map).
- **`/essentials:slice-map --html` is retired**: given the flag, slice-map says the page moved and runs
  `/essentials:slice-map-html` with the same path. `--md` stays, and `slice-index.py html` keeps its
  page and its refusal to write an incomplete map.
- **Manifest schema 1.4: optional `flow:` and `scenarios:`.** `flow:` names the journey (or journeys) a
  slice serves; a slice without one is grouped by cause and effect. `scenarios:` is the slice's
  specification by example — given / when / then over the slice's own messages, ending in emitted
  messages, an error (`{ error, message }`), `{ nothing: true }` or a view's read-model rows — with an
  optional `test:` naming the test that runs it. New slice-lint gate `1(d) scenario` checks that a
  scenario names only messages its own manifest declares. Both fields are human- or generator-owned:
  `/essentials:slice-check --fix-manifests` never writes them. A project's schema copy older than 1.4
  rejects them, so a generator checks the copy first and otherwise sends the user to
  `/essentials:upgrade` (`manifest-guide.md` §3).
- **Schema 1.4: `x-` extension keys on every object, and a version gate for unknown keys.** A key
  starting with `x-` is valid on the root and on every mapping a manifest holds — endpoint, projection,
  schedule, seam, scenario, step, `then` — at any `schemaVersion`; before, nested `x-` keys failed. The
  schema declares the version it implements (`x-manifestVersion`). Any other unknown key fails gate 1(b)
  on a manifest stamped at or below it, as before, and is tolerated on one stamped with a newer `1.x`:
  slice-lint prints it as a note (`notes` in `--json`) and exits 0. The projection near-synonyms
  `subscribesTo`, `handles`, `table` and `kind` are the exception and fail at every stamp, so a stamp
  written ahead of the project's schema copy cannot switch that guard off. The gate is in the schema
  itself, so any JSON Schema 2020-12 validator agrees. Unknown-key findings name the key (`endpoints/0:
  unknown key 'rateLimit'`), and the unknown-root-key hint, which never fired, now does. The Slice Atlas
  no longer annotates `x-` keys in scenarios as unknown.
- **Schema 1.4: optional `requirements`** — the requirement ids a slice implements, as the project's
  requirement source names them (`requirements: [REQ-ORDERS-12]`). The schema checks the shape only (a
  non-empty list of distinct, non-empty strings); a toolchain that keeps a requirement trace checks the ids.
  Human- or generator-owned like `flow`: no slice skill writes it, `/essentials:slice-enrich` never proposes
  it, and a manifest carrying it is stamped `"1.4"`. A generator now checks the project's schema copy for an
  `x-manifestVersion` of `"1.4"` or later, rather than for a `scenarios` property, before writing `flow`,
  `scenarios` or `requirements`. A slice-lint note on a copy without `x-manifestVersion` names "the
  project's schema copy" rather than reading "schema this copy's".
- **An integration contract for another plugin's agent: `capabilities.json` and `references/sdd-contract.md`.**
  A static `capabilities.json` at the plugin root (`contractVersion` 1) lists what another plugin may drive
  without a person answering questions; sdd reads it with `jq` before handing over. It advertises
  `init.preset`, `slice.render.agent` (interface 1), `slice.render.tests-none`, `slice.render.manifest`,
  `slice.render.report` and `schema.sdd-keys`. `tests/scripts/test_capabilities.py` checks each value
  against the code. The marks a rendered project carries (the `CLAUDE.md` stamp, the rules pointer, the
  slice layout, …) are now a documented contract too. Run by hand, every command behaves as before.
- **`/essentials:init --preset <file> --report <file>`.** The preset answers any of the ten answer keys,
  plus `targetMode`/`targetDir`, up front. A bad value is asked as if it were absent and an unknown key is
  ignored; the report lists both. The JSON report says what was rendered, or where the command stopped.
  The new `scripts/init-report.py` validates the preset with `init-render.py`'s own checks and writes the
  report.
- **`render-slice.py render` is a versioned interface (1)**, with three additions:
  - `--tests none` writes no stub tests and stamps the manifest's `tests:` block `present: false`.
  - `--manifest <slice.yaml>` renders from a manifest someone wrote before any code. Its identity must
    agree with the flags, and its contracts supply the inputs `--set` did not. The slice directory (and,
    with `--new-bc`, the BC directory) may already hold orientation files, and every `CLAUDE.md` there is
    kept. The manifest is merged block by block: the derived keys are rewritten, and `flow`, `scenarios`,
    `requirements`, `summary`, `x-*` and every other key the render does not own keep their exact bytes.
  - The `--json` report adds `interface`, `reportVersion`, `essentialsVersion`, `tier`, `slice`, `tests`,
    `inputSources`, `files` with roles, `kept`, `manifest`, `behaviours` (what the rendered code already
    does, from the new `references/slice/templates/behaviours.json`) and `stubTests` (every stub test,
    with the behaviours it covers).

  New golden `tests/slice-golden/kotlin-decider-manifest` renders and compiles an sdd-style plan.
- **Fixed: a render that failed part-way left files behind.** `render-slice.py` exited 2, documented as
  "writes nothing", even when a write or a `--wire` edit failed after earlier files were written. Every write
  and edit now goes through a transaction, which is undone on any failure, crashes included.
- **Fixed: a service-entity command slice's endpoint always failed.** The `command_service_entity` API
  (Java and Kotlin) sent its command with a freshly generated `<Aggregate>Id.random()`, but the handler
  loads an existing entity by that id, so every POST to a newly scaffolded slice ended in
  `No <Entity> …` (a 500). The request now carries the id of the entity to change (`<aggregate>Id` in the body),
  the endpoint keeps its `POST <apiPath>` route, and the manifest is unchanged. A slice scaffolded
  before keeps the old body: give its request the id field by hand.
- **Fixed: every command of a service-entity command slice failed with a `NullPointerException`.** The
  handler template (Java and Kotlin) was `@Transactional`, so Spring proxied it, and the `CommandBus` called
  the final `AnnotatedCommandHandler.handle` on the uninitialised proxy. The annotation is gone: the bus
  already runs the handler inside a unit of work that is a Spring-managed transaction, and a behaviour check
  now shows it: a publish that fails after the save rolls the save back. A slice scaffolded before keeps the
  annotation: delete `@Transactional` and its import from the handler by hand.
- **`behaviours.json` statuses are tested.** Every `implemented` behaviour now has an integration test
  under `tests/slice-compile/behaviours/` that the CI slices build runs against the rendered, untouched
  skeleton, and `test_behaviours_catalog.py` fails an `implemented` entry without one. It also fails a
  golden composition that renders an `implemented` behaviour without running its test, unless
  `tests/slice-compile/overlay.py` exempts it with the reason: the `--manifest` render sdd drives
  (`kotlin-decider-manifest`) now runs its own checks, and only the two-bounded-context compositions,
  which run a boot check, are exempt. Five Kotlin entries the tests showed false are `placeholder` now,
  so sdd's test author writes failing tests for them:
  `automation.records-progress` and `automation.idempotent-redelivery` (the placeholder `Any()` command
  throws before the TodoList is saved), and the service-entity view's `view.query-endpoint`,
  `view.query-by-id` and `view.strongly-consistent-read` (the closed projection cannot build an entity
  whose constructor takes a property the view does not select, the scaffold's own entity included).
- **Rendering into an existing bounded context reads its names.** `AggregateType`, `Aggregates`,
  `Aggregate` and `Entity` come from the BC's scaffold when they are not passed and it names exactly one
  of each; before, the render refused with "no value for AggregateType". A new BC still needs them passed.
- `/essentials:slice-map`'s closed list of checks gains the completeness rule (a read-model column no
  inbound event carries) and the scenario and adoption checks (a `given` event nothing publishes, an
  unknown field, a `test:` that resolves to no test, a malformed scenario, no `flow:`, no scenarios). All
  are `info`/`warn` annotations: still no R1–R5 gates and no severities. The map JSON gains
  `slices[].flows`, `scenarios`, `schedule` and `doc`, and `processes`, `issues` and `lineage`
  (`commands/slice-map.md` §6).
- `slice-source.py --json` gains a top-level `tests` key — the test classes under the project's test
  source roots with their JUnit 5 test methods and `@DisplayName`s — which resolves a scenario's `test:`.
  An unreadable test file is listed under `unparsed`, so the facts mode can now exit 3 on test source
  alone.
- `render-check.py` also renders the Atlas pages: each lens mounts with no console error, an issue
  focuses its target, a deep link restores the view, a broken manifest is an error card.
- **Atlas boards and previews.** Board cards use the classic Event Modeling colours, blue for commands,
  orange for events and green for views, tuned to the Trustworks palette in both themes. A card names its
  fields, columns or endpoints, ending in "+N fields" when they do not fit. A command dispatched from
  another journey is drawn once, where it is handled, not as a second card. Hovering a card, context,
  process or scenario shows a compact form of the detail pane. Double-clicking a Metro station (or
  Shift+Enter) opens it in the Atlas lens. A Matrix context band too small for its name turns rather
  than cutting it: row bands lie across, and a narrow column band stands up. The Matrix headers grow
  to fit a long slice or target name, up to a cap; past it the tooltip has the whole name.
- **Copy fix prompt.** The issues dock copies a prompt for all, error, warning or info issues, grouped
  by the command that fixes them: `/essentials:slice-check <bc> --fix-manifests` for manifest repairs,
  `/essentials:slice-check <bc>` for what needs an audit, and `/essentials:slice-enrich --bc <bc>` for
  the absent `flow` and scenarios. Each issue in the map JSON gains `fix: {route, bc}`. Where the
  clipboard is blocked, the prompt opens in a dialog to copy by hand.
- **One Atlas page per application.** On a folder holding several applications, each with its own build
  file, `slice-index.py atlas` stops (exit 2) and names them, because slice ids are only unique within
  one application. `--per-app DIR` writes one page per application plus an `index.html`; `map --per-app`
  and `--before-map-dir` do the same for CI baselines. `slice-index.py apps` lists the applications.
- **`/essentials:slice-enrich`.** Catches older `slice.yaml` manifests up on `flow`, `scenarios`,
  `summary`, `invariants`, `tier`, projection `consistency`, `featureFlag` and translation `maps`. The new
  `scripts/slice-enrich.py propose` finds the evidence: journeys from cause and effect, scenarios from
  `GivenWhenThenScenario` tests, invariants from guard messages, summaries from Javadoc and KDoc, and
  `@ConditionalOnProperty`. The model drafts only from that evidence and the user accepts per journey and
  per slice. `slice-enrich.py apply` then writes only absent fields, keeping every other byte, and stamps
  schema 1.4 when it writes `flow` or `scenarios`. It refuses a field that became present, and a result
  that adds a schema error. `--dry-run` writes nothing.
- **The manifest reconciliation law** (`references/slice/manifest-reconciliation.md` §1): an absent
  human-owned field may be drafted from evidence and written once a person accepts it, never over a
  value. `--fix-manifests` still writes none of them. `commands/slice-check.md` Step 4 now states how a
  bounded context's `tier` is resolved, which `--adopt-tier` and slice-enrich share. `manifest-guide.md`
  §3 documents the `featureFlag` shape `{ property, havingValue, matchIfMissing }`.
- **Docs: repeatable index and column changes in your own schema contributor.** `LLM-foundation.md`
  § Database Schema Harness and the new trap `ESS-128`: `CREATE INDEX IF NOT EXISTS` and
  `ADD COLUMN IF NOT EXISTS` lock their table even when the index or column exists, so every start of
  another instance stalls the writers and can deadlock with them. Wrap them with
  `PostgresqlSchemaStatements` (Essentials' next release).
- **Fixed:** `LLM-eventsourced-aggregates.md` and the Java command test template showed
  `.thenThrows(...)`, which `GivenWhenThenScenario` does not have. They now use
  `thenFailsWithExceptionType(...)`.
- **Fixed:** `slice-source.py` missed a command sent through a getter's bus, `getCommandBus().send(...)`,
  the form an `EventProcessor` uses, so such an automation showed no `dispatches`.
- **Fixed:** `slice-source.py` missed a command forwarded through an `Inbox`:
  `addMessageReceived(cmd)` now counts as a dispatch when the same file creates that inbox with
  `getOrCreateInbox(config, commandBus)`, the overload that sends what the inbox receives to the bus; an
  inbox created elsewhere is listed as unresolved. Gate 11(b) also holds an inbound translation's
  `@KafkaListener`, `@RabbitListener` and `@JmsListener` payload types, or their concrete subtypes, to
  its `consumes`.
- **Docs:** `LLM-immutable-jackson.md`, `LLM-types-jackson.md` and `ESS-023` in `LLM-traps.md` now say
  the Essentials mappers hide `is`-getters as well as getters and setters, and read a missing primitive
  as its default, matching the framework fix in the next Essentials release.
- **Fixed: generated projects lacked objenesis.** `immutable-jackson3` declares it `provided`, so the
  application must, and S2.1 did not list it: a project from `/essentials:init` started and wrote,
  then failed its first read of an event, queue message or document with `NoClassDefFoundError`. S2.1
  now lists `org.objenesis:objenesis`, the generated backend POM declares it at `objenesis.version`, and
  `stack-lint` reports a project without it as `s2.1-objenesis` (Blocking).
- **Docs for the next Essentials release (0.60.1).** The LLM docs describe the 0.60.1 fixes and additions,
  each labelled "since 0.60.1": `awaitProcessed` and `AppendedEvents` for integration tests, `@IgnoresEventTypes`
  and the unhandled-event-type WARN on views, the startup report, the wire-format check and removed-property
  errors, the `MultiTableChangeListener` builder, the enqueue-outside-a-unit-of-work guard, redelivery-policy
  warnings, shard-owned ordering across a handover, `hostname:pid` lock-manager and shard-owned ids, the
  document DB fixes (unchecked `OptimisticLockingException`, private `@Id`, `getById`, reserved words), and the
  empty `LongRange`. `LLM-traps.md` gains `ESS-124` (per-instance fenced-lock ownership) and `ESS-125`
  (a view skipping an event type).
- **More docs for Essentials 0.60.1.** The LLM docs and the view-slice skill cover where a processor
  subscription starts, stable processor names across instances, what a failing processor handler must do,
  testing asynchronous projections with `awaitProcessed`, snapshot support per aggregate pattern, the three decider
  families, what a throwing command handler does to the UnitOfWork (including the 0.60.1 `sendAndDontWait`
  rollback) and why its exception arrives wrapped, the UnitOfWork usage rule, hand-opened Jdbi handles, the two
  lock-ownership predicates, the document-DB constructor rule and version contract, blocking starters under
  WebFlux, omitted primitives in request bodies, and hand-built `WebTestClient`s. Wrong examples are fixed: the
  protected `releaseLock(lock)` and a `SendCommandException` constructor that does not exist. `LLM-traps.md`
  gains `ESS-126` (catching a command handler's exception inside `@Transactional` commits its writes) and
  `ESS-127` (a processor handler that catches and logs loses the event).
- **Docs follow three framework changes for Essentials 0.60.1.** `AppendedEvents` now lives in
  `postgresql-event-store` (`dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`) and records
  every append, not only an `EventStreamDecider`'s; the view-slice skill's testing guidance names the new import.
  `CommandBus` lists its handlers and warns about a command type handled twice (`LLM-reactive.md`). The startup report
  is now the run report, `EssentialsRunReport`: runtime findings, a periodic block of new ones
  (`essentials.run-report.new-findings-interval`) and the complete report on shutdown.
- **Fixed: `/essentials:slice-enrich` suggested a hand edit for a value `apply` refused.** When `apply` refuses a
  `consistency` on a projection written as a flow mapping, the report now gives the refusal as worded and no
  workaround; before, it could tell the user to add the value by hand or rewrite the projection in block style.
- **Eval graders name the trap's line.** A must-not-find grader generated by `evals/build.py` now names the line and
  anchor of the trap, not only its file, so a correct finding drawn from another line of the same file no longer fails
  it (`slice-enrich-library` went from split votes to 1.00 over three runs). The enrich, multi-lane and review
  service-entity trap descriptions are tightened to match. The review service-entity case now expects the two
  checks stack-lint itself reports as not run on that fixture (`s1-boot-line`, the frontend checks) under "Not run",
  and tolerates `setShipped` named inside the `setCancelled` row, where the new guard makes it a second bypass.
- **Docs follow the durable-queue changes for Essentials 0.60.1** (`LLM-postgresql-queue.md`,
  `LLM-postgresql-queue-shard-owned.md`). A handled message is acknowledged inside the handler's transaction, and a
  failing acknowledgement is classified like a handler exception; a builder-made `PostgresqlDurableQueues` is wired
  like the starter, with its own change listener, and is `AutoCloseable`; the polling-optimizer defaults and due-time
  polling; stale statistics on a draining queue table; the ordered-claim statement switch, its threshold and the
  timeout a probe of the other statement runs under; handlers that hold a connection. Shard-owned: attempt counts
  survive a change of owner, a requested redelivery is not an attempt, and a WARN names
  `essentials.shard-owned-queue.instance-id` when two live processes share an id; `Subscription.unsubscribe()` ends a
  subscription, and so does `close()` now, which calls it, where `stop()` keeps it registered for the queue's
  `start()`, so consuming anew needs an unsubscribe or a close first; the queue's `isStarted()` reads whether the
  queue is marked started, not whether a subscription runs, so a manager that stops only what reports itself started
  (`DefaultLifecycleManager`) skips a partly started queue; a stop that finds an ordered key still in its handler past
  `shedGrace` keeps that unit, and the subscription's instance id, until that handler has returned and the unit has
  been handed back (its acknowledgement flushed, its lease released, so its next owner charges no attempt and
  delivers nothing again), or for another instance until the lease TTL runs out; an operator can release such a
  unit sooner on the instance that kept it, with `MessageQueue.releaseKeptOrderedUnit(instanceId, unit)` or the
  admin API's `POST /shard-owned-queues/{queueName}/ordered-units/{unit}/release-kept?instanceId=…`, naming the
  instance id the kept-unit WARN printed - only a unit a subscription under that id kept is released - accepting that
  the messages still in a handler are delivered again, possibly beside those handlers; nothing forwards the request to
  another process, so behind a load balancer send it to the process that kept the unit, at its own address (a pod
  address, `kubectl port-forward`), and the answer's `answeredBy`, the instance ids of the process that answered, shows
  whether it got there; and a new Gotcha lists what a `QueueObserver` calling the queue back from
  `shardOwnershipChanged` gets - a `consume()` from a release a stop tells, or from one a failed start tells while it
  stops the lanes it had started, returns a subscription
  registered but not started, now with a WARN; a `Subscription.start()` there starts neither lane and WARNs, even with
  both lanes running, and a queue `start()` starts nothing and WARNs, bar one case: finding the queue marked started
  while a failed `consume()` or `Subscription.start()` stops its lanes, it returns at once, as that call leaves the
  queue started. `ShardOwnerSettings` is built with `ShardOwnerSettings.builder()`, which starts from `defaults()`, or
  `settings.toBuilder()`, which starts from existing settings, so only the settings that differ are named.
  MongoDB (`LLM-springdata-mongo-queue.md`): due-time polling, and the backoff defaults stated correctly (50% of the
  polling interval per empty poll, capped at 20× the polling interval).
- **Docs: the shard-owned queue's `stuckHandlerTimeout` for Essentials 0.60.1** (`LLM-postgresql-queue-shard-owned.md`).
  A restarted queue, or the next `consume()` wanting the instance id, no longer takes back at once an ordered unit a
  stop kept for a key still in its handler: it waits for that handler up to `stuckHandlerTimeout` (default 15
  minutes, per queue, `essentials.shard-owned-queue.stuck-handler-timeout` and `stuck-handler-timeouts.<queue>`),
  then takes the unit over under a new fence, and that key may run in two handlers at once. A WARN once the handler
  outlasts `leaseTtl`, at most once a minute per unit, and `ShardOwnerMetrics.keptUnitsInHandler()`. An ordered
  unit released with a message still in a handler that has not returned - by a fair-share shed or a dead pump's
  hand-back past `stuckHandlerTimeout`, or on request with `MessageQueue.releaseKeptOrderedUnit` - charges that
  message an attempt before the release and dead-letters it at `maxAttempts`, so a message whose handler hangs on
  every delivery reaches the dead-letter table once the queue has stopped waiting for it `maxAttempts` times. The
  shed and the hand-back charge only a message in a handler longer than `stuckHandlerTimeout`, and release a younger
  one uncharged; a release on request charges every message in a handler. An
  unordered shard, released without waiting for its handlers - by a fair-share shed, a dead pump's hand-back or a
  `stop()` once `shedGrace` has run out - charges each message in a handler longer than `stuckHandlerTimeout` the same
  way and dead-letters it at `maxAttempts`; a message in a handler for less is released uncharged. A handler that
  returns before the charge has taken its message is left alone by it, and the `QueueObserver` is told of the
  charge's dead letters after its database statements, so `deliveryFailed` for a message may arrive before its
  `deadLettered`.
- **Docs: supported PostgreSQL is 15+.** `LLM.md` states the floor (the majors the PostgreSQL community still patches)
  and the fenced-lock and shard-owned docs point at it instead of the old 9.5+ and 13+.
- **Docs: `shared` helpers for Essentials 0.60.1** (`LLM-shared.md`). § Exceptions lists `ROOT_CAUSE_PREFIX`,
  `prependRootCauseSummary`, `forEachThenThrowFirst` and `forEachCollectingFailures`, with examples for stopping
  every part and undoing a failed start, and `addSuppressedOnce`, their add-each-failure-once rule on its own;
  § Locks documents `Locks.lockWarningOnce`, a lock wait, like `lock()`, that warns once `warnAfter` has passed
  without the lock instead of blocking silently, then waits in `lock()` itself, keeping a fair lock's queue order, and
  `Locks.tryLockDeferringPendingInterrupt`, a bounded wait that an interrupt pending on entry does not cut short.
- **Docs: the shard-owned schema contributor moved into the engine for Essentials 0.60.1**
  (`LLM-postgresql-queue-shard-owned.md`). `ShardOwnedSchemaContributor` is now
  `dk.trustworks.essentials.components.queue.shardowned.ShardOwnedSchemaContributor`; the adapter module's class of
  that name is deprecated and delegates to it.
- **Platform floors the Essentials build runs on, and a warning against Jackson 3.2.** `stack-pins.md` moves
  `spring-boot-starter-parent` 4.1.1 → 4.1.2, `kotlin.version` 2.4.20 → 2.4.21 and Maven 3.9.16 → 3.10.0, the
  versions the Essentials repository now builds and tests with, so `/essentials:init` renders them. Spring Boot
  4.1.2 manages Tomcat 11.0.27 and Netty 4.2.19.Final, which carry the CVE fixes (Tomcat CVE-2026-66299 among
  them) Essentials had overridden 4.1.1's managed versions for. `stack-lint` gains four checks, and
  `/essentials:upgrade` offers each finding on its own, never silently and never as part of the Essentials
  upgrade (Group D): `s1-boot-patch` (Advisory) — Spring Boot on the 4.1 line but below 4.1.2; `s1-kotlin-patch`
  (Advisory) — a Kotlin compiler at or above the 2.3 floor but below 2.4.21; `s11-maven-wrapper` (Advisory) — a
  Maven wrapper that downloads a Maven older than 3.10.0 (not run without a wrapper); `s3.1-jackson3-override`
  (Should-fix) — `jackson-bom.version`, the `tools.jackson:jackson-bom` import or a `tools.jackson` artifact
  overridden to Jackson 3.2 or newer. Jackson 3.2 reads a primitive record component absent from the document as
  `0`/`false` even with `FAIL_ON_NULL_FOR_PRIMITIVES` enabled, so `EssentialsObjectMappers.findWireFormatDeviations`
  stops reporting that drift, and Essentials 0.60.x is built and tested only on the Jackson 3.1.x Spring Boot
  manages; the fix is to remove the override. The stack contract states the floors (S1, S11) and the Jackson 3
  rule (S3.1), and `stack-pins.md` gains a non-pin `Jackson 3` row naming the managed minor, which the check reads.
  Each floor fires only below its pin, and never beside `s1-boot-line` or `s1-kotlin-compiler-floor`.
- **`/essentials:upgrade` now moves a project to the plugin's Essentials release, code included.** A
  project on an older release (`essentials.version` below the pin) gets a new Group D: the move is
  planned by the new `scripts/migration-plan.py` from the release's migration notes
  (`references/stack/migrations/0.50-to-0.60.json`), shown as a decision note — the pins it moves,
  marked Essentials or platform, the findings it closes, the code migrations and their risks, and the
  checklist of behaviour changes — and applied only after you approve it. The note is printed, or
  written to a path you choose (it offers `docs/adr/` when the project has one), and is the ADR. It
  moves `essentials.version` and only the platform pins the release requires, after one question
  (Move all / Stop / Show impact), on an `essentials-<version>` branch it creates, with a commit per
  step if you want one. Then it applies the stack-contract findings that hold only on the new release,
  the API migrations `review-scan.py --tree` finds, and the compile errors that remain — call site by
  call site, each confirmed, in slice source too but never structurally — verifying each step and
  gating the move on the project's full build (Docker required). Behaviour changes no compiler sees
  come back as a checklist with their `ESS` ids, never applied; workarounds the release makes
  removable are offered one at a time. A failing step is named, mapped to its symptom and offered for
  revert; the branch you started from is untouched. `--check` prints the whole plan and needs neither
  Docker nor a clean tree. Upgrade still never moves a pin the release does not require.
- **Upgrade detection for 0.50 → 0.60** — `review-scan.py --tree` scans a whole project (the
  empty-tree diff), with new signatures for the 0.60 compile breaks and removed keys, and new traps
  `ESS-119` to `ESS-123` in `LLM-traps.md` § Upgrading: `QueuedMessageCounts`' new components, the
  CDC `live-drain-stall-threshold` key, the Jackson 2 API renames, `useOrderedUnorderedQuery`, and the
  0.50 `forRemoval` constructors.
- **Standalone Next.js and Create React App frontends are judged correctly** — S8's standalone checks
  assumed Vite: they matched only `import.meta.env.VITE_API_BASE_URL` in a file named `custom-fetch.ts`
  and a hard-coded Orval output path, so a Next.js frontend doing exactly what S8 asks got findings
  whose fixes would break it. `stack-lint.py` now accepts any `import.meta.env.*` or `process.env.*`
  read that prefixes the request URL, finds the mutator and the generated paths from `orval.config.*`
  (reported as not run when that config is computed), reports the tooling it found
  (`facts.frontendTooling`) and names that tooling's variable in its fix text. S8 is worded for any
  tooling, with Vite as the example.
- **CORS origins bound with `@Value`** — `s8-standalone-cors-value` claimed "startup fails" for every
  such key; that holds only for a list. It stays Blocking for a YAML sequence or an indexed key (with a
  `:default`, it says the default is bound silently instead); a scalar, or a key no `application*` file
  sets, is now the Should-fix `s8-standalone-cors-value-scalar`.
- **`slice-lint.py` no longer passes when it validated nothing** — a run that could not import
  `jsonschema` and found nothing exits 2, as `/essentials:slice-check` already documented, instead of
  0. `--allow-skip-schema` accepts a parse-only pass explicitly; `--require-schema` is still accepted,
  as a no-op, so existing hooks and CI keep parsing.
- **Refreshing the lint gate no longer turns CI red unannounced** — `slice-lint.py --baseline <json>`
  reports only the findings a previous `--json` run did not. `/essentials:slice-check` gate 12 and
  `/essentials:upgrade` measure what a refreshed copy would add before offering it, say "the refresh
  adds N findings in `<files>`", and offer the manifest fixes first; a committed baseline also works as
  a CI ratchet. The gate-14 hint no longer suggests a `tier` value it cannot know: `cqrs-es` when the
  bounded context is event-sourced, otherwise remove `tier`.
- **The pre-commit hook works in a project below the repository root** — it assumed git root =
  project root, so in a nested project the hook never ran, and a missing script let commits through.
  It now finds its project from its own path, lints only manifests staged inside it, and **blocks**
  on findings, on a missing `scripts/slice-lint.py`, and when the linter exits 2. Contributors need
  `uv`, or `python3` with `pyyaml` and `jsonschema`; only a machine with neither `uv` nor `python3`
  still commits unchecked. `/essentials:init` activates it with a repository-relative `core.hooksPath`,
  or offers a forwarder line when another hook setup exists, and the project README gives every other
  clone the command. `/essentials:upgrade` reports a hook git never runs as installed but inactive and
  offers the same activation.
- **Leftovers of the forked-app OpenAPI pipeline are reported** — `s7-spec-generation` went silent once
  a test wrote the spec, so `springdoc-openapi-maven-plugin`, a start/stop execution or
  `application-openapi.*` left behind was never reported again. New Advisory checks
  `s7-forked-pipeline` and `s7-key-order` (`springdoc.writer-with-order-by-keys: true` missing), and
  `/essentials:upgrade` removes the residue as a checklist, warning to commit the spec's one-time
  reformat on its own.
- **The version stamp's format, named** — projects scaffolded before the plugin's first release carry
  `<!-- essentials-init: v<semver> -->`; `/essentials:upgrade` replaces it with
  `<!-- essentials-init: essentials <version> -->`, the Essentials release rather than a plugin
  version. Tooling that parses the stamp needs the new form; upgrade now names any file outside
  `CLAUDE.md` that mentions `essentials-init:` before it replaces the stamp.
- **Framework-knowledge block refresh** — `/essentials:upgrade` now compares the project
  `CLAUDE.md`'s framework-knowledge section with the plugin's and offers to replace that section alone
  when it differs, keeping the project's stamp; before, it only checked that the heading existed.

- **Pins Essentials 0.60.1.** `essentials.version` is `0.60.1` in `stack-pins.md`, so `/essentials:init` generates
  0.60.1 projects and `/essentials:upgrade` plans the move from 0.60.0 by the new
  `references/stack/migrations/0.60-to-0.60.json`: a compile step for the three 0.60.1 compile breaks, a review
  checklist of the behaviour changes that compile clean, and the `essentials.schema.mode=validate` re-`emit` before
  the first start. Six new traps back it, `ESS-131`–`ESS-136`, under "0.60.1 changes that compile and still bite".
- **S2.1's objenesis row** says what Essentials 0.60.1 does without objenesis — context startup fails, naming
  `org.objenesis:objenesis` — and keeps the 0.60.0 behaviour (the first read fails) for a project still on 0.60.0;
  the generated backend POM comment and `stack-lint`'s `s2.1-objenesis` message follow it.
- **The docs name two 0.60.1 additions they missed:** `DurableQueues.releaseUndeliveredMessage` in
  `LLM-foundation.md`'s `DurableQueues` API, and the `Root cause:` summary a shard-owned dead letter's error now starts
  with in `LLM-postgresql-queue-shard-owned.md` § Gotchas.

- **Commands work where the shell cannot write.** A sandbox that denies Bash every write (Claude Code 2.1.311's
  `claude plugin eval` does, and a read-only mount or an unwritable `TMPDIR` does the same) used to break the
  commands that hand one script's output to the next through a scratch file. `/essentials:review`, `slice-map`,
  `slice-map-html`, `slice-enrich`, `slice-check`, `init` and `upgrade` no longer write scratch files: script
  inputs go through a pipe, standard input (`-`) or process substitution, and `slice-map-html --diff` reads its
  baseline from `git archive` in memory when no temporary directory can be made (slices, edges and messages are
  compared; issues are not). Where `uv run` fails on a read-only cache, the commands run the scripts with
  `python3`, and `/essentials:doctor` reports that uv as `cache read-only → python3 fallback`, a warning rather
  than a stop.
- **Writers fail closed, and a verified fallback writes instead.** `render-slice.py render`,
  `slice-enrich.py apply`, `slice-index.py atlas`, `init-render.py` and `init-report.py write` check every target
  before their first write and exit 4 on a read-only filesystem or a denied write (EROFS/EACCES), writing nothing.
  - Slices: the kind skills then run `render --emit`, which prints every file's exact content (`--only <path>`
    prints one, and a re-run part-way accepts only existing files identical to its output), write each
    file verbatim with the Write tool, and the new read-only `render-slice.py verify`
    must match them byte for byte before the slice counts as rendered (`slice-authoring.md` §4b; capability
    `slice.render.emit`, `sdd-contract.md` §2.6). A rendered file is still never written freehand.
  - `/essentials:slice-enrich` does the same with `slice-enrich.py apply --emit` and `slice-enrich.py verify`,
    and gains the Write tool for that alone; the model still never edits a `slice.yaml` itself.
  - `/essentials:init` writes its `--report` the same way (`init-report.py write --emit` / `--verify`). A
    project directory the shell cannot write stops it with `status: stopped` before the first file.
  - The Slice Atlas page is too large for that: on exit 4 `slice-index.py atlas` still prints the page's
    summary line with its issue counts as `NOT written`, and the command asks for a writable `--out`.
    `/essentials:upgrade` names a lint-gate install it could not write under what remains.
- **Fixed: `/essentials:review` hid the change's own findings when it could not extract the base tree.** With no
  writable temporary directory, every whole-tree finding was counted as pre-existing, so findings on lines the
  change added were counted, not listed, in a report that still read as complete. The review now lists a
  whole-tree finding on an added line as the change's own and names the skipped base comparison under Not run.
  The report also copies the scripts' own Not run entries next to any limit of the run, and no longer calls a
  tree "clean".
- **`essentials-change` fires on bug reports and on changed rules or limits**, not only on feature requests. It
  asks for a yes before growing a slice even when the request names the exact endpoint or field to add; it no
  longer asks "new slice or extend?" when the slice law's own test already answers it (a view keyed differently
  from the existing one, for example); and its plan for a new slice names the bounded context's lane.
- **`/essentials:slice-check`: a bounded context with no lane is not judged under a guessed one.** A context with
  two write styles, or entities beside the event store, lists its lane-dependent gates under "Gates not run",
  and conflicting declared lanes show on its lane line. A finder that loads rows for writing is no longer
  reported as read-side drift (gate 15(b)), and a project with no test tree reports its untested view slices
  instead of "Input missing".
- **`/essentials:slice-discover` numbers its findings by payoff tier.** Lane-specific findings
  (`discovery-heuristics.md` §7) come after the lane tier, unnumbered; a sole-writer finding names every writer;
  the cohesion tier names every god file with its slice count; and primitive ids are summarised once per
  bounded context.
- **Eval cases corrected.** Expectations in the change-router, slice-check, slice-discover and slice-enrich
  fixtures that marked correct replies down are reworded or re-rated, and their graders regenerated.

## 0.60.0-5 — targets Essentials 0.60.0

- **Framework docs: 0.50.1 was never released** — the event-store reference now says the polling
  transaction leak (a connection left `idle in transaction` when a subscription was disposed after an
  idle poll) is fixed in 0.60.0, not 0.50.1. No skill, rule or script changed.

## 0.60.0-3 — targets Essentials 0.60.0

- **Licence** — the plugin now states its licence: Apache-2.0, the same as the Essentials repository.
  `LICENSE` ships in the plugin directory and `plugin.json` carries `"license": "Apache-2.0"`, so an
  installed copy, which does not include the repository's root `LICENSE.txt`, says what terms it
  comes under. The scaffold templates stay without a copyright header on purpose: what they render
  becomes the user's code.
- **Framework docs, brought up to the 0.60 release branch** — `references/llm/` now carries what
  landed on `release/0.60` alongside the plugin: event causation (`CausationContext`, how a cause is
  recorded, carried across durable queues and command buses, and looked up, plus the admin API's
  causation operations), subscription resume points saved every second by default with an opt-in
  early save after a number of events, the shard-owned queue's permanently held connections, and
  the `SCHEDULER_WRITER` role for running a scheduler job on demand. No skill, rule or script changed.
- **`/essentials:doctor`** — checks the machine for the tools the commands run (python3 3.11+, uv or
  pyyaml and jsonschema, the JDK `stack-pins.md` pins, Maven, Docker, npm, git, ripgrep) and says what each
  missing one costs: a command that stops, a gate not run, a compile-only smoke build, a slower
  fallback. `scripts/doctor.sh` does the probing, per profile (`init`, `review`, `slice`, `docs`, `all`)
  with `--json`; it is bash, because what it detects first is a missing or too-old Python. `/essentials:init`,
  `/essentials:review`, `/essentials:slice-check` and `/essentials:slice-map` now run it as their
  preflight instead of their own inline checks, with the same stops and degradations as before.
- **Framework docs: retry-then-stop and resume** — `SubscriptionErrorPolicy.retryThenStop(...)`
  (`error-policy.mode=retry-n-then-stop`), resuming a subscription its error policy stopped without a
  restart (`EventStoreSubscription#resumeIfStoppedByErrorPolicy()`, the manager, and the admin API's
  `POST .../resume`), and the new trap `ESS-117`: `stop()` halts a projection on its first transient
  non-I/O failure. A handler can override the manager's policy for its own subscription
  (`subscriptionErrorPolicy()`, a processor's `getSubscriptionErrorPolicy()`).
- **Framework docs: a failing event no longer skips by default** — the subscription manager's default
  `SubscriptionErrorPolicy` is now `defaultPolicy()` (`retryThenStop(3)`; Spring Boot
  `error-policy.mode=retry-n-then-stop`) with automatic resume: a stopped subscription resumes itself at the failed
  event after 10 s, doubling to 5 min (`SubscriptionErrorPolicy.AutoResume`, `error-policy.auto-resume.*`). Opt-in
  `AutoResume.skippingAfter(...)` skips an event after that many resumes, reported by the new observer callback
  `subscriptionSkippedEventAfterAutoResumes` and counter `essentials.eventstore.subscription.skipped_after_auto_resumes`.
  The section is now `LLM-postgresql-event-store.md` § Direct async subscribers retry, stop and resume at a failing
  event; `ESS-058` and `ESS-117` are reworded for the new default, and the new trap `ESS-118` covers a subscription
  that keeps stopping at a poison event (and the 0.50 upgrade that relied on skipping: `error-policy.mode=skip`).
  The `essentials.eventstore.subscription.stopped` gauge stays at `1` through the automatic resumes until the failed
  event is handled (new `EventStoreSubscription#isRecoveringFromErrorPolicyStop()`), so an alert's `for:` duration is
  not reset by each resume. `skippingAfter(...)`'s count is documented as in memory per instance (a restart,
  redeploy or lock hand-over starts it over), and a resume that throws no longer counts toward it. The middle of a wide
  gap, awaited in memory only, now survives such a resume - any re-subscribe on the same event store instance, polling
  and CDC - with its original timeout, so a late commit into it is still delivered once; a restart, `resetFrom`,
  unsubscribe or fenced-lock release loses it (new `EventStore#forgetGapMiddlesAwaitedInMemory`).
- **Framework docs: bounded polling gaps** — a poll now records a new gap only
  `SubscriptionGapHandler.MAX_AWAITED_ORDERS_PER_GAP_END` (5,000) orders deep from each end and awaits
  the middle of a wider one (sequence `setval`, restore) in memory only, as CDC does, instead of writing a
  transient-gap row per order; a poll after an empty one steps straight over such a gap instead of
  widening its range for hours; and the new persistence-strategy lookup behind both,
  `findLowestGlobalEventOrderPersisted(uow, aggregateType, LongRange)`, a custom strategy should override.
- **Bundled docs** — on MongoDB, a FencedLock hand-over after an outage can take up to the server's
  `transactionLifetimeLimitSeconds` (60 s by default) instead of `lockTimeOut`, when the lock confirmation's commit failed
  during the outage (`LLM-springdata-mongo-distributed-fenced-lock.md`).

## 0.60.0-2 — targets Essentials 0.60.0

- **Slice law, loaded by lane** — `rules/slice-design.md` stays one file, but each lane-, kind- or
  Spring Data-specific section now carries a scope line, and the slice skills and the change router
  load it through the new `scripts/slice-law.py`, which prints only the sections that apply to the
  bounded context's lane, the slice kind and whether the project uses Spring Data repositories, and
  names what it left out. A decider-lane command slice loads about 36 KB of the law instead of 68 KB,
  and a slice reached through a change request loads it once instead of twice; the self-checks walk
  § Red flags from what was already printed instead of re-reading the file. `/essentials:slice-check`
  and `/essentials:slice-discover` still read it whole.
- **Slice law, shorter** — the R2 paragraph on binding typed ids and bodies now cites stack-contract
  S3.3, S3.4 and S4 instead of restating them; § Red flags and § Anti-Rationalisation are grouped
  into subsections per lane and per Spring Data, each entry reduced to its verdict and the section
  that carries the reasoning. No rule changed, and no section heading a citation uses was renamed.
- **Stack pins** — `kotlin.version` 2.4.20, `jdbi3-bom.version` 3.55.0 and `mongodb.version` 5.13.0, the versions
  Essentials itself now builds and tests against (`references/stack/stack-pins.md`; the nine init goldens move with
  them).
- **Bundled docs** — Avro 1.12.2+ refuses a `SpecificDatumReader` for a generated record outside its trusted
  packages; the fix is `org.apache.avro.SERIALIZABLE_PACKAGES` (`LLM-types-avro.md`).
- **Bundled docs** — how fast a Mongo node notices a lost FencedLock is bounded by the `MongoClient` socket timeouts,
  and the best-effort database release after a lost lock can take several connect timeouts on MongoDB driver 5.12+
  (`LLM-springdata-mongo-distributed-fenced-lock.md`).
- **Wording** — the tests and evals no longer call their expectations an "oracle", a term many
  readers do not know and one easily mistaken for the Oracle database: they now say expected results,
  and each eval case's `oracle.yaml` is now `grading.yaml`.

## 0.60.0-1 — targets Essentials 0.60.0

- **Slice check** — a new Advisory clause of gate 6, `6 raw id` (`ESS-G6`), reports a `@PathVariable` or
  `@RequestParam` id typed as a plain `String`, `Long`, `UUID` or other scalar in a command or view slice,
  where the law's default is the bounded context's semantic id type. Translation webhooks are exempt,
  because they carry the external system's ids (`scripts/slice-source.py`, `commands/slice-check.md`).
- **Slice templates** — the service-entity view's lookup endpoint takes the bounded context's semantic id
  instead of a `String`, and unwraps it only for the `String`-keyed query, so a generated view slice no
  longer starts off the law.
- **Stack contract** — S4 now says to import exactly one `types-spring-web` configurer for the web stack
  (`EssentialsWebMvcConfigurer` or `EssentialsWebFluxConfigurer`) whenever a Java `SingleValueType` id is
  at the API edge. `stack-lint` reports `s4-typed-edge-unregistered` (Blocking) for an id that answers
  HTTP 500 without it, and `s4-typed-edge-convention` (Should-fix) for one that Spring currently binds
  through a `String` constructor or `valueOf`/`of`/`from(String)`. The slice skills check the registration
  when they emit a typed id (`references/slice/slice-authoring.md` §4c).
- **Slice discovery** — `/essentials:slice-discover` reports primitive ids at the domain edge as an
  unranked finding, once per bounded context, and puts the semantic id types in `types/` at rung 2 of the
  migration ladder, with no framework adoption required (`discovery-heuristics.md` §8).
- **Bundled docs** — the `types-spring-web` gotcha and `ESS-031` no longer say every typed path variable
  needs the configurer. It is required for an id with no `String` route; Spring binds one with a `String`
  constructor or `valueOf`/`of`/`from(String)` on its own, and the rule is still to import it
  (`LLM-types-spring-web.md`, `LLM-traps.md`).
- **Bundled docs** — a subscription stopped by its `SubscriptionErrorPolicy` is alerted on through the
  level-triggered gauge `essentials.eventstore.subscription.stopped`, not the
  `stopped_by_error_policy` counter (`LLM-postgresql-event-store.md`, `LLM-spring-boot-starter-modules.md`).
- **Bundled docs** — a failed `ViewEventProcessor` handler that appended events or changed an aggregate is
  queued in a `UnitOfWork` of its own after the rollback, through the new
  `PersistedEventHandler#handOffFailedEvent` hook, instead of being skipped under the default policy.
  The trap for the lost event is retired (`LLM-traps.md`, `LLM-postgresql-event-store.md`, `LLM-foundation.md`).
- **Bundled docs** — a switch between polling and the CDC bus no longer counts as a stop for a retry in
  progress (`LLM-postgresql-event-store.md`).
- **Bundled docs** — a CDC subscription that falls behind catches up from the database and rejoins the bus
  instead of staying on polling, and a late-committing event is delivered under CDC after events with a
  higher `GlobalEventOrder` (`LLM-postgresql-event-store.md`).
- **Bundled docs** — the default gap handler re-asks for up to 50 open gaps per poll instead of 2, and
  tenant-filtered polling loads every tenant's events so other tenants' orders are never gaps
  (`LLM-postgresql-event-store.md`).
- **Bundled docs** — a gap is resolved only once its event was handed to the subscriber, so a stop or crash
  redelivers a gap fill instead of losing it (`LLM-postgresql-event-store.md`).
- **Bundled docs** — subscribers acknowledge handled gap fills through the new `SubscriberAcknowledgement`, so
  a fill's gap is resolved inside the handler's unit of work (`LLM-postgresql-event-store.md`).
- **Bundled docs** — custom gap strategies can compose `defaultSelection()`, a gap is promoted only when a
  poll asked for it, CDC gives up a gap at the gap handler's threshold, and tenant-filtered polls never read
  other tenants' payloads (`LLM-postgresql-event-store.md`).
- **Bundled docs** — a CDC gap give-up is durable through `SubscriptionGapHandler#giveUpTransientGaps`, tenant
  filtering compares serialized tenants (a custom `TenantSerializer` must round-trip), one
  `SubscriberAcknowledgement` serves one subscription, and an optimizer with a deliberate zero delay overrides
  `mayRepollImmediatelyAfterAnEmptyPoll()` (`LLM-postgresql-event-store.md`).
- **Bundled docs** — a CDC give-up is a permanent gap of the whole aggregate type, recorded only for gaps
  waited the full threshold; re-subscribing an acknowledged polling flux replaces its registration; an
  interrupted polling worker ends the flux with an `InterruptedException`; each `defaultSelection()` instance
  keeps its own rotation, on the gap handler's thread only (`LLM-postgresql-event-store.md`,
  `LLM-spring-boot-starter-modules.md`).
- **Bundled docs** — the Event Store Starter reference gains Gap Handling and CDC sections; CDC is disabled by
  default (`LLM-spring-boot-starter-modules.md`, `LLM-spring-postgresql-event-store.md`).
- **New trap `ESS-116`** — a handler that skips everything at or below the highest `GlobalEventOrder` it
  has seen drops late-committed events (`LLM-traps.md`).

## 0.60.0 — first release, targets Essentials 0.60.0

The first official release of the `essentials` Claude Code plugin, published from the Essentials
repository itself.

- **`essentials-docs` skill** — framework knowledge over the bundled docs in `references/llm/`,
  generated from the repository's `LLM/` directory, plus the design guide in
  `references/design/essentials-design.md`. The traps index (`LLM-traps.md`) gives every trap a
  stable `ESS-NNN` id.
- **`essentials-change` skill** — routes a change request described in prose to the slice that owns it.
- **Slice-design law** (`rules/slice-design.md`) — four slice kinds and the R1–R5 anti-god-class rules,
  with `/essentials:add-slice` and its four per-kind commands to scaffold slices in Java or Kotlin,
  `/essentials:slice-check` to audit, `/essentials:slice-discover` to analyse a codebase not yet on
  the law, and `/essentials:slice-map` to render the structure of one that is.
- **Application stack contract** (`references/stack/`, S1–S11) — what an Essentials application must
  provide, with Kotlin and Java bindings, the React/TypeScript frontend modes, and the version pins
  (Essentials 0.60.0, Java 25, Spring Boot 4.1.1, Kotlin 2.4.10).
- **`/essentials:init`** — scaffolds a Spring Boot project (Kotlin or Java, WebFlux or WebMvc, three
  DB profiles, an optional embedded or standalone React frontend, optional Docker Compose, an
  optional slice-manifest lint gate) with its wiring tests, then lints and builds it before handing
  it over.
- **`/essentials:upgrade`** — brings an existing project up to what the installed plugin ships.
- **`/essentials:review`** — reviews a change against the traps index, the stack contract and the
  slice law, with `ESS-*` finding ids linking to the section that owns each; `--fix` applies the
  mechanical fixes one at a time.
- **`/essentials:intro`** — read-only orientation.
- **Deterministic scripts** behind the commands, each with committed goldens or tests:
  `init-render.py` and `render-slice.py` (project and slice rendering), `slice-lint.py`,
  `slice-source.py` and `slice-index.py` (manifests, source facts, the map), `stack-lint.py`
  (S1–S11) and `review-scan.py` (trap signatures).
- **Eval suite** (`evals/`) — `claude plugin eval` cases for the steps that need the model's
  judgement.
