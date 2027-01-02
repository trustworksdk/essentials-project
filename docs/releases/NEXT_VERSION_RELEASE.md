# Essentials — Next Release (unreleased)

*Working draft. Collects every change since the last release tag, **`0.61.1`**, that a user of the framework,
the `essentials` plugin or the examples would notice. The version number is decided at release time; this file
then becomes `docs/releases/RELEASE-NOTES-<version>.md` (same structure as
[`RELEASE-NOTES-0.61.1.md`](RELEASE-NOTES-0.61.1.md)) and is reset to an empty skeleton.*

*Add an entry in the same commit as the change. Cite the commit or PR. Write it for the person upgrading: what
changes for them, and what they must do, if anything. Purely internal refactors, test-only changes and CI
plumbing that no user sees go in §7 at most, as one line.*

*A bug-fix entry also says how to observe the fix: the call, and what it returns, throws or logs before the fix
and after it. A project that worked around the bug can then check whether its workaround is still needed and
remove it, instead of keeping it because nobody can tell.*

**So far:**

- Shard-owned queues: `deleteMessage`, `acknowledgeMessageAsHandled` and `purgeQueue` inside a unit of work or
  Spring transaction commit or roll back with it (§1.1.1).
- Shard-owned queues: an `IllegalArgumentException` or another permanent error is dead-lettered on its first
  delivery, as on `PostgresqlDurableQueues`, instead of being retried until the policy runs out (§1.1.2).
- Durable queues: the Micrometer queue-size gauges are read when the meter registry reads them, at most once a second
  per queue, instead of re-counting the queue after every enqueue, which made each enqueue slower the fuller the queue
  was (§1.1.3).
- `EventProcessor`, `PartitionedEventProcessor` and `ViewEventProcessor` queue an event under
  `<aggregateType>|<aggregateId>` instead of the aggregate id alone, so two aggregate types sharing an id no longer share
  a message identity. **Empty the processors' queues, resolve their dead letters and stop every old instance before you
  upgrade** (§1.1.5).
- Shard-owned queues: a delayed message is delivered when due even when its shard holds a delayed row due later,
  instead of up to `maxSweepInterval` (30 s) late (§3).
- A new event store engine, as a **preview** and off by default (`essentials.event-log.enabled`): its modules, a
  Spring Boot starter, admin operations and an admin console view (§2.2-§2.7). Existing event processors must be
  ported to run on it. Its parked aggregates retry by themselves, with meters, bulk admin operations and a health
  indicator (§2.12).
- Aggregate snapshots: `DelayedAddAndDeleteAggregateSnapshotDelegate` no longer runs blocking database work on the JDK common pool, and logs its failures (§3).
- `immutable-jackson3`: a property declared as an interface or abstract class (e.g. a sealed interface with `@JsonTypeInfo`) deserializes instead of failing in Objenesis (§3).
- Admin console: another jar can add a view with a `ContributedAdminView` bean and `EssentialsAdmin.registerView(...)`, without replacing the console's controller (§2.17).
- Examples: a new Kotlin webshop demo on the new event store engine, `essentials-webshop-demo` (§5).
- New event store engine: every processor base class can start a new subscription at the head instead of the beginning, with `startFrom()` (§2.18).
- Closing the books now works for typed `Decider`s, `EventStreamDecider`s and Kotlin deciders (§2.19); the old
  `ClosingBooksCommandHandlers.deciderBasedCommandHandler` is deprecated, because its first command for a new aggregate
  wrote to the wrong stream (§3).
- Closing books no longer fails with `NoClassDefFoundError` for Micrometer when Micrometer is not on the class path (§3).
- Closing books: `DefaultClosingBooksScheduledScanProcessor.builder()` no longer requires `setClock` and
  `setScanRetryDelay` (§3).
- Durable queues: a stopping consumer lets its running message handlers finish (new `consumerStopTimeout`, default 10 s, Spring `essentials.durable-queues.consumer-stop-timeout`) instead of interrupting them at once (§3).

---

## Table of contents

1. [Breaking — what you MUST apply](#1-breaking--what-you-must-apply)
   - [1.1 ⚠️ Silent behaviour changes](#11-️-silent-behaviour-changes)
2. [New features](#2-new-features)
   - [2.1 `AppendedEvents.appended` is public, for `EventStore` implementations (`postgresql-event-store`)](#21-appendedeventsappended-is-public-for-eventstore-implementations-postgresql-event-store)
   - [2.2 Admin API: seven operations for the new event-log engine's subscriptions (`admin-api-spec`, `spring-boot-starter-admin-api`, `admin-api-client-java`)](#22-admin-api-seven-operations-for-the-new-event-log-engines-subscriptions-admin-api-spec-spring-boot-starter-admin-api-admin-api-client-java)
   - [2.3 Spring Boot starter for the new event store engine, preview (`spring-boot-starter-postgresql-event-log`)](#23-spring-boot-starter-for-the-new-event-store-engine-preview-spring-boot-starter-postgresql-event-log)
   - [2.4 The snapshot beans accept any `ConfigurableEventStore` (`spring-boot-starter-postgresql-event-store`)](#24-the-snapshot-beans-accept-any-configurableeventstore-spring-boot-starter-postgresql-event-store)
   - [2.5 Annotated processor base classes for the new event store engine, preview (`postgresql-event-log-processor`)](#25-annotated-processor-base-classes-for-the-new-event-store-engine-preview-postgresql-event-log-processor)
   - [2.6 Admin console: a view for the new event-log engine's subscriptions (`spring-boot-starter-admin-ui`)](#26-admin-console-a-view-for-the-new-event-log-engines-subscriptions-spring-boot-starter-admin-ui)
   - [2.7 The new event store engine, preview (`postgresql-event-log`, `postgresql-event-log-processor`, `postgresql-event-log-migration`)](#27-the-new-event-store-engine-preview-postgresql-event-log-postgresql-event-log-processor-postgresql-event-log-migration)
   - [2.8 New event store engine: Micrometer meters (`postgresql-event-log`, `spring-boot-starter-postgresql-event-log`)](#28-new-event-store-engine-micrometer-meters-postgresql-event-log-spring-boot-starter-postgresql-event-log)
   - [2.9 New event store engine starter: tracing and append timing, as on the old engine (`spring-boot-starter-postgresql-event-log`)](#29-new-event-store-engine-starter-tracing-and-append-timing-as-on-the-old-engine-spring-boot-starter-postgresql-event-log)
   - [2.10 New event store engine: per-subscriber TRACE and causation in every processor (`postgresql-event-log`, `postgresql-event-log-processor`)](#210-new-event-store-engine-per-subscriber-trace-and-causation-in-every-processor-postgresql-event-log-postgresql-event-log-processor)
   - [2.11 New event store engine: processors read only the event types they handle (`postgresql-event-log-processor`)](#211-new-event-store-engine-processors-read-only-the-event-types-they-handle-postgresql-event-log-processor)
   - [2.12 New event store engine: parked aggregates retry by themselves (`postgresql-event-log`, `postgresql-event-log-processor`, `spring-boot-starter-postgresql-event-log`, admin API and console)](#212-new-event-store-engine-parked-aggregates-retry-by-themselves-postgresql-event-log-postgresql-event-log-processor-spring-boot-starter-postgresql-event-log-admin-api-and-console)
   - [2.13 New event store engine: `MessageHandlerInterceptor`s run in every processor (`postgresql-event-log-processor`, `spring-boot-starter-postgresql-event-log`)](#213-new-event-store-engine-messagehandlerinterceptors-run-in-every-processor-postgresql-event-log-processor-spring-boot-starter-postgresql-event-log)
   - [2.14 New event store engine: `@MessageHandler(unitOfWork = …)` in reactors and view processors (`postgresql-event-log-processor`, `spring-boot-starter-postgresql-event-log`)](#214-new-event-store-engine-messagehandlerunitofwork---in-reactors-and-view-processors-postgresql-event-log-processor-spring-boot-starter-postgresql-event-log)
   - [2.15 New event store engine: a rolled-back append no longer stalls `CONTIGUOUS` subscribers for up to 100 ms (`postgresql-event-log`, `postgresql-event-log-processor`)](#215-new-event-store-engine-a-rolled-back-append-no-longer-stalls-contiguous-subscribers-for-up-to-100-ms-postgresql-event-log-postgresql-event-log-processor)
   - [2.16 New event store engine: lock a set of streams before appending (`postgresql-event-log`, `postgresql-event-log-processor`)](#216-new-event-store-engine-lock-a-set-of-streams-before-appending-postgresql-event-log-postgresql-event-log-processor)
   - [2.17 Admin console: views contributed by other jars (`spring-boot-starter-admin-ui`)](#217-admin-console-views-contributed-by-other-jars-spring-boot-starter-admin-ui)
   - [2.18 New event store engine: a new processor can start at the head (`postgresql-event-log-processor`)](#218-new-event-store-engine-a-new-processor-can-start-at-the-head-postgresql-event-log-processor)
   - [2.19 Closing the books for deciders (`eventsourced-aggregates`, `kotlin-eventsourcing`, `spring-boot-starter-postgresql-event-store`)](#219-closing-the-books-for-deciders-eventsourced-aggregates-kotlin-eventsourcing-spring-boot-starter-postgresql-event-store)
   - [2.20 Order the synchronous subscribers of an event bus (`reactive`)](#220-order-the-synchronous-subscribers-of-an-event-bus-reactive)
   - [2.21 Savepoints on the unit of work (`foundation`, `postgresql-event-store`, `spring-postgresql-event-store`)](#221-savepoints-on-the-unit-of-work-foundation-postgresql-event-store-spring-postgresql-event-store)
   - [2.22 Durable workflows: purge stopped instances (`durable-workflows`, unreleased)](#222-durable-workflows-purge-stopped-instances-durable-workflows-unreleased)
3. [Bug fixes](#3-bug-fixes)
4. [The `essentials` Claude Code plugin](#4-the-essentials-claude-code-plugin)
5. [Examples](#5-examples)
6. [Documentation](#6-documentation)
7. [Build and tooling](#7-build-and-tooling)

---

## 1. Breaking — what you MUST apply

None so far.

### 1.1 ⚠️ Silent behaviour changes

#### 1.1.1 Shard-owned `deleteMessage`, `acknowledgeMessageAsHandled` and `purgeQueue` commit or roll back with the caller's transaction (`postgresql-queue-shard-owned`, `postgresql-queue-shard-owned-adapter`)

`ShardOwnedDurableQueues` used to remove messages on a connection of its own, committed at once, even when called
inside a `UnitOfWork` or a Spring transaction. That applied to `deleteMessage`, to `acknowledgeMessageAsHandled` (which
on this engine deletes the message by id) and to `purgeQueue`. Now each joins a unit of work or plain Spring
transaction (`@Transactional`, `TransactionTemplate`) in progress, the way the shard-owned enqueue already does. The
removal runs on that unit of work's connection (a `HandleAwareUnitOfWork`, such as the JDBI and Spring-aware
factories' units of work), so it commits with the caller's work, or is undone when that work rolls back - as on
`PostgresqlDurableQueues`.

Outside any transaction the end state does not change: a unit of work is started for the removal and committed. A
`ShardOwnedDurableQueues` built without a `UnitOfWorkFactory`, or with one whose unit of work carries no JDBC
connection, still commits each removal on its own connection. Unlike `PostgresqlDurableQueues.deleteMessage`, which
throws when no unit of work is active, the shard-owned delete never requires one. Acknowledgements a consumer makes
while delivering are unaffected; they are flushed on the owning consumer's connection, as before. The shard-owned admin
API (`ShardOwnedQueuesApi.deleteMessage`, `purgeQueue`) is unaffected. The engine SPI gains
`MessageQueue.deleteMessage(Connection, MessageId)` and `MessageQueue.purge(Connection)` (`PostgresqlMessageQueue`
implements both; the defaults throw `UnsupportedOperationException`).

**How to observe it:** in `unitOfWorkFactory.usingUnitOfWork(uow -> { durableQueues.deleteMessage(id); throw new
RuntimeException(); })`, before this change `durableQueues.getQueuedMessage(id)` returned empty afterwards and the
message was never delivered; now it still returns the message, and the message is delivered.

**What changes for you:** a removal you make inside a unit of work or Spring transaction - `deleteMessage`,
`acknowledgeMessageAsHandled`, `Inbox.deleteAllMessages()`, `Outbox.deleteAllMessages()`, a classic processor reset
that purges its queue, your own code - is no longer kept if that work then rolls back. The removed rows stay locked
until the transaction ends, so a consumer acknowledging the same message waits for it. This is what made
`EventLogPartitionedViewProcessor.rebuild()` atomic (§2.5).

**What to do:** nothing, unless you relied on such a removal surviving a rollback; then make it outside the
transaction. If you deleted messages in a separate transaction to work around this, you can now delete them in the
transaction that decides to.

#### 1.1.2 Shard-owned queues dead-letter permanent errors on the first delivery, as `PostgresqlDurableQueues` does (`postgresql-queue-shard-owned`, `postgresql-queue-shard-owned-adapter`)

`PostgresqlDurableQueues` dead-letters a message on its first delivery in two cases. The first is when the handler
throws a type on the built-in permanent-error list, anywhere in the cause chain. The second is when the
`RedeliveryPolicy`'s `MessageDeliveryErrorHandler` says the error is permanent. The list holds
`IllegalArgumentException` (including `NumberFormatException`), `ClassCastException`,
`DurableQueueDeserializationException` and `MismatchedInputException`. (`MessageDeliveryClassifier` also lists
`NoClassDefFoundError`, but no consumer classifies one: it is a `LinkageError`, which both engines rethrow as a critical
error, so it propagates instead of being dead-lettered.)
`IllegalArgumentException` is the one that matters most, because it is what `FailFast.requireNonNull(...)` /
`requireTrue(...)` and Kotlin's `require(...)` throw. `ShardOwnedDurableQueues` applied neither case. It retried every
failure until the policy's `maximumNumberOfRedeliveries` ran out, and only then dead-lettered the message. It now
classifies a handler's failure with the same rules, in the same order, as the classic consumer
(`MessageDeliveryClassifier`).

To make that possible, the engine gains `spi.DeadLetterRequested`, the counterpart of `spi.RedeliveryRequested`. A
`MessageHandler` throws it, wrapping the real failure, to have the message dead-lettered on this attempt. The attempt is
counted and the `QueueObserver` is told of the failure. The message then goes to the dead letters through the same
fenced move as an exhausted one, and on the ordered lane its key is blocked behind it. The dead letter's error names
the wrapped failure, not the request.

**What changes for you:** on the shard-owned engine, a message whose handler throws an `IllegalArgumentException`
(for example from a `requireNonNull` guard), or anything else the classic queue treats as permanent, now goes to the
dead letters at once. It used to be retried until the redelivery policy ran out. On the ordered lane, that message's
key is blocked from that moment, as it already was once the retries ran out. Failures on a consumer that is stopping,
where the handler thread has been interrupted, are not classified and are retried as before.

To observe it, consume with `RedeliveryPolicy.fixedBackoff(Duration.ofMillis(10), 4)` and a handler that throws
`new IllegalArgumentException(...)`. Before this release the handler ran five times and then
`getDeadLetterMessage(id)` was present. Now it runs once and the message is a dead letter straight away, with
`getLastDeliveryError()` naming the `IllegalArgumentException`.

**What to do:** if a handler throws one of these types for a condition that may become true later, and you relied
on the retries, keep the old behaviour by opting the type out of the list:
`RedeliveryPolicy.builder()....setDeliveryErrorHandler(MessageDeliveryErrorHandler.builder().alwaysRetryOn(IllegalArgumentException.class, ClassCastException.class).build())`.
Only `IllegalArgumentException` and `ClassCastException` can be opted out. `DurableQueueDeserializationException` and
`MismatchedInputException` are always permanent. One difference remains: on the shard-owned adapter a stored message
whose payload fails to deserialize is not classified - it is retried until the policy runs out, then dead-lettered. Alternatively, throw a
retryable exception for such a condition. Maintainer decision QP-d1c6d3ae56.

#### 1.1.3 The queue-size gauges are read when the meter registry reads them, not after every enqueue (`foundation`)

`DurableQueuesMicrometerInterceptor` (registered by the Spring Boot starters whenever a `MeterRegistry` is present)
publishes two gauges per queue, `DurableQueues_QueuedMessages_Size` and `DurableQueues_DeadLetterMessages_Size`. Until
now it kept them current by calling `DurableQueues.getQueuedMessageCountsFor(queueName)` after every enqueue,
dead-lettering, retry, resurrection, acknowledgement and delete. Counting a queue reads every message it holds, delayed
messages included, so every enqueue cost time in proportion to the size of the queue. On the shard-owned queues this
was measured at 4 ms per enqueue with 50 000 delayed messages and 31 ms with 200 000, more than 90 % of the database's
time; a workflow load fell from 963 to 259 transitions per second as its queue filled, where with the interceptor
switched off it stayed flat at about 3 600 per second.

The gauges now read the counts themselves, when the meter registry asks for their values (a Prometheus scrape, a
push registry's publish). One read serves both gauges of a queue for a refresh interval, by default one second
(`DurableQueuesMicrometerInterceptor.DEFAULT_GAUGE_REFRESH_INTERVAL`), so a scrape costs one count per queue and a
registry that polls more often than that costs no more. A read that fails keeps the previous values and is logged at
DEBUG, instead of failing the scrape. As before, gauges are only registered and counted for a queue that is active
(consumed) on this node; a queue that stops being consumed keeps its last values. The enqueue, dead-letter, retry and
resurrect operations now only register the gauges the first time they see a queue, and so does handling a message.
`AcknowledgeMessageAsHandled` and `DeleteMessage` are no longer intercepted at all: they only refreshed the gauges, and
had to look the message's queue name up first, which on `PostgresqlDurableQueues` is a SQL query per acknowledgement.
The counters are unchanged.

A new constructor, `DurableQueuesMicrometerInterceptor(MeterRegistry, String moduleTag, Duration gaugeRefreshInterval)`,
sets the refresh interval; the existing two-argument constructor uses the default.

**What changes for you:** enqueue, acknowledgement and delete no longer pay for a queue count, so throughput no longer
falls as a queue grows. A gauge read straight after an enqueue or an acknowledgement may show the count from up to one
refresh interval earlier, and the count is now taken on the thread that reads the registry rather than on the
enqueuing thread. To observe it: with a queue holding many delayed messages, time `queueMessage(...)` with the
interceptor registered - before, it grew with the queue's size and each call issued a count query; now it does not,
and the count query runs once per scrape.

**What to do:** nothing. If a test asserted a gauge's value immediately after an enqueue, build the interceptor with
`Duration.ZERO` as the refresh interval so every gauge read counts the queue.

#### 1.1.4 Events appended by a `BeforeCommit` subscriber are published at `BeforeCommit` too (`postgresql-event-store`, `spring-postgresql-event-store`)

A synchronous `EventStoreEventBus` subscriber, or an `InTransactionEventProcessor` handler, can append events while the
unit of work is committing. When it called `EventStore.appendToStream` directly, those events were saved and published
at `AfterCommit`, but never at `BeforeCommit`, so state written inside the transaction silently missed them. Events
appended through an aggregate repository or a decider `CommandHandler` were published. Now both are: after the
subscribers have run, any events they appended are published at `BeforeCommit` in a further round, until a round appends
none. This applies to the JDBI and the Spring unit of work, and so to both event store engines.

**What changes for you:** a `BeforeCommit` subscriber now receives events that it, or another subscriber, appended
directly. To observe it: append from a `BeforeCommit` subscriber and record what is published - before, the new event
appears only at `AfterCommit`; now also at `BeforeCommit`.

**What to do:** check that subscribers which append directly do so only for the event types they react to. One that
appends on every publication, or in reaction to its own events, now fails the commit with a `UnitOfWorkException`
("New events were still being persisted after 1000 rounds of beforeCommit PersistedEvents"). Remove any workaround that
handled such events at `AfterCommit`, or they are handled twice.

#### 1.1.5 Event processors queue an event under its aggregate type and id (`postgresql-event-store`, `postgresql-queue`, `foundation`)

`EventProcessor`, `PartitionedEventProcessor` and `ViewEventProcessor` queued an event under the key `<aggregateId>`. A
processor that reacts to two aggregate types whose aggregates share an id (an order and its invoice, say) then gave their
events at the same event order one identity. The shard-owned queues keep an ordered message unique per key and order, so
while the first event was still queued they refused the second, or dropped it as a re-forward, and its handler never ran.
`PostgresqlDurableQueues` kept both, but in one order: a dead letter of the one aggregate held back the other's later events.
These processors now queue under `<aggregateType>|<aggregateId>`, as `PartitionedViewEventProcessor` already did.

**What changes for you:**

- A `@MessageHandler`'s `OrderedMessage#getKey()` is still the plain aggregate id, and so is the admin API's
  `orderedMessageKey` for these messages. The key in the queue itself is the new one: code that asks
  `hasOrderedMessageQueuedForKey(...)`, reads the queue tables or intercepts the queue operations sees
  `<aggregateType>|<aggregateId>` (`PartitionedViewEventProcessor.qualifiedKey(...)` builds it).
- On the shard-owned queues, `MessageQueue.resurrectKey(key)` and the admin operation
  `ShardOwnedQueuesApi.resurrectDeadLettersForKey(principal, queueName, key)` take the key in the queue: pass
  `<aggregateType>|<aggregateId>`, not the admin API's `orderedMessageKey`. A message queued by an earlier version still
  needs the plain aggregate id there.
- An override of `handleQueuedMessageConsumer(...)` sees the key in the queue too. This also holds for an override in a
  `PartitionedViewEventProcessor`, for event references: it was handed the plain aggregate id before. An event forwarded
  with its payload (`forwardsEventPayloads()`) still reaches it with the plain id.
- `EventReferenceOrderedMessage`'s constructors take the plain aggregate id, as before, and add the aggregate type.
- Events of two aggregate types sharing an id have no order between them any more. With more than one queue consumer they
  can be handled at the same time: a handler that reads and saves one row for both types must guard against a lost
  update.
- `PostgresqlDurableQueues.getKeysWithOrderedMessagesQueued(...)` answers in one query instead of one per key.

**The upgrade window.** A message an earlier version queued keeps its old key, also when it is retried or resurrected from
the dead letters. The new version handles it, but nothing orders it with events queued under the new key: until every such
message is handled, **a newer event of an aggregate can be handled before an older one**. `ViewEventProcessor` looks for
queued events of an aggregate under both keys, and queues a new event instead of handling it directly when it finds one,
but the new event is queued under the new key and can still overtake the older one. `awaitProcessed` looks at both keys
for these three classes.

In a rolling upgrade the window stays open for as long as an old instance runs, since it still queues under the old key.
An old instance also **cannot handle a message a new instance queued**: it takes the whole key for the aggregate id, does
not find the event, and the message normally becomes a dead letter on its first delivery. The same happens when you roll
back with messages under the new key still queued.

**What to do:** before you upgrade, for the queue of each `EventProcessor` and `PartitionedEventProcessor`
(`Inbox:<processorName>`) and each `ViewEventProcessor` (`<processorName>:queue`):

1. Let the queue run empty: `DurableQueues.getTotalMessagesQueuedFor(queueName)` is `0`. Stop the writers first if events
   keep coming.
2. Resurrect or delete every dead letter: `getTotalDeadLetterMessagesQueuedFor(queueName)` is `0`.
3. Stop every old instance before you start the first new one, instead of upgrading one instance at a time.

Before a rollback, do the same in the other direction. If an old instance did dead-letter messages of a new one,
resurrect them once only new instances run; later events of the same aggregate queued under the new key wait behind such a
dead letter.

To observe the fix: on the shard-owned queues, let an `EventProcessor` react to two aggregate types, hold its handler, and
append the first event of an aggregate of each type under the same id. Before, the queue never held more than one of the
two messages; now it holds both, and both handlers run.

---

## 2. New features

### 2.1 `AppendedEvents.appended` is public, for `EventStore` implementations (`postgresql-event-store`)

`AppendedEvents.appended(List<PersistedEvent>)` is now public, so an `EventStore` other than `PostgresqlEventStore` can report its appends to `AppendedEvents.recordDuring` (which `EventStreamDeciderCommandHandlerAdapter` uses to return the events a command appended). Additive; nothing to change. (Event store redesign, phase 8b.)

### 2.2 Admin API: seven operations for the new event-log engine's subscriptions (`admin-api-spec`, `spring-boot-starter-admin-api`, `admin-api-client-java`)

**Preview:** this release ships the new event store engine as a preview. It is opt-in (`essentials.event-log.enabled=true`), and its API, properties and tables may change in a minor release. The classic event store stays the default and fully supported. Existing `EventProcessor`s and `ViewEventProcessor`s do not run on the new engine and must be ported (§2.5): there is deliberately no `EventStoreSubscriptionManager` adapter.

The admin contract (`essentials-admin-api.yaml`) and the generated Java client grow by seven additive paths under the new
tag `event-log-subscriptions`, for the subscriptions of the new event store engine (`postgresql-event-log`,
`postgresql-event-log-processor`). They answer from the database on any instance. You can list subscriptions, get one,
and page its parked events with `SUBSCRIPTION_READER`. You can reset a subscription, retry or discard a parked event, and
delete a retired per-instance subscription with `SUBSCRIPTION_WRITER`. `ESSENTIALS_ADMIN` can do both. The path is
`/event-log/subscriptions/{subscriber}/aggregate-types/{aggregateType}/…` with an optional `instanceName` query parameter;
leave it out to address an exclusive subscription.

`spring-boot-starter-admin-api` serves these paths only when the application has an `EventLogSubscriptionsApi` bean
(`DefaultEventLogSubscriptionsApi` over an `EventLog`). The new `spring-boot-starter-postgresql-event-log` declares one
when it is enabled (§2.3); an existing application serves nothing new and changes nothing; the paths answer 404 as any area without its SPI bean does. The
starter now depends on `postgresql-event-log-processor`, as it does on the shard-owned queue engine. The admin console
shows them in its event-log subscriptions view (§2.6). (Event store redesign, phase 8b.)

### 2.3 Spring Boot starter for the new event store engine, preview (`spring-boot-starter-postgresql-event-log`)

**Preview:** this release ships the new event store engine as a preview. It is opt-in (`essentials.event-log.enabled=true`), and its API, properties and tables may change in a minor release. The classic event store stays the default and fully supported. Existing `EventProcessor`s and `ViewEventProcessor`s do not run on the new engine and must be ported (§2.5): there is deliberately no `EventStoreSubscriptionManager` adapter.

The new module `spring-boot-starter-postgresql-event-log` auto-configures the new event store engine
(`postgresql-event-log`) and its `EventStore` adapter (`EventLogEventStore`, `postgresql-event-log-processor`). It is
**off by default**: nothing happens until you set `essentials.event-log.enabled=true`. Enabled, it declares:

- the `EventLog`, started when the context is built and stopped on shutdown. `essentials.schema.mode` decides who creates
  the schema: the engine itself in `create`, the schema harness through the `EventLogSchemaContributor` bean in the other
  modes;
- `EventLogEventStore` as the `essentialsEventStore` bean. The unit-of-work factory, the local event bus, the JSON event
  serializer, the `PersistableEventMapper` and the causation beans (`essentials.eventstore.causation.enabled`) are built as
  the old starter builds them, and each backs off from a bean of your own;
- a `PageTransactionSource` for `ViewProjection`s (Spring-managed when there is a `PlatformTransactionManager`);
- a lifecycle bean that starts every `ViewProjection` and `EventReactor` bean once the context is refreshed and stops them
  before the engine stops (not in schema mode `emit`). It registers each one's aggregate type with the engine first, so
  a projection-only application need not;
- an `EventLogProcessorDependencies` bean for the annotated processor base classes (§2.5);
- with the admin API starter and an `EssentialsSecurityProvider` present, the `EventLogSubscriptionsApi` the admin API's
  event-log subscription endpoints need (§2.2).

Every `EventLogSettings` value is a property under `essentials.event-log.*` (for example `backstop-interval`,
`lease-duration`, `node-name`), with the engine's defaults.

**Beside the old event-store starter.** If `spring-boot-starter-postgresql-event-store` is on the class path too, the new
starter removes the old starter's `EventStoreConfiguration` from the auto-configurations while it is enabled, through an
`AutoConfigurationImportFilter`. That stops the old subscription manager, gap handler and CDC beans from being built on
top of the adapter, which does not support them. The old starter's snapshot, closing-books and aggregate admin
configurations stay and run on the adapter (§2.4). The old processors (`EventProcessor`, `ViewEventProcessor`,
`InTransactionEventProcessor`) do not run under the new engine: start-up fails before any bean is created, with one line
per such bean naming it, its class and the base class to port it to, instead of a bare missing-bean error (ESS-148).
Port them to `EventLogReactor`, `EventLogInboxProcessor`, `EventLogViewProcessor` and `EventLogPartitionedViewProcessor` (§2.5), or to `ViewProjection`
and `EventReactor`.

**Schema modes.** In `validate`, the engine's own schema is validated when the `EventLog` bean is built, so a missing one
fails start-up with a `SchemaValidationException` even when an aggregate type is registered while the context is built.
In `emit`, an aggregate type's tables go into the emitted script and nothing is created on the database. With `essentials.event-log.enabled` unset or `false`, the filter removes nothing.

### 2.4 The snapshot beans accept any `ConfigurableEventStore` (`spring-boot-starter-postgresql-event-store`)

**Preview:** this release ships the new event store engine as a preview. It is opt-in (`essentials.event-log.enabled=true`), and its API, properties and tables may change in a minor release. The classic event store stays the default and fully supported. Existing `EventProcessor`s and `ViewEventProcessor`s do not run on the new engine and must be ported (§2.5): there is deliberately no `EventStoreSubscriptionManager` adapter.

`SnapshotConfiguration`'s snapshot store, snapshot job processor and snapshot repository factory beans, and
`DefaultAggregateSnapshotRepositoryFactory` (its constructors, builder field and `Builder.setEventStore`), now take
`ConfigurableEventStore<? extends AggregateEventStreamConfiguration>` instead of
`ConfigurableEventStore<SeparateTablePerAggregateEventStreamConfiguration>`. They only pass the store on to
`PostgresqlAggregateSnapshotRepository`, which already accepted any configuration type, so snapshots now also work on the
new engine's adapter (§2.3). Source- and behaviour-compatible: code that passes the old `PostgresqlEventStore` compiles
and works as before.

### 2.5 Annotated processor base classes for the new event store engine, preview (`postgresql-event-log-processor`)

**Preview:** this release ships the new event store engine as a preview. It is opt-in (`essentials.event-log.enabled=true`), and its API, properties and tables may change in a minor release. The classic event store stays the default and fully supported. Existing `EventProcessor`s and `ViewEventProcessor`s do not run on the new engine and must be ported (§2.5): there is deliberately no `EventStoreSubscriptionManager` adapter.

Two abstract classes port an existing processor to the new engine by swapping its superclass:
`EventLogViewProcessor` for a `ViewEventProcessor`, `EventLogReactor` for an `EventProcessor`. Each is a thin shell over
the engine's processor of the same kind - one `ViewProjection` (`CONTIGUOUS`, exclusive, each page in one transaction
with the resume point) or one `EventReactor` (`FRESH`, exclusive, at least once) per aggregate type - so retries, page
shrinking and parking are the engine's.

```java
public class OrderSummaryView extends EventLogViewProcessor {
    public OrderSummaryView(EventLogProcessorDependencies dependencies, EventStoreUnitOfWorkFactory<?> unitOfWorkFactory) {
        super("order-summary", List.of("Orders"), dependencies);
        this.unitOfWorkFactory = unitOfWorkFactory;
    }

    @MessageHandler
    void on(OrderPlaced placed, DeliveredEvent event) {
        unitOfWorkFactory.getRequiredUnitOfWork().handle().execute("INSERT ...");
    }
}
```

- The constructor takes the processor name, the aggregate types (one subscription each, started and stopped together)
  and `EventLogProcessorDependencies` (the event log, the JSON event serializer, the page transactions) - a bean of the
  Spring Boot starter. `consistency()`, `startFrom()`, `errorSettings()` and `tenant()` can be overridden.
- `@MessageHandler` methods take the payload, optionally followed by a `DeliveredEvent` (it replaces the old
  `PersistedEvent` second parameter); the most specific payload type wins, and a payload with no handler counts as
  handled. In a view processor the page's unit of work (or Spring transaction) is bound, so `getRequiredUnitOfWork()` and
  its `Handle` work as before, and the writes commit with the page.
- A handler's exception reaches the engine unchanged: retried, then parked; a `ParkEventException` parks at once.
- An aggregate type not yet registered with the `EventLog` is registered (with the engine's default tables) at `start()`.
- `EventLogViewProcessor.rebuild()` replays the view from the start, and the protected hook `onRebuild(ProjectionContext)`
  clears it - the counterpart of the old processors' `onSubscriptionsReset(AggregateType, GlobalEventOrder)`. The
  rebuild stops every aggregate type's subscription, then, in one transaction of the processor's page source, calls
  `onRebuild` and resets every subscription to `startFrom()`; that transaction commits the cleared view and the reset
  resume points together, or neither, and the processor starts again if it was started. Unlike the old hook,
  `onRebuild` runs once per rebuild, not once per aggregate type, and writes as a handler does: the transaction's unit of
  work (or Spring transaction) is bound. When no subscription has progress yet, `rebuild()` returns `false` and the
  clear is rolled back. Call it outside a unit of work; it needs `UnitOfWorkPageTransactions` or
  `SpringPageTransactions`, not `PageTransactionSource.engine()`. In the trading demo the Users, InstrumentDetails and
  Positions views on the new engine now clear their tables on a rebuild, as their classic twins do on a reset.
- Both are foundation `Lifecycle`s: in Spring the components starter's lifecycle manager starts them, as it starts the
  old processors (not in schema mode `emit`). `start()` and `stop()` are idempotent and run one at a time, as do
  `rebuild()`, `EventReactor.reset` and `ViewProjection.rebuild`, but no lock is held while a stop waits for the delivery thread to
  finish, so a handler may call `reactors()`, `projections()` or `isStarted()` while its processor is stopping.
- **Not carried over** from the old processors: `MessageHandlerInterceptor`s, `@MessageHandler(unitOfWork = ...)`, the
  built-in permanent-error list (an `IllegalArgumentException` is retried and then parked like any other failure),
  inbox redelivery and the `RedeliveryPolicy`, Reactor, and the `FencedLock` (exclusivity is the engine's lease).

A third class, `EventLogInboxProcessor`, ports an inbox-based `EventProcessor` that keeps its inbox: it reads the events
of its aggregate types (`CONTIGUOUS`, from the beginning, one instance at a time) and puts each one whose payload one of
its `@MessageHandler` methods handles into the `Inbox` named after the processor; the inbox's consumer then calls that
method as the old processor did - payload, optionally an `OrderedMessage`, `@MessageHandler(unitOfWork = ...)` honoured,
`CausationContext` bound to the event, failures under the inbox's `RedeliveryPolicy`. A page of up to
`forwardPageSize()` events is enqueued in one page transaction that also moves the resume point, so each event is
forwarded exactly once; the enqueue joins that transaction through the `UnitOfWorkFactory` passed in, which must be the
one the page transactions and the inbox's queues share. The event travels with its payload, queued under
the key `<aggregateType>|<aggregateId>` and ordered by event order, with its metadata plus its aggregate type and event id
under `EventLogInboxProcessor.AGGREGATE_TYPE_METADATA_KEY` and `EVENT_ID_METADATA_KEY`, and the event id also under
`MessageMetaData.CAUSED_BY_EVENT_ID` unless the event's metadata already holds that key; a handler's `OrderedMessage#getKey()`
is the plain aggregate id. Events of two aggregate types sharing an id therefore stay separate messages, with no order
between them, and may be handled at the same time when more than one consumer, in one instance or across instances, serves
the inbox: a handler that reads and saves one row for both types must guard against a lost update. Hooks,
named as the old processor's without the `get`: `inboxMessageConsumptionMode()`, `numberOfParallelInboxMessageConsumers()`,
`inboxRedeliveryPolicy()` (a `FailoverRedeliveryPolicy` by default), `forwardPageSize()` (the old `getForwardBatchSize()`;
the engine's page size by default), `errorSettings()`. The trading demo's six inbox reactions run on it.

A fourth class, `EventLogPartitionedViewProcessor`, ports a `PartitionedViewEventProcessor`: a view whose `@MessageHandler`
methods run on every instance, each handling its share of the aggregates. One instance at a time reads the events
(`CONTIGUOUS`, from the beginning) and queues every event a handler takes on the durable queue `<name>:queue`, with one
`queueMessages` per page of up to `forwardPageSize()` events inside the page transaction, so the messages commit with the
resume point and each event is queued exactly once (the classic class forwards per batch in the subscription's unit of
work). The messages are the classic class's payload messages: key `<aggregateType>|<aggregateId>`
(`EventLogPartitionedViewProcessor.qualifiedKey`, equal to the classic `qualifiedKey`), order = event order, the event's
metadata plus `PARTITIONED_VIEW_AGGREGATE_TYPE` and `PARTITIONED_VIEW_EVENT_ID`, the classic metadata keys. A classic
*reference* message (the classic default without `forwardsEventPayloads()`) is refused, so drain the queue before
switching. Every instance consumes the queue with `numberOfParallelQueuedMessageConsumers()` threads, each message in one
unit of work (`messageUnitOfWork()`), with the plain aggregate id as `OrderedMessage#getKey()` and `CausationContext` bound
to the event; `start()` refuses a queue implementation that does not keep key order across instances and
`UnitOfWorkMode.NONE` handlers, as the classic class does. Other hooks: `durableQueueRedeliveryPolicy()` (a
`FailoverRedeliveryPolicy` by default), `forwardPageSize()`, `errorSettings()`. `rebuild()` with the hook
`onRebuild(ProjectionContext)` stops this instance's consumers, refuses while any other instance consumes the queue (or
the queue implementation cannot tell), then in one transaction of the page source runs `onRebuild`, purges the queue
(queued, in-flight and dead-lettered messages) and resets the reading side, and restarts. The cleared view, the empty
queue and the reset progress commit together or not at all: the purge joins the rebuild's unit of work (§1.1.1). The
trading demo's two partitioned views run on it.

### 2.6 Admin console: a view for the new event-log engine's subscriptions (`spring-boot-starter-admin-ui`)

**Preview:** this release ships the new event store engine as a preview. It is opt-in (`essentials.event-log.enabled=true`), and its API, properties and tables may change in a minor release. The classic event store stays the default and fully supported. Existing `EventProcessor`s and `ViewEventProcessor`s do not run on the new engine and must be ported (§2.5): there is deliberately no `EventStoreSubscriptionManager` adapter.

The admin console has a new **Event-log subscriptions** view under *Event store*, for the subscriptions of the new event
store engine. It uses only the seven `event-log-subscriptions` operations of the admin API (§2.2). It lists every
instance's subscriptions from the database, and you can filter the list by aggregate type. For each subscription it
shows the subscriber, aggregate type, instance, mode, progress model, a status, resume point, lag, lease owner and fence,
and the number of parked events. Pick a subscription to see its details and its parked events, page by page. From there
you can retry or discard a parked head, reset the resume point to a global order or to the head, and delete a retired
per-instance subscription. Each write asks for confirmation on the page first. Deleting a retired instance also asks you
to type the instance name.

You need `SUBSCRIPTION_READER` (or `ESSENTIALS_ADMIN`) to open the view and `SUBSCRIPTION_WRITER` to use its write
buttons. Without the role, the nav item or button is shown disabled, as in the other views. An application without the
new engine serves no `EventLogSubscriptionsApi`, so the view shows the API's 404, as any area without its SPI bean does.
The status column is the console's own summary of the row (parked, not leased, leased, per instance), not a field of
the contract. "Reset to the head" means the row's resume point plus its lag, read again when you confirm the reset.
(Event store redesign, phase 10.)

### 2.7 The new event store engine, preview (`postgresql-event-log`, `postgresql-event-log-processor`, `postgresql-event-log-migration`)

**Preview:** this release ships the new event store engine as a preview. It is opt-in (`essentials.event-log.enabled=true`), and its API, properties and tables may change in a minor release. The classic event store stays the default and fully supported. Existing `EventProcessor`s and `ViewEventProcessor`s do not run on the new engine and must be ported (§2.5): there is deliberately no `EventStoreSubscriptionManager` adapter.

Three new modules make up the engine that §2.2-§2.6 build on:

- `postgresql-event-log`: the `EventLog`. Appends and stream loads, and subscriptions that follow the database's own
  transaction visibility (a watermark from the `pg_stat_activity` view) instead of CDC, a gap handler or a fenced lock. Two
  consistency modes per subscription: `CONTIGUOUS` (strict global order, never above a hole) and `FRESH` (every committed
  event as soon as it is seen, in per-aggregate order). Exclusive subscriptions run on engine leases kept in
  `el_progress`; a failing event is retried alone and then parked while the rest of the stream continues. Its tables are
  prefixed `el_`. It refuses to start where the role cannot see other backends' `backend_xid` (grant
  `pg_read_all_stats`).
- `postgresql-event-log-processor`: `ViewProjection` (each page in one transaction with its resume point) and
  `EventReactor` (at least once), the annotated base classes (§2.5), the `EventStore` adapter `EventLogEventStore` for
  aggregate repositories, snapshots and closing books, and the admin SPI (§2.2).
- `postgresql-event-log-migration`: a one-way, same-database move of aggregate types from the classic engine's tables,
  with online copy epochs, a short cut-over with every classic node stopped, hash verification and the import of
  resume points. It only reads the classic tables; there is no way back but a backup.

A handler's own connection error (SQLState `08*` or `SQLTransientConnectionException`, also wrapped) is retried and
then parked like any other handler failure, as the classic Inbox dead-letters it; only a failure of the engine's own
page connection or statements is retried indefinitely. Earlier builds of the preview retried such a handler error
forever, so the subscription stalled behind one event.

Hardened before release (code review of the preview). Each item changed what an earlier preview build did:

- An `EventLogObserver` that throws no longer stops delivery. The engine wraps the observer, logs the exception (WARN at
  most once a minute) and goes on. Before, a throwing `onError` or `onAttach` ended the shared reader thread for good:
  every subscription of that `EventLog` waited on its attach reply forever, with nothing logged. The same applied to an
  `Error` on the reader thread; now a new reader thread starts after one backstop interval and serves the requests
  that were queued.
- One aggregate type whose reader fails to start (a missing table, for example) no longer restarts the reader of every
  other type. If the shared connection is still valid, only that type's subscriptions are detached, and it alone
  retries after one backstop interval - commits to it do not pull the retry forward. Observe it: before, every subscription of every type logged a detach with
  reason `READER_RESTART`; now only the failing type's do.
- A long writing transaction in another database on the same PostgreSQL server no longer holds every type's watermark
  back. The running set now counts only backends connected to the event log's own database. Before, an idle-in-
  transaction session in an unrelated database stalled every `CONTIGUOUS` subscriber until it ended. A long writing
  transaction in the same database still holds the watermark, as it must.
- An `Error` thrown by a handler (an `AssertionError`, a `StackOverflowError`) is a handler failure like any other: the
  page is rolled back, the event retried and then parked. Before, the page transaction was left open, its connection
  leaked and the delivery thread ended without reporting anything; `isRunning()` just turned false.
- Stopping a subscription while it retries a parked aggregate rolls that retry back. Before, the interrupted retry left
  its transaction open, holding the subscription's progress row and parked rows locked. A parked retry of an exclusive
  subscription is now bound by the lease like a page: it cannot hold the progress row past one lease duration.
- An `OutOfMemoryError`, `InternalError` or `LinkageError` (`NoClassDefFoundError`, …) thrown by a handler is retried
  like the engine's own failures and never parks the event: it says nothing about the event, and a parked event would
  need releasing by hand after the restart or redeploy that fixes it. Other `Error`s, `StackOverflowError` among them,
  are retried and then parked.
- A parked retry of a periodic subscription no longer holds the subscription's progress row while its handler runs:
  it reads the held events in one short transaction and deletes them and saves progress in another, so a slow handler
  no longer blocks the lease renewal. Before, an exclusive subscription's retry slower than `lease-local-stop` (7 s)
  was rolled back every time and the aggregate stayed parked. A reset during the handler now goes ahead and the events
  are delivered again. An in-transaction subscription's retry now also runs its handler before it locks the progress
  row (§2.12), so no parked retry has to finish within `lease-local-stop` any more.
- The lease keeper survives a renewal pass that ends in an `Error`; before, its thread ended and every exclusive
  subscription of the node suspended until another subscription registered. A retry or discard request made while a
  subscription is stopping now completes (with an exception) instead of never completing.
- `SubscriptionHandle.isRunning()` stays `true` until the delivery thread has actually ended. `stop()` still returns
  after 30 s if a handler ignores interrupts, but now logs a WARN, and the admin's `deleteRetiredInstance` and a
  re-subscribe of the same exclusive key see the subscription as running. A start that times out (60 s) stops its
  delivery thread instead of leaving it running unreachable, and two concurrent subscribes of the same exclusive key
  can no longer both start.
- `deleteRetiredInstance` on a per-instance subscription that is in fact still running on another node no longer
  strands its parked aggregates. Per-instance rows carry no lease, so the admin cannot tell the two apart; the running
  instance recreates its progress row at its next save and now also reloads its parked set, which the delete emptied.
  Before, later events of a previously parked aggregate were parked behind a head that no longer existed and were
  never delivered; a retry of that head answered `NOT_A_HEAD`.
- The cross-JVM wake listener notices a connection that died silently (a firewall or NAT dropping it without a reset):
  after 30 s without a notification it checks the connection with one round trip and reconnects if it does not
  answer. Before, wake-ups from other JVMs were lost until TCP keepalive gave up, often hours, and readers fell back
  to the backstop interval without any log line. Under load notifications keep arriving and the check never runs.
- A page whose unit of work (or Spring transaction) a handler marked rollback-only now fails like any other failing
  page: it is retried, then the event parked. The engine asks the page source right after the handler returns (new
  `OpenPage.rollbackOnly()`, default `false`), so it counts as the handler's failure, not the engine's. Before, `commit()` rolled back silently and the engine counted the page
  and its resume point as committed, so the next save conflicted and the page was delivered again.
- The annotated processor base classes deliver each aggregate type's typed id (`OrderId`), resolved from the event
  store's `AggregateEventStreamConfiguration` as on the classic engine. Before, every handler got a `String`, so a
  handler ported by swapping its superclass failed at runtime. `EventLogProcessorDependencies` has a fourth component,
  `aggregateIdSerializers`; its three-argument constructor keeps `String` ids, and the starter wires the event store's.
- The event-log migration's epoch also waits for prepared two-phase transactions (`PREPARE TRANSACTION`, XA/JTA).
  Before, it waited only for the transactions in `pg_stat_activity`, which a prepared one leaves: an old-engine append
  prepared there and committed after the epoch had copied past its global order was never copied - silent event loss
  at the cut-over. An orphaned prepared transaction now holds `copyEpoch()` until it is committed or rolled back; the
  report's blockers name it (`prepared transaction <gid>`, pid 0).
- The event-log migration refuses to copy while the database has sessions whose transactions its role may not see
  (`1ffea3e97`). PostgreSQL hides another role's transaction start, and the epoch took that for "no
  transaction": with the migration connected as its own role, an old-engine append still in flight could commit below
  the copied range and never be copied. Now `preflight()` (and so `prepare()`) refuses with `SESSIONS_HIDDEN` and
  `copyEpoch()` throws `IllegalStateException`, both naming the grant. What to do: `GRANT pg_read_all_stats TO <role>`
  for the migration's role, or migrate as a role that may see all of the sessions. The old engine's role is enough only
  if no session is hidden from it: another role's session, such as a monitoring tool's, can be. If you already ran
  epochs as a role other than the old engine's, without that grant, and have not cut over, run `verifyAll()` after
  them: it compares every copied row again.
- The event-log migration also refuses to copy while the database has a session with the PostgreSQL setting
  `track_activities` off. Such a session reports its transactions to no role, not even a superuser, so an append in
  flight there could be copied past and lost in the same way. `preflight()` and `prepare()` refuse with
  `SESSIONS_HIDDEN` and `copyEpoch()` throws `IllegalStateException`, naming the setting and the sessions' roles. What to
  do: turn `track_activities` on (it is on by default) and reconnect those sessions; `pg_read_all_stats` does not help
  here. If you already ran epochs while such a session was writing to the old tables, and have not cut over, run
  `verifyAll()` after them.
- The event-log migration's `preflight()` no longer collects the global order of every refused row in the database to
  report ten of them. On an old table with very many refused rows, such as 100 million events whose correlation ids are
  not UUIDs, that array could pass PostgreSQL's 1 GB allocation limit, so the operator got a database error instead of
  the refusals. The scan now only counts, and one more query per kind of refused row reads its ten lowest global orders.
  The report is unchanged.
- `EventLogInboxProcessor` puts the events of a page that a handler takes into its inbox with one
  `Inbox.addMessagesReceived` call; a page with none makes no call. Before, it called `addMessageReceived` once per such
  event, so catching up on a long history cost at least one database round trip per forwarded event, all inside the page
  transaction. The messages' payload, key and order and the exactly-once forwarding are unchanged. Each message now
  carries its event's id under `MessageMetaData.CAUSED_BY_EVENT_ID`, unless the event's metadata already holds that key,
  also when `CausationDurableQueuesInterceptor`, which wrote it before, is not registered. A `DurableQueuesInterceptor`
  now sees one `QueueMessages` operation for such a page instead of a `QueueMessage` per forwarded event, and a
  `MessageHandlerInterceptor` runs only around the processor's own handlers, no longer around the forwarding of each
  event as well.
- The event-log tail reader no longer lets an unrelated long transaction stall a type's `CONTIGUOUS` subscribers. A
  hole's candidate waited for every transaction of the database that held an xid, so a batch job, a migration or a
  session idle in a transaction after any write held the watermark of every type for its whole life. After a candidate
  has waited 1 s the reader now asks `pg_locks` which of those transactions hold a `RowExclusiveLock` on the type's
  event table (the lock every append takes before it draws a `global_order`) and waits only for them; the normal probe
  is unchanged. New gauge `essentials.eventlog.reader.oldest_candidate_age` per aggregate type shows a stall.
- An event-log aggregate parked behind a failing head can always be released now. A retry or discard handed the head
  and every event held behind it to the handler in one transaction, so a second poisoned event in the backlog failed
  every retry and every discard: the aggregate stayed held for good. A held event that fails now becomes the parked head
  (one attempt counted) after the events before it are applied; retry or discard it next. A retry also hands over at
  most `pageSize` events per transaction, continuing on its own at the next parked check, instead of the whole backlog.
- `ViewProjection.rebuild(...)` refuses with `IllegalStateException` ("... did not stop") when its subscription is still
  running after the stop - a handler that ignores interrupts outlives the bounded stop - as `EventLogViewProcessor.rebuild()`
  already did. Before, it cleared the view and reset the progress while that handler could still apply a page to it.
- The event-log admin reset (`EventLogSubscriptionsApi.resetSubscription`, `POST /event-log/subscriptions/.../reset`)
  also refuses the subscription of a `ViewProjection` bean, with `IllegalArgumentException` (HTTP 400) pointing to its
  `rebuild(truncate)`. Before, only processor-owned views were refused; a `ViewProjection` bean's reset moved the resume
  point and the projection re-applied events on top of the rows its view already held, so a counter or an insert-only
  view double-counted. A reset that is intended stays available as `EventLog.admin().reset(key, from)`.
- The event-log engine works on a connection pool configured to hand out connections with auto-commit off (for
  example `spring.datasource.hikari.auto-commit=false`, a common Hibernate setting). Its writes outside its own
  transactions assumed auto-commit: on such a pool a parked event's row and a periodic subscription's resume point were
  never committed, and the pool rolled them back on return, so a failed event counted as handled with no parked row. Every
  connection the engine borrows is now switched to auto-commit and handed back with auto-commit off again, as the pool
  gave it; a connection already in auto-commit is untouched. The engine's wake listener no longer hands its connection
  back with auto-commit switched on.
- The shard-owned queue's wake-up listener works on such a pool too. Its `LISTEN` ran in a transaction that never
  committed, so no notification arrived and every owner fell back to the backstop poll, with nothing logged.
- Event-log metrics: stopping one instance of a subscriber no longer removes the meters that another running instance
  of it on the same aggregate type shares (same tags); they are removed when the last one stops. Before, the running
  instance's `failed`/`parked` counters and lag gauge disappeared and came back from zero. A lease loss reported after
  the stop no longer registers meters that nothing removes. New `EventLogObserver.onStarted` (default no-op) pairs with
  `onStopped`.
- A non-exclusive re-subscribe of a key whose old delivery thread is still running (a handler that ignored the
  interrupt and outlived `stop()`) is refused with `IllegalStateException` ("... is already running in this EventLog"),
  as an exclusive one already was. Before, it started a second delivery thread on the same progress row, and events
  were delivered twice.
- An aggregate type whose registration is refused (for example `orders` after `Orders`, which map to the same table)
  no longer stays registered. Before, every later `EventLog.findCausedBy` (and so the adapter's `loadEventsCausedBy`)
  threw `IllegalStateException` for every caller, and a second `registerAggregateType` of it returned without error.
- The wake-up notifier no longer spins a CPU core when a send is interrupted inside the JDBC driver. Before, it
  restored the interrupt flag, so the idle notifier never parked again for the life of the `EventLog`.
- `EventLog.stop()` interrupts every subscription first and then waits for them together, so a shutdown with several
  handlers that ignore interrupts waits one join timeout (30 s) rather than one per stuck subscription. Before, each
  stuck subscription was interrupted only after the previous one's timeout had run out; each still logs its own
  warning naming the subscription.
- The annotated processor base classes deliver the application's own `Tenant` type, read with each aggregate type's
  `TenantSerializer` from the event store's configuration, the one the `EventLogEventStore` adapter writes with. Before,
  every tenant was read as a `TenantId`, so with a `TenantSerializer` bean of your own a handler that cast
  `event.tenant()` to your tenant type threw `ClassCastException` and the event was parked. `EventLogProcessorDependencies`
  has a fifth component, `tenantSerializers`; its three- and four-argument constructors keep `TenantId` tenants. Without
  a `TenantSerializer` bean the starter keeps reading a tenant as a `TenantId` (the single-tenant default would throw on
  an event appended through the `EventLog` with a tenant).
- `onRebuild` and a `ViewProjection.rebuild(Truncate)` get the guarded connection a page handler gets: `commit`,
  `rollback`, `setAutoCommit` and `close` throw. Before, a hook that committed made the clear commit before the
  progress reset, and a crash in between left an empty view resuming at the head. New public
  `PageTransaction.guarded(OpenPage)` gives other code the same guard. A `ViewProjection` whose rebuild fails is
  restarted if it was running; before, it stayed stopped. It is not restarted when its handler outlives the bounded stop:
  the rebuild is refused with an `IllegalStateException`, and you call `start()` once that handler has returned. If the
  restart after a failed rebuild throws an exception (not an `Error`), the projection stays stopped and that exception is
  suppressed in the rebuild's, which is the one thrown. In `ViewProjection.rebuild`, a failed rollback no longer replaces
  the exception that caused it either; it is suppressed in that exception.
- `EventReactor.reset(StartFrom)` also starts a running reactor again when the reset throws, or when
  `StartFrom.head()` finds no progress row (it returns `false`). Before, the reactor stayed stopped until something
  called `start()`. If the start after a failed reset fails too, the reactor stays stopped and that failure is a
  suppressed exception of the one thrown. A reactor whose delivery thread outlives the stop (a reaction that ignores
  interrupts, or one that calls `reset` itself) is, as before, not started again; call `start()` once that reaction has
  returned.
- The admin API's subscription reset refuses a subscription owned by an `EventLogViewProcessor`,
  `EventLogPartitionedViewProcessor` or `EventLogInboxProcessor` running in the application that serves the call
  (`IllegalArgumentException`, naming the processor). Use the view processors' `rebuild()`, which clears the view (or
  purges the queue) in the same transaction; an inbox processor has no `rebuild()`, so replay it with
  `EventLog.admin().reset(key, from)` from the application if that is intended. Before, the reset moved the resume
  point alone: a view that is not idempotent got duplicate rows on the replay.
  `DefaultEventLogSubscriptionsApi` takes the refusal as an optional third argument.
- The Micrometer lag gauge (`essentials.eventlog.subscription.lag`) reads 0 on a node that lost or suspended an
  exclusive subscription's lease, until it owns it again and saves. Before, every standby reported a lag that grew
  without bound (its position froze while the shared cursor moved on), which tripped lag alerts on healthy clusters.
  A stopped subscription's meters are removed from the registry; before, they stayed and its lag kept growing.
  `EventLogObserver` has a new default method, `onStopped(subscriber, aggregateType)`.
- The event-log starter declares the two beans of the old starter it used to drop: the
  `AnnotationBasedInMemoryProjector` (when `eventsourced-aggregates` is on the class path, unless
  `essentials.eventstore.add-annotation-based-in-memory-projector=false`) and
  `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream` (with
  `essentials.eventstore.auto-flush-and-publish-after-append-to-stream=true`). Before,
  `eventStore.inMemoryProjection(type, id, SomeView.class)` threw "Couldn't find an InMemoryProjector" after switching
  to the new engine, and the auto-flush property silently did nothing.

The payload columns are `json`, not `jsonb`: the stored text is the serializer's compact output, byte for byte the
classic engine's. Code that hashes or compares payload text sees no difference after a migration.

Measured on the trading demo (one and two instances): equal throughput, booked latency outside the bursts at or near the
classic engine's (p99 1.14× with one instance, 0.91× with two), about 1.2-1.3× the PostgreSQL CPU and 22 % more
statements per order, and about 19 % less WAL. How it works: `docs/design/event-log.md`; the consumer reference:
`LLM/LLM-postgresql-event-log.md`. (Event store redesign, phases 2-10.)

### 2.8 New event store engine: Micrometer meters (`postgresql-event-log`, `spring-boot-starter-postgresql-event-log`)

**Preview.** `MicrometerEventLogObserver` (package `dk.trustworks.essentials.components.eventlog.observability.micrometer`)
binds the engine's `EventLogObserver` callbacks to Micrometer, with the tags of the old engine's subscription meters
(`subscriber_id`, `aggregate_type`, optional `Module`):

| Meter | Kind | What |
|---|---|---|
| `essentials.eventlog.subscription.lag` | gauge | events between the subscription's saved resume point and the reader's cursor for its aggregate type: the new engine's `DurableSubscriptions_EventOrder_Diff` |
| `essentials.eventlog.subscription.failed` | counter | handler and engine failures (retried or parked after) |
| `essentials.eventlog.subscription.parked` | counter | events parked or held behind a parked head |
| `essentials.eventlog.subscription.lease_lost` | counter | leases an exclusive subscription lost |
| `essentials.eventlog.subscription.page` | timer, tag `outcome` = `committed`/`failed` | in-transaction page time, from opening the page transaction to its commit or rollback |
| `essentials.eventlog.lease.renewal_failed` | counter (no subscriber tag) | lease keeper passes that failed |

Meters are updated per page, read or failure, never per event, from meter instances cached per subscription. The
starter installs the observer when a `MeterRegistry` bean exists and the application declares no `EventLogObserver` of
its own (`essentials.event-log.metrics.enabled=false` switches it off); an application observer replaces it - extend
`MicrometerEventLogObserver` and call `super` to have both. `micrometer-core` is `provided` in the engine and optional in
the starter. `EventLogObserver` gained `onReaderCursor(aggregateType, cursor)` and `nanos` variants of
`onPageCommitted`/`onPageFailed`, all default methods: an existing observer compiles and is still called.

### 2.9 New event store engine starter: tracing and append timing, as on the old engine (`spring-boot-starter-postgresql-event-log`)

**Preview.** The starter now declares the event store interceptors the old starter's `EventStoreConfiguration` declares
(which it drops), under the same conditions and properties: `RecordExecutionTimeEventStoreInterceptor`
(`essentials.eventstore.metrics.enabled` and `.thresholds.*`, module tag from `essentials.tracing-properties.module-tag`)
and, with `management.tracing.enabled=true`, `MicrometerTracingEventStoreInterceptor`
(`essentials.eventstore.verbose-tracing`). `EventLogEventStore` runs them on appends and loads, and runs the tracing
interceptor as a `PersistableEventEnricher`, so an append stores the current trace context (`traceparent`) in each event's
metadata, as the old engine does. Both need Micrometer (and Micrometer Tracing) on the class path; without it nothing is
declared.

### 2.10 New event store engine: per-subscriber TRACE and causation in every processor (`postgresql-event-log`, `postgresql-event-log-processor`)

**Preview.** Each subscription logs per event at TRACE on a logger of its own,
`dk.trustworks.essentials.components.eventlog.Subscription.<subscriber>` (characters outside `[A-Za-z0-9_-]` become `_`):
`delivering <eventType> global_order <n> event_order <m> to <subscriber>`, and `page committed: ...` per in-transaction
page. Switch it on for one subscriber with `logging.level.<that logger>=TRACE`; off, it costs one level check per page.

`EventLogViewProcessor` and `EventLogReactor` now bind `CausationContext` to the delivered event around each handler
call, as `EventLogInboxProcessor` and `EventLogPartitionedViewProcessor` already did: an event a handler appends records
the delivered event as its `caused_by_event_id` (and a command or queued message it sends carries it on). Before, such
events had no cause.

### 2.11 New event store engine: processors read only the event types they handle (`postgresql-event-log-processor`)

**Preview.** `EventLogViewProcessor`, `EventLogReactor`, `EventLogInboxProcessor` and `EventLogPartitionedViewProcessor`
now subscribe with an `EventTypeFilter` built from the payload parameter types of their `@MessageHandler` methods, so
PostgreSQL skips the other event types of the aggregate type. Before, every event was read, deserialized and given its
own page transaction, only to be ignored because no handler took it - the main source of the new engine's extra
database work per event.

- **When it applies:** only when every handled payload type is a final class (a record, an enum, a final class) outside
  the JDK. A handler on an interface, an abstract or other non-final class, `Object` or `String` also receives other
  classes, which an exact-name filter cannot express, so such a processor keeps receiving every event type. The choice
  and its reason are logged at INFO when the processor starts.
- **Existing subscriptions keep their position:** the new filter is stored on the subscription's progress row at the
  next start; nothing behind the position is delivered again.
- **To change it:** override `protected EventTypeFilter eventTypeFilter()` - return `EventTypeFilter.all()` when your
  `JSONEventSerializer` maps stored event type names to classes other than the named ones, or add names to
  `super.eventTypeFilter()`.

### 2.12 New event store engine: parked aggregates retry by themselves (`postgresql-event-log`, `postgresql-event-log-processor`, `spring-boot-starter-postgresql-event-log`, admin API and console)

**Preview.** A parked aggregate no longer waits for an operator. The engine retries it by itself, in the aggregate's
order, forever: first `parkedRetryInitial` (1 s) after it parked, then after each failed retry twice as long, at most
`parkedRetryMax` (5 min). A downstream outage that parked events therefore heals on its own once it ends, at most
about `parkedRetryMax` later. (`7367c9bc0`)

- **Terminal heads wait for an operator.** A head is terminal when it failed with `ParkEventException`. The processors
  (`postgresql-event-log-processor`, and so every base class) now throw `ParkEventException` for an event whose payload
  or metadata text is not JSON at all (blank, truncated), so it parks as terminal at once instead of retrying
  (`4704c1e2c`). An unknown event class, or valid JSON that does not fit the class, keeps retrying, so a rolling
  deployment that brings the class heals it. The latest failure decides: a terminal head whose operator retry fails
  with an ordinary exception retries by itself from then on, and a retrying head that throws `ParkEventException`
  becomes terminal.
- **Settings.** `EventLogSettings.parkedRetryInitial` / `parkedRetryMax`, per subscription on `ErrorSettings` (its
  four-argument constructor is kept); Spring: `essentials.event-log.parked-retry-initial` / `parked-retry-max`.
- **Cost.** Only the running owner retries, at most four due heads per pass, on the same serve path as an operator's
  retry. While nothing is parked or due no extra statement is sent. The schedule lives on the parked row
  (`el_parked_events` gains `retries`, `next_retry_at`, `terminal`, `last_failed_at`, added with
  `ADD COLUMN IF NOT EXISTS`) and is measured by the database's clock, so a new lease owner continues it.
- **Late locking.** Every serve of a parked head, automatic or operator, runs the handler with no lock on the progress
  row and locks it only afterwards. Before, an in-transaction subscription's retry held the progress row while its
  handler ran, the lease renewal waited on it, and a retry slower than `lease-local-stop` (7 s) was rolled back every
  time. A reset during the handler now goes ahead and the retry rolls back.
- **Meters and observer** (`03eb00714`): `essentials.eventlog.subscription.parked.heads{state=retrying|terminal}` (gauge),
  `essentials.eventlog.subscription.parked.retries{origin=auto|operator, outcome=released|failed|deferred}` (counter) and
  `essentials.eventlog.subscription.parked.oldest.age` (time gauge). `EventLogObserver` gains the default methods
  `onParkedRetry` and `onParkedHeads`; `SubscriptionStatus` gains `retryingHeads` and `terminalHeads` (old constructor
  kept, deprecated).
- **Admin** (`d23c91436`, `0de20325e`): `EventLogAdmin.retryAllParked(key)` / `discardAllParked(key)` store the request
  on every parked head of a subscription in one statement (`BulkParkedResult`), and `parkedSummary()` reads every
  subscription's parked heads in one statement. `SubscriptionRow` gains `retryingHeads`, `terminalHeads`,
  `oldestParkedAt`, `nextRetryAt`, `maxRetries`, `lastFailedAt`; `ParkedRow` gains `retries`, `nextRetryAt`,
  `terminal`, `lastFailedAt` (old constructors kept, deprecated). The admin API adds `POST
  .../parked-events/retry-all` and `.../parked-events/discard-all` (`SUBSCRIPTION_WRITER`), so the event-log area has
  nine operations and the contract 69; the API rows carry the same new fields. The console's event-log view shows
  "N terminal - needs action" / "N retrying - self-healing", the oldest parked age, per head its retries, next retry
  and last failure, and *Retry all parked* / *Discard all parked* buttons (discard asks you to type the subscriber).
- **Health indicator** (`a642d7e84`): `EventLogParkedHealthIndicator` (`eventLogParked`) on `/actuator/health`. Retrying
  heads alone report `UP`; a terminal head reports `essentials.event-log.health.terminal-parked-status` (default
  `DOWN`); a failing read reports `DOWN`. The summary is cached for `essentials.event-log.health.cache-ttl` (10 s). Off
  with `management.health.eventLogParked.enabled=false`. `spring-boot-health` is now a `provided` dependency of the
  starter.

**What changes for you:** parked aggregates are released without you once the cause goes away. A
`ParkEventException` you throw for a condition that may pass now makes the head terminal; throw an ordinary exception
instead. On upgrade, a head parked before it has no stored schedule and is **due at once**: every aggregate parked under
an earlier preview build is retried as soon as its subscription runs.

**What to do:** keep `eventLogParked` out of the `liveness` and `readiness` health groups - a terminal park is a data
problem a restart does not fix, and every replica reports it - and alert on it or on
`essentials.eventlog.subscription.parked.heads{state=terminal}` instead. If the composite `/actuator/health` is a probe,
set `terminal-parked-status` to a status the probe ignores or switch the indicator off.

**How to observe it:** a parked head's `nextRetryAt` in the admin API or console, and
`essentials.eventlog.subscription.parked.retries{origin=auto}` counting. Before, a parked aggregate stayed parked until
an operator retried or discarded it.

---

### 2.13 New event store engine: `MessageHandlerInterceptor`s run in every processor (`postgresql-event-log-processor`, `spring-boot-starter-postgresql-event-log`)

**Preview:** part of the new event store engine (§2.7), off by default.

The four processor base classes (§2.5) now run foundation's `MessageHandlerInterceptor`s around each `@MessageHandler`
call, as the classic `EventProcessor` family does, so a handler-level interceptor - `RecordExecutionTimeMessageHandlerInterceptor`
or your own - keeps working after a port. `EventLogProcessorDependencies` gains a `messageHandlerInterceptors` list (empty
from the existing constructors) and `withMessageHandlerInterceptors(List)` for one processor's own list; the starter
fills it with every `MessageHandlerInterceptor` bean. On `EventLogViewProcessor` and `EventLogReactor` the interceptor's
`InvokeMessageHandlerMethod` carries the event as an `OrderedMessage` (key = aggregate id, order = event order,
metadata = the event's plus its event id); a replaced message replaces the payload the handler gets, and a handler's
exception reaches the engine unchanged through the interceptors, so `ParkEventException` still parks at once.
`EventLogInboxProcessor` and `EventLogPartitionedViewProcessor` pass the list to their `PatternMatchingMessageHandler`.
With no interceptors nothing changes.

### 2.14 New event store engine: `@MessageHandler(unitOfWork = …)` in reactors and view processors (`postgresql-event-log-processor`, `spring-boot-starter-postgresql-event-log`)

**Preview:** part of the new event store engine (§2.7), off by default.

`EventLogReactor` now honours `@MessageHandler(unitOfWork = …)` as the classic `EventProcessor` does: a `REQUIRED`
handler (the default) runs, with its interceptors, in a unit of work of its own, committed when it returns and rolled
back when it throws; a `NONE` handler, one that calls an external system, runs in none. The unit of work comes from a
new `UnitOfWorkFactory` in `EventLogProcessorDependencies`, which the starter fills with the application's
`EventStoreUnitOfWorkFactory` (without Spring: `withUnitOfWorkFactory(factory)`; without a factory, reactor handlers run
without a unit of work, as before). The handler's own exception still reaches the engine as thrown, so a
`ParkEventException` parks at once.

**What changes for you:** with the starter, a reactor handler without the attribute now runs in a unit of work - a
repository or an `Inbox`/`Outbox` call there now works, and its writes commit only when the handler returns. Mark a
handler that calls an external system `unitOfWork = UnitOfWorkMode.NONE`.

`EventLogViewProcessor` handlers run in the page's transaction, which also moves the subscription's progress, so a
`NONE` handler there cannot be honoured: `start()` now refuses it with an `IllegalStateException` naming
`EventLogReactor` and `EventLogInboxProcessor` instead of running it inside the transaction without a word.
`EventLogInboxProcessor` already honoured the attribute, and `EventLogPartitionedViewProcessor` already refused `NONE`.

### 2.15 New event store engine: a rolled-back append no longer stalls `CONTIGUOUS` subscribers for up to 100 ms (`postgresql-event-log`, `postgresql-event-log-processor`)

**Preview:** part of the new event store engine (§2.7), off by default.

An append whose transaction rolls back leaves a hole in its aggregate type's `global_order`, and every `CONTIGUOUS`
subscriber of the type waits at that hole until a probe of the running transactions proves nothing can still commit
into it. Those probes were spaced up to `essentials.event-log.hole-probe-wait-max` (100 ms) apart, so every rollback
after an append paused the type's `CONTIGUOUS` subscribers for about 100 ms, although the process that rolled back
knew the hole was dead.

The engine is now told about rollbacks. New `EventLog.afterRollback(Collection<String> aggregateTypes)`, called by
`EventLog.commitCallback()` after a unit of work rolls back (so by `EventLogEventStore` and every unit-of-work path) and
by the Spring synchronization of `EventLogCommits.afterSpringCommit` on a rolled-back transaction, wakes the type's reader
and runs its next two probes at once. Measured from the rollback to a `CONTIGUOUS` subscriber delivering a later commit
above the hole: about 107-114 ms (p50) before, 5-9 ms after. A burst of rollbacks costs at most two extra probes per
type, and a run without rollbacks is unchanged.

It is a hint: a hole still retires only on a probe that proves no writer of it is left, so a call for a transaction
that is still running delays nothing and loses nothing. Other JVMs are not notified and retire the hole on their own
clock, within `hole-probe-wait-max`, as before.

**What changes for you:** nothing with the starter, `EventLogEventStore` or `commitCallback()`. Code that appends on a
connection it rolls back itself can call `eventLog.afterRollback(types)` after `rollback()` to get the same effect.

### 2.16 New event store engine: lock a set of streams before appending (`postgresql-event-log`, `postgresql-event-log-processor`)

**Preview:** part of the new event store engine (§2.7), off by default.

New `EventLog.lockStreamHeads(connection, aggregateType, aggregateIds)` and, for applications on the `EventStore`
adapter, `EventLogEventStore.lockStreamHeads(aggregateType, aggregateIds)` (joins the current unit of work). They lock
the given streams' heads in the caller's transaction, in `aggregate_id` order so two callers with overlapping sets never
deadlock, and return each stream's last event order (`AppendRequest.NEW_STREAM` /
`EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED` for a stream without events, which has no head to lock). This is for "check
for drift, then apply": lock, compare with the versions a preview was made from, then append with the returned orders
in the same transaction. A concurrent append to a locked stream waits for the commit and then loses its optimistic check
without drawing a `global_order`. Detecting the drift through `OptimisticAppendToStreamException` at commit instead
rolls back appends that already drew `global_order` values; those become holes that pause every `CONTIGUOUS` subscriber
of the type until the reader resolves them. If you query the engine's head table yourself for this
(`…tables.headTable()` with `FOR UPDATE`), switch to the new method. Additive; nothing to do on upgrade.

---

### 2.17 Admin console: views contributed by other jars (`spring-boot-starter-admin-ui`)

The admin console had no way for another module to add a view; the only route was to replace its
`AdminUiController` bean and depend on its markup and `admin.js` internals. It now has a small, additive extension
point.

Register a `ContributedAdminView` bean giving an `id`, a `navLabel`, the `requiredRoles` (any one of them, or
`essentials_admin`, shows the view), `scriptUrls` and optional `stylesheetUrls`, an optional `order`, and optional
named `capabilities` (e.g. `write`) for the view's own buttons. The console collects every such bean through the new
`ContributedAdminViews` bean and, for a viewer with a required role, adds a nav entry under a new *Extensions* group,
an empty section, the stylesheets after `admin.css` and the scripts after `admin.js`. A viewer without a required role
gets none of these, not even the script. The script registers the view with
`EssentialsAdmin.registerView(id, {title, subtitle, render})`; `render(ctx)` returns the view's HTML and gets
`ctx.host`, `ctx.can(capability)` and `ctx.refresh()`. `window.EssentialsAdmin` also exports the console's helpers
(`api`, `esc`, `card`, `table`, `tile`, `badge`, `errorState`, `openDialog`, `closeDialog` and others), and is the only
surface a contributed view should use.

Every script and stylesheet URL must be a same-origin path under `/essentials-admin/contrib/<id>/`, served from the
contributing jar's `static/essentials-admin/contrib/<id>/`. An invalid id, a missing role, a duplicate id, or an
absolute, protocol-relative or `..` URL fails startup with a message naming the view. Nav labels are rendered as
escaped text. As with the console's own role flags, the gating is presentation only; the endpoints a view calls
authorize each request themselves. Reference: `LLM/LLM-admin-api.md`, "Admin UI: contributed views".

**What changes for you:** nothing unless you add such a bean. The console's own views are unchanged. If you replaced
`AdminUiController` with your own bean, it keeps working through the existing three-argument constructor and shows no
contributed views; use the new four-argument constructor to show them.

### 2.18 New event store engine: a new processor can start at the head (`postgresql-event-log-processor`)

**Preview:** part of the new event store engine (§2.7), off by default.

A classic `EventProcessor` could override `isStartSubscriptionFromLatestEvent()` to start at the newest event instead of
replaying the history. `EventLogInboxProcessor` and `EventLogPartitionedViewProcessor` had no equivalent, so one added to
a database that already held events processed every past event. All four base classes (`EventLogViewProcessor`,
`EventLogReactor`, `EventLogInboxProcessor`, `EventLogPartitionedViewProcessor`) now have the protected hook
`StartFrom startFrom()`; the view processor and the reactor already had it, and it is now documented on every class.
Return `StartFrom.head()` to start at the aggregate type's head, or `StartFrom.globalOrder(n)` for a fixed position.

It applies only when the subscription has no progress row yet, that is at the processor's first start against the
database. A subscription that already has progress keeps its position whatever the hook returns. A `rebuild()` of a
view or partitioned view started at the head replays from global order 1.

**What changes for you:** nothing; the default is still `StartFrom.beginning()`. When porting a classic processor that
returned `true` from `isStartSubscriptionFromLatestEvent()`, override `startFrom()` to return `StartFrom.head()`.

### 2.19 Closing the books for deciders (`eventsourced-aggregates`, `kotlin-eventsourcing`, `spring-boot-starter-postgresql-event-store`)

Closing the books used to be usable only from a `StatefulAggregate`. The new `ClosingBooksDeciderCommandHandler` is a
`CommandHandler` for a typed `Decider` whose aggregate closes its books. You build it from your `ClosingBooksSetup`
(with the decider's state class as the setup's aggregate implementation type), the event store, the decider and a
`ClosingBooksDeciderRollover`. Commands carry the logical aggregate id, and each one runs against the open
generation's stream:

- The first command that emits events for a new logical aggregate opens generation 1 in the same unit of work. A
  rejected command opens nothing.
- Events are appended at the event order the decider's state was folded to. A command racing a rollover therefore fails
  with an `OptimisticAppendToStreamException` and rolls back. It never lands after a generation's closing events.
- `rollover(logicalId)`, an optional on-access policy (`setOnAccessPolicy`) and the scheduled scan
  (`aggregateLoader()`, `asScanRollover()`) all close a generation the same way. Under the generation lock and in one
  unit of work, they append the rollover's closing events to the old stream, swap the generation, and append its
  opening events, which carry the state forward, to the new stream. A rollover with no closing events is refused.
- A logical aggregate whose generations are all closed is refused with an `IllegalStateException`, instead of starting
  over from the initial state.
- Policies decide on `ClosingBooksDeciderState<STATE>` (`state()`, `eventCount()`), so `BuiltInClosingBooksPolicyEvaluator`
  and `ClosingBooksDecisionPolicies` work unchanged. It implements `HasClosingBooksPeriodId` when your state does.
- Snapshots are not supported on this handler.

The Spring Boot starter's lifecycle validator accepts a `ClosingBooksRolloverProvider` bean in place of a
`TypedClosingBooksNextGenerationFactory`. The handler is one, so registering it as a bean satisfies the check for a
decider state class declared with `@AggregateClosingBooksPolicy`.

The same works for the other two decider styles. All three share one implementation of the generation handling,
`ClosingBooksGenerationStreams`, which you can also use directly for a decider of another shape.

- **`EventStreamDecider`s:** `ClosingBooksEventStreamDeciderCommandHandler` holds all the deciders of one aggregate type,
  and each command goes to exactly one of them. A decider receives only the open generation's events, and those events,
  as a `List`, are also the state that policies and the rollover see. Register the handler on the command bus with
  `commandBus.addCommandHandler(handler)`, not through `EventStreamDeciderAndAggregateTypeConfigurator`: the configurator
  registers the aggregate type on the event store with the logical id type, while a closing-books aggregate type's
  streams are named by generation stream ids.
- **Kotlin deciders:** `ClosingBooksDeciderCommandHandlerAdapter` (package
  `dk.trustworks.essentials.components.kotlin.eventsourcing.closingbooks`), one per decider. All the deciders of one
  aggregate type share the `ClosingBooksGenerationStreams` that `eventListGenerationStreams(...)` builds. Register the
  adapters on the command bus directly, for the same reason. `kotlin-eventsourcing` declares `eventsourced-aggregates` as
  an **optional** dependency, so your class path doesn't change unless you add `eventsourced-aggregates` yourself, which
  closing the books requires.

These deciders only ever see the open generation's events, opening events first. A check such as `events.isEmpty()`
meaning "never created" is no longer true after a rollover, so the opening events must carry whatever the aggregate
type's deciders check in their history.

**What changes for you:** nothing, unless you used `ClosingBooksCommandHandlers.deciderBasedCommandHandler`. It is now
deprecated (§3); move to `ClosingBooksDeciderCommandHandler`.

### 2.20 Order the synchronous subscribers of an event bus (`reactive`)

`@EventHandlerOrder` on an `EventHandler` class decides when `LocalEventBus`, and so `EventStoreEventBus`, calls it among
the synchronous subscribers. It works as `@InterceptorOrder` does for interceptors: the lowest value runs first and the
default is 10. Handlers with the same order run in the order they were added. It is inherited, so it is also found on a
CGLIB-proxied Spring bean. Asynchronous subscribers are not ordered.

**What changes for you:** nothing until you use the annotation; unannotated subscribers keep running in the order they
were added.

### 2.21 Savepoints on the unit of work (`foundation`, `postgresql-event-store`, `spring-postgresql-event-store`)

`HandleAwareUnitOfWork`, and so `EventStoreUnitOfWork`, has `savepoint(name)`, `rollbackToSavepoint(name)` and
`releaseSavepoint(name)`. A savepoint taken on the JDBI `Handle` only rolls the database back: the unit of work still
holds the aggregates a repository registered and the events appended after the savepoint, so the commit persisted the
aggregates' changes and published the events, although their rows were gone. `rollbackToSavepoint` on the unit of work
also takes those back: resources registered since the savepoint are unregistered (none of their lifecycle callbacks
run), and events persisted since are published at neither `BeforeCommit` nor `AfterCommit`. A `markAsRollbackOnly` made
since the savepoint, as a nested `usingUnitOfWork` or `withUnitOfWork` that throws makes, is taken back too, so the unit
of work can still commit; a mark made before the savepoint stays, and so does the rollback-only flag a failing inner
`@Transactional` method sets on the Spring transaction itself. Savepoints nest. All four
Essentials implementations support them (`GenericHandleAwareUnitOfWork`, `EventStoreManagedUnitOfWork` and the two
Spring ones); on another implementation the default methods throw `UnsupportedOperationException`.

Not restored: a resource registered before the savepoint and changed after it. An aggregate loaded before the savepoint
keeps the events applied to it, and they are persisted at commit.

The durable workflow engine (unreleased) now takes its transition and activity savepoints this way. Before, a
transactional activity that appended an event or changed an aggregate and then threw had the event published, or the
aggregate's change persisted, by the transition that recorded the failure, and a transition retried after a lost
optimistic append published the events of the lost try as well. A transactional activity that failed through a nested
unit of work, for example a command sent through the command bus, left the shared unit of work marked rollback-only: the
transition was rolled back, its queue message was deleted, and the step stayed open with no error and no retry. It now
records the failed attempt and follows the step's retry schedule. When an activity catches such a failure and returns,
the transition still cannot commit; the delivery now fails with an `IllegalStateException` saying so, and the queue's
redelivery policy redelivers the message instead of the queue deleting it.
*Preparing a release: leave this paragraph, not the rest of §2.21, out of the published notes until the durable
workflows modules ship (decision P4 in `docs/archive/durable-workflows-implementation-plan.md`).*

**What changes for you:** nothing unless you take savepoints yourself. If you call `handle.savepoint(...)` around code
that appends events or uses a repository, switch to the unit of work's methods.

### 2.22 Durable workflows: purge stopped instances (`durable-workflows`, unreleased)

`DurableWorkflows.purgeStopped(type, stoppedFor, maxInstances)` deletes the instances-view and snapshot rows of
completed, failed and terminated instances of one workflow type whose last history entry is at least `stoppedFor` old,
at most `maxInstances` per call, and returns how many it purged. Before, those rows stayed for good. Nothing is purged
unless you call it. The history in the event log and the instance's head row stay, so a purged id cannot be started
again as a new instance. A diverged instance is never purged. Details: `docs/design/durable-workflows.md`,
*Retention of stopped instances*.

*Preparing a release: leave this entry out of the published notes until the durable workflows modules ship (decision P4
in `docs/archive/durable-workflows-implementation-plan.md`).*

---

## 3. Bug fixes

| Area | Fix | Commit |
|---|---|---|
| New event store engine, preview (`postgresql-event-log`) | Under load, an aggregate type with rolled-back appends could hold its watermark for 1-6 s, so every `CONTIGUOUS` subscription of that type stopped delivering while appends kept coming. When several types were read in one flush, the reader recorded the whole flush's wall time as each type's running-set probe cost, and the probe clock (`cost x 100 x max(1, backends / 10)`) then put the next running-set read seconds out. A hole retires only through a running-set read, so the watermark waited. To observe it: `EventLogObserver.onRead`'s `oldestCandidateAge` climbed to seconds during bursts. Now only a probe measured on its own sets the cost, and a flush of several types keeps the previous one. Nothing to do on upgrade. | phase 10 gate fix |
| New event store engine, preview (`postgresql-event-log`) | Even with an honest probe cost, the probe clock's back-off (`cost x 100 x max(1, backends / 10)`, at most `probeBackoffMax`) put the next running-set read 1.8-3 s out at a 3-5 ms probe and a 60-connection pool. A hole left by a rolled-back append retires only through a running-set read, so the type's watermark - and every `CONTIGUOUS` subscription of it - waited that long. While a hole, range or candidate of a type is outstanding, the wait before its next running-set read is now capped by the new setting `EventLogSettings.holeProbeWaitMax` (Spring: `essentials.event-log.hole-probe-wait-max`), default 100 ms. Outside such holes nothing changes. While holes wait the probes may take more than the cost rule's ~1 % of a core (about 3-5 % per probing reader at a 3-5 ms probe); raise the setting to trade hole latency back for probe cost. Nothing to do on upgrade. | phase 10 gate fix |
| New event store engine, preview (`postgresql-event-log-processor`) | An application on foundation's JDBI unit of work with no Spring on its class path could not append through `EventLogEventStore`. Every append calls `EventLogCommits.afterCommit(unitOfWork, eventLog, type)`, and `EventLogCommits` also held the Spring commit path, whose `TransactionSynchronization` the JVM must load to verify the class, although spring-tx is a `provided` dependency. To observe it: before, the first `appendToStream` without spring-tx on the class path threw `NoClassDefFoundError: org/springframework/transaction/support/TransactionSynchronization`; now it appends and wakes the subscriptions after commit. The Spring code now sits in a package-private class that only `EventLogCommits.afterSpringCommit` loads; Spring applications see no change. If you added spring-tx only to work around this, you can remove it. | this change |
| Aggregate snapshots (`eventsourced-aggregates`) | `DelayedAddAndDeleteAggregateSnapshotDelegate` ran its delayed `aggregateUpdated` and `deleteSnapshots` calls through `CompletableFuture.runAsync` with no executor. That put blocking database work on `ForkJoinPool.commonPool()`, which it shares with parallel streams and every other `runAsync` in the JVM, and any failure was silently dropped with the unobserved future. The work now runs on one virtual thread per operation, named `delayed-aggregate-snapshot`, with at most `availableProcessors - 1` (at least 1) running the delegate at once per instance, so a burst cannot take every database connection. There is no pool, so nothing needs shutting down and nothing stays running once the work is done. A failing operation, or one the executor rejects, is logged at ERROR. To observe it: before, a snapshot write that threw logged nothing and ran on a `ForkJoinPool.commonPool-worker-N` thread; now it logs `[<type>:<id>] Delayed aggregateUpdated failed` with the exception. New: `delegateTo(repository, executor)` and a matching constructor take your own `Executor`, which you own and shut down. Nothing to do on upgrade. | this change |
| Immutable objects (`immutable-jackson3`) | `EssentialsImmutableJacksonModule` wrapped the value instantiator of every bean type in an `ImmutableObjectsValueInstantiator`, including interfaces and abstract classes, and that instantiator asks Objenesis for an instantiator of its type as soon as it is created. Objenesis cannot do that for an interface or an abstract class, so building a deserializer for such a type failed - for example a record or immutable class with a field `Fact fact`, where `Fact` is a (sealed) interface whose implementations are written with `@JsonTypeInfo`. To observe it: `objectMapper.readValue(json, Holder.class)` (or `readValue(json, Fact.class)`) on a mapper with the module registered threw `org.objenesis.ObjenesisException` caused by `UnsupportedOperationException: public java.lang.Object() not a superclass of …Fact`; now it returns the instance, with the concrete type resolved by Jackson's normal polymorphic handling. The module now leaves interfaces and abstract classes to Jackson. Serialized JSON is unchanged. A custom deserializer written to work around this can be removed. | this change |
| Shard-owned queues (`postgresql-queue-shard-owned`, `postgresql-queue-shard-owned-adapter`) | A delayed message (`Message.delayed` / `Message.delayedOrdered`, or a `DurableQueues` delivery delay through the adapter) could be delivered up to the head sweep's back-off (`maxSweepInterval`, 30 s by default) late when its shard already held a delayed row due later, and on the unordered lane also when it was the only message on a quiet shard. The owner learns when its shard's next delayed row comes due only from the head sweep, so after a sweep that saw a row due in two hours, a message delayed by five seconds was noticed only if its hole was still being chased when it came due (at most `maxHolesPerChase` holes, each written off after `holeExpiry`; on the ordered lane the watermark steps over it), and otherwise waited for the next backed-off sweep. Even when the owner did wake at a delayed row's due time, that pass did not run the head sweep, so the row still waited for the sweep's own cadence. Measured with 100 000 workflows each holding a timer two hours out and probe timers five seconds out at 50/s over 16 shards: lateness p50 1.3 ms but p99 4-15 s, and 46 of 4 000 deliveries came from the head sweep (`QueueStatistics.sweepRecoveries`). A lone delayed message on an unordered shard with nothing else in it was worse off still: the cursor read only returns visible rows, so the read its enqueue's notification caused found nothing, and the message waited for the next backed-off sweep however soon it was due. Now the owner also learns the next due time from its cursor reads and keeps the earlier of that and the time it had: on both lanes every cursor read returns it in the same statement as the rows (one index probe, no added statement). A pass that finds a delayed row due runs the head sweep. To observe it: a message delayed by one second, enqueued after a much later one on the same shard or alone on an empty shard, arrived at the next sweep (up to 30 s) before and about one second after enqueueing now. A lower `maxSweepInterval` set to work around this can be raised again. | this change |
| Durable queues (`foundation`, `postgresql-queue`, `springdata-mongo-queue`, `spring-boot-starter-postgresql`) | A queue consumer that stopped - on application shutdown, on `DurableQueues.stop()` or on `DurableQueueConsumer.cancel()` - shut its delivery threads down with `shutdownNow()` and returned at once. Handlers in the middle of their unit of work were interrupted, and the application went on to close the event store and the connection pool under them, so they failed with errors such as `HikariDataSource ... has been closed`, `Socket closed`, `EventLog is not started` or `ClosedByInterruptException` and rolled back. Exactly-once held (the message was redelivered), but a handler caught while committing appends had already drawn its `global_order` identity values, so every rolling restart left `global_order` holes that stalled `CONTIGUOUS` event-log subscriptions until the tail reader retired them. Now a stopping consumer takes no new message, waits for the running handlers to finish and only then returns, so they commit before anything is closed. The wait is bounded by the new `DurableQueues.consumerStopTimeout()` (default `DEFAULT_CONSUMER_STOP_TIMEOUT`, 10 s; `PostgresqlDurableQueuesBuilder.setConsumerStopTimeout` / `PostgresqlDurableQueues.setConsumerStopTimeout`, Spring `essentials.durable-queues.consumer-stop-timeout`); a handler still running after it is interrupted as before, with a WARN naming the queue and consumer. During a Spring shutdown the wait never exceeds what is left of `essentials.life-cycles.shutdown-timeout` (also 10 s by default), so raise both to give long handlers more time. `0` restores the old behaviour. A handler that cancels its own consumer is still interrupted at once. To observe it: before, closing the application context while a handler ran logged those errors and the handler's message was redelivered; now the handler completes, its message is acknowledged, and stop returns after it. Application shutdown can take up to the stop timeout longer while handlers finish. MongoDB queues get the 10 s default (no property yet). | this change `MongoDurableQueues.setConsumerStopTimeout` sets it on MongoDB (no Spring property there). |
| Closing books (`eventsourced-aggregates`) | `ClosingBooksCommandHandlers.deciderBasedCommandHandler` never opened a generation. For a new logical aggregate, `CommandHandler` took the stream id from the decider's first event, which carries the logical id, so the events were appended to the un-numbered stream (e.g. `C-1` instead of `C-1#1`) and no generation row was written. Later commands then found no open generation, and so landed on the same stream. To observe it: after the first successful command, `coordinator.resolveCurrentGeneration(id)` returned empty and `eventStore.fetchStream(type, "<logical id>")` held the events. The method is now deprecated for removal, and its replacement, `ClosingBooksDeciderCommandHandler` (§2.19), opens generation 1. Events already written to an un-numbered stream are not moved: migrate them yourself, or leave them out of the closing-books aggregate. | this change |
| Closing books (`eventsourced-aggregates`) | `DefaultClosingBooksScheduledScanProcessor.builder()` had no default for the clock or the scan retry delay, so `build()` threw `IllegalArgumentException: No clock provided` unless `setClock(...)` and `setScanRetryDelay(...)` were both called. The scan example in the docs called neither. They now default to `Clock.systemUTC()` and `DEFAULT_SCAN_RETRY_DELAY` (5 minutes), as the constructor's documentation implied. Explicit calls can stay. | this change |
| Closing books (`eventsourced-aggregates`) | Closing the books needed Micrometer on the class path even with no `MeterRegistry` configured, although Micrometer is an optional dependency. Each metric call was written as `meterRegistryOptional.ifPresent(meterRegistry -> ...)`, and creating that lambda links the Micrometer types before `ifPresent` looks at the `Optional`. To observe it: in an application without `micrometer-core`, the first call that opens a generation (e.g. `ClosingBooksCoordinator.resolveOrOpenCurrentGeneration`) threw `NoClassDefFoundError: io/micrometer/core/instrument/MeterRegistry`; now it opens the generation. Spring Boot applications normally have Micrometer and saw nothing. If you added `micrometer-core` only to work around this, you can remove it. | this change |
| Batched subscriptions (`postgresql-event-store`) | A batched subscription requested the full number of events its `BatchedPersistedEventHandler.handleBatch` returned after every batch, also after a partial one, so with a handler that returns the maximum batch size (as `EventProcessor`, `ViewEventProcessor` and `PartitionedViewEventProcessor` do when they handle in batches) every partial batch raised the number of events requested and not yet handled. When a batch then waited for its I/O retry, up to that many events were read into memory. The number returned is now an upper limit: after a batch the subscription requests at most what brings the events requested and not yet handled up to `max(eventStorePollingBatchSize, 2 * maxBatchSize)`. Returning 0 now requests 1 event, as the Javadoc has always said; before, it requested none, and the subscription stopped receiving events once the first `eventStorePollingBatchSize` events were handled. To observe it: `EventStoreSubscriptionObserver.requestingEvents` reports smaller numbers after partial batches on a quiet stream. A `BatchedPersistedEventSubscriber` built directly with your own `EventStoreSubscription` implementation has only each single request limited. Nothing to do on upgrade. | `9288ad79a` |
| Unit of work callbacks after a failed commit (`foundation`, `spring-postgresql-event-store`) | When the database commit itself failed, for example because the connection was lost, no `UnitOfWorkLifecycleCallback.afterRollback` ran, so what a callback held for the unit of work was never given back. In the durable workflow engine (unreleased) each failed commit of an activity's claim kept its concurrency permits until the process restarted; an activity type with `maxConcurrent = 1` then never ran again on that instance. *Preparing a release: leave the previous sentence, not the rest of this entry, out of the published notes until the durable workflows modules ship (decision P4 in `docs/archive/durable-workflows-implementation-plan.md`).* `afterRollback` now runs once after a failed commit: with the JDBI unit of work when the commit throws, and in a Spring transaction when it completes with `STATUS_UNKNOWN`. In the Spring case `PersistedEventsCommitLifecycleCallback.afterRollback` and the `AfterRollback` stage of `EventStoreEventBus` now run too, as they already did with the JDBI unit of work when `usingUnitOfWork` or `withUnitOfWork` made the commit. To observe it: register a callback and let the commit fail; `afterRollback` is called, before the fix it was not. With the JDBI unit of work the failed commit now leaves the status `RolledBack`, `beforeRollback` callbacks are not called, and a `rollback()` after it does nothing. **What to check:** the database can have committed a transaction whose commit failed, so an `afterRollback` that writes a compensating change must first check whether the original was written. | `07789b77a` |
| Batched subscriptions (`postgresql-event-store`) | The maximum latency of a batched subscription (`maxLatency`, or `getForwardMaxLatency()` / `getDirectHandlingMaxLatency()` of a processor that handles in batches) was counted from the last event collected, so every new event restarted the wait. With events arriving more often than the maximum latency, a partial batch waited until it was full or the subscription had received all the events it had requested: with `maxBatchSize` 100, `maxLatency` 5 s and one event every 4 s, the first event waited more than 6 minutes, and the resume point did not move meanwhile. It is now counted from the first event of the batch. While a batch is being handled, its retries included, events are collected into the next batch, which is handled when that one ends if its maximum latency has passed by then; before, they could be split into several smaller batches. To observe it: append events steadily, less than `maxLatency` apart; `BatchedPersistedEventHandler.handleBatch` is called about `maxLatency` after the first of them, unless another batch is still being handled. **What to check:** such a stream is now handled in smaller and more frequent batches, each with its own unit of work; raise the maximum latency if you prefer larger batches. | `1b2235180` |
| Batched subscriptions (`postgresql-event-store`) | A batched subscription could lose count of an event that arrived just as a partial batch was taken for handling: the count of collected events was set to 0 although that event was still waiting. The maximum latency check looked at the count, so on a quiet stream the event was not handled, and the resume point did not move past it, until another event arrived or the subscription was restarted. The event itself was not lost. Taking a batch now subtracts only the events it took, so the waiting event counts towards the next full batch, and the maximum latency check no longer depends on the count. To observe it: the last event before a quiet period was occasionally handled only when the next event arrived; now it is handled about `maxLatency` after it arrived, or when the batch being handled then ends. The timing is narrow, so expect to see it rarely. Nothing to do on upgrade. | `036fa35d3` |
| Batched subscriptions (`postgresql-event-store`) | When a batched subscription skipped a failed batch (`SubscriptionErrorPolicy.skip()`, `retryThenSkip(...)` or `AutoResume.skippingAfter(...)`; the default policy does not skip), it requested only 1 event in place of the whole batch. With a `BatchedPersistedEventHandler.handleBatch` that returns the number of events it was given, that demand never came back: once a skipped batch had held all the events requested, the subscription handled 1 event per `maxLatency` until it was restarted, and its lag grew. A handler that returns the maximum batch size recovered after the next batch it handled. A skipped batch now requests as many events as it held, up to the usual limit of `max(eventStorePollingBatchSize, 2 * maxBatchSize)` requested and not yet handled. To observe it: let `handleBatch` return `events.size()`, use the same value for `eventStorePollingBatchSize` and `maxBatchSize`, and let the first full batch fail under `skip()`; the batches after it can now be full, before the fix they held 1 event each. Nothing to do on upgrade. | `a048fc00f` |
| Durable queues (`foundation`, `postgresql-queue`, `springdata-mongo-queue`) | `PostgresqlDurableQueues` and `MongoDurableQueues` ignored the `QueueingSortOrder` given to `getQueuedMessages` and `getDeadLetterMessages`, and so did the Sort choice of the admin console's queue page and the admin API's `sortOrder` on these queues. The database returned the messages in any order it liked, so a page could repeat or miss a message. Both now sort by the time a message was added, and messages added at the same time by id: `ASC` returns the message added first, first, and `DESC` the one added last. To observe it: queue two messages one after the other and call `getQueuedMessages(queueName, DESC, 0, 10)`; it now returns the second one first, before the fix usually the first one. Pages are still read by position, so messages that are added or handled between two reads can shift them. The shard-owned queues are unchanged: they sort queued messages by their id, in the direction asked for, and return dead letters in the order they were dead-lettered, whatever the sort order. The Javadoc of `QueueingSortOrder` and the admin API description now say so; they said that messages are sorted by id. **What to check:** the database now sorts the queue's messages for each page, without an index for it, so reading pages of a very large queue takes longer. | `a80c2091e` |

---

## 4. The `essentials` Claude Code plugin

0.61.1 shipped plugin `0.61.1`. Plugin releases that follow it are listed here, newest first;
the full entries are in [`essentials-plugin/CHANGELOG.md`](../essentials-plugin/CHANGELOG.md).

- **0.61.1-26** — new projects start on Spring Boot 4.1.4, and `/essentials:upgrade` suggests it to a project on an
  earlier 4.1.x patch (§7).
- **0.61.1-25** — the Kafka publisher samples in the event-store and foundation references wait for the broker (§6).
- **0.61.1-24** — the event-store reference gives the new key of the messages the classic event processors queue, and what
  to do before upgrading (§1.1.5).
- **0.61.1-23** — the components reference lists the new event store engine's three modules and its Spring Boot starter,
  marked as preview (§2.3, §2.7).
- **0.61.1-22** — the event-log reference says that a message an `EventLogInboxProcessor` queues also carries its event's
  id under `MessageMetaData.CAUSED_BY_EVENT_ID`, unless the event's metadata already holds that key (§2.5).
- **0.61.1-21** — the event-log reference says that the event-log migration also refuses while a session has
  `track_activities` off (§2.7).
- **0.61.1-20** — the spring-postgresql-event-store reference says that `afterRollback` is also called after a commit
  that failed (§3).
- **0.61.1-19** — the foundation reference says that a rollback to a savepoint also takes back a rollback-only mark made
  since it (§2.21).
- **0.61.1-18** — the event-log reference names the grant that shows the event-log migration every session's
  transactions, `pg_read_all_stats` (§2.7).
- **0.61.1-17** — the event-log reference gives the key of the messages an `EventLogInboxProcessor` queues (§2.5);
  Markdown formatting of the plugin changelog and several references.
- **0.61.1-16** — the event-log reference names a shared `JSONEventSerializer` wrapper as the place to convert old
  event shapes (§6).
- **0.61.1-15** — the foundation reference documents the unit of work's savepoints (§2.21).
- **0.61.1-14** — the `mongodb.version` stack pin moves to 5.17.0 (§7).
- **0.61.1-13** — the reactive reference documents `@EventHandlerOrder` (§2.20), and the postgresql-event-store reference
  what `BeforeCommit` subscribers receive when a subscriber appends events (§1.1.4).
- **0.61.1-12** — the postgresql-queue-shard-owned reference says that a shard-owned `deleteMessage`,
  `acknowledgeMessageAsHandled` and `purgeQueue` join the caller's transaction (§1.1.1).
- **0.61.1-11** — the eventsourced-aggregates and Kotlin event-sourcing references document closing the books for
  `EventStreamDecider`s and Kotlin deciders (§2.19).
- **0.61.1-10** — the event-log reference and trap `ESS-152`: a view fed by several aggregate types can lose writes
  when its handlers read and save whole rows (§5).
- **0.61.1-9** — the eventsourced-aggregates reference documents closing the books with a typed `Decider` (§2.19).
- **0.61.1-8** — the PostgreSQL queue, MongoDB queue and starter references document the consumer stop timeout (§3).
- **0.61.1-7** — the queue references document shard-owned dead-lettering (§1.1.2): `spi.DeadLetterRequested`, the
  adapter's classification as on `PostgresqlDurableQueues`, and the remaining difference for a payload that fails to
  deserialize; and they no longer list `NoClassDefFoundError` as dead-lettered, since every consumer rethrows it as a
  critical error.
- **0.61.1-6** — the event-log reference documents `startFrom()` on every processor base class (§2.18).
- **0.61.1-4** — the admin reference describes the admin console's extension point for contributed views (§2.17).
- **0.61.1-1** — the event-log reference for the new event store engine (preview, §2.7): a new reference,
  `LLM-postgresql-event-log.md`, covering when to choose the engine, the starter, the processor base classes including
  `EventLogPartitionedViewProcessor` (§2.5), consistency and page transactions, porting from the `EventProcessor`
  family, the settings, observability (§2.8-§2.11), parked aggregates that retry by themselves (§2.12), the admin
  operations (69 in all), migration and the known limits; the trap `ESS-148` for a classic processor once the new
  engine is on; `MessageHandlerInterceptor`s in every processor (§2.13) and `@MessageHandler(unitOfWork = …)` per processor (§2.14); and
  the statement that the engine is a preview
  from 0.62.0.

---

## 5. Examples

Not published; listed because they are the reference for how to use the framework.

- **`essentials-trading-demo` runs on either event store engine.** `trading-demo.engine` picks it: `classic` (the
  default) or `event-log`, which the `event-log` profile sets (combine it with the others, e.g. `compose,event-log`, on
  a fresh database - the new engine has its own `el_*` tables and does not read events the classic engine wrote). Every
  processor, view, partitioned view and reaction alike, was ported by one pattern: the projection or reaction keeps its
  class name and holds the handler bodies, engine-neutral, and two thin wrappers - a classic processor and its
  new-engine twin, each a bean on its own engine only - carry the `@MessageHandler`s and call into it. Processor names,
  inbox and queue names, per-account ordering and the partitioned views' every-instance consumption are the same on both
  engines (`config/CLAUDE.md`, "One handler body, two engine wrappers"). The three EF-2 measurement processors in
  `_demo_harness` stay classic-only, and under `event-log` CDC is off, since the new engine does not use it.
  `TradingDemoEventLogIT` starts the whole demo on the new engine and runs a customer from deposit to a filled order
  through all three processor kinds. On the new engine a reaction forwards a whole page of events into its inbox in one
  transaction, the page's, which also moves the subscription's progress, so every event is forwarded exactly once and
  the forward costs one commit per page instead of one per event; the page size is `essentials.event-log.page-size`,
  and for the order flow's two reactions `trading-demo.orders.forwarding.batch-size`, as on the classic engine.
  `trading-demo.views.partitioned-forward-payloads` stays and applies to the classic engine only; on the new engine the
  partitioned views always queue the event payload. Those views, `AccountOverview` and `AccountActivity`, extend the
  framework's `EventLogPartitionedViewProcessor` (§2.5): each page of events is queued in the page's own transaction, so
  every event is queued exactly once, and a rebuild truncates their tables and purges their queues, as the classic
  twins' reset does.

- `essentials-trading-demo`: the operator page `/ops` has a *Make a view fail* card for the new event store engine
  (`event-log` profile). *Fail - retrying* makes the orders view throw on every newly placed order, so the engine parks
  those orders and retries them by itself until the fault is switched off; *Fail - terminal* throws
  `ParkEventException`, so they stay parked until an operator retries or discards them in the admin console (§2.12).

- `essentials-trading-demo` load driver: in a fault run with trading sessions, the steady-state check
  (`booked p99 under 10 s outside bursts, and from 30 s after each`) no longer fails on the burst the fault hit. When no
  10 s bucket lies outside the bursts, the check falls back to "every burst recovered within 30 s"; that fallback now
  skips a burst whose window or 30 s recovery overlaps the fault window plus 30 s, as the bucket check already did,
  since the fault's own recovery check judges it. Before: an F-3 run killed 9 s into an opening burst reported
  `steadyState.passed: false` on that burst's 44 s recovery while the F-3 check passed. After: the burst is listed under
  `steadyState.excludedBursts` and the remaining bursts decide. If every burst is excluded the check fails, with
  `judgedBy` saying nothing was judged.

- `essentials-trading-demo` load driver: two checks no longer fail on measurement artifacts.
  F-4 on the exchange (`every instrument quoted again within 30 s of the exchange answering (or of its market
  opening)`): the restarted exchange simulator resumes its virtual clock from its last stored event, so when no order
  reached it between the session's open and the stop, it comes back at an earlier simulated time with its market closed
  (seen: Monday 09:30 New York back to Sunday 19:00, about 36 real seconds at 1440x) and quotes nothing new until it
  opens. The driver now reads the exchange's clock (`GET /api/clock`) before the stop and after the restart, logs a
  rewind (`the exchange's clock REWOUND: ...`), and measures from the later of the exchange answering and its market's
  next open. Before: the check failed at about 36 s. After: the report's `faults.evidence` shows `clockBeforeStop`,
  `clockAfterRestart`, `clockRewound`, `nextMarketOpen`, `quotesDueFrom` and `quotesBackSecondsAfterDue`, and the check
  passes when quotes return within 30 s of the market opening.
  Steady state (`booked p99 under 10 s outside bursts, and from 30 s after each`): a burst's recovery is judged only by
  the booked buckets inside its own session. Before: when the session's last bucket had no booking (its orders missed
  the close), the next booked bucket was the next session's, and the burst reported a recovery of 249 s, past a weekend.
  After: a burst whose session closed with no booked bucket over 10 s after its end counts as recovered and is listed
  under `steadyState.recoveredBySessionClose`.

- `essentials-trading-demo` load driver: the operator's password is no longer in the driver's log or report. Before,
  the first log line and the `settings` of `target/load-driver/load-<run>.json` held the password given with
  `--operator-password`; both now show `***`. The password can also come from the environment variable
  `LOAD_DRIVER_OPERATOR_PASSWORD`, used when the argument is absent, which keeps it out of the process list. If you ran
  the driver with a real password, delete or edit the logs and reports of those runs, and change the password if any of
  them was shared.

- **New example: `essentials-webshop-demo`, a Kotlin webshop on the new event store engine.** Three bounded contexts
  (`sales`, `shipping`, `payment`) written as `kotlin-eventsourcing` deciders, with JPA read models, a payment
  automation that holds and captures funds through a simulated card gateway (webhook into an `Inbox`, reconciliation
  of unanswered captures), a Kafka publication of shipped orders, a browser shop page and the admin console. It runs
  on the event log (`spring-boot-starter-postgresql-event-log`, `essentials.event-log.enabled: true`): its views
  extend `EventLogViewProcessor` and its automations and publisher `EventLogInboxProcessor`, and the deciders bind to
  `EventLogEventStore` through `DeciderAndAggregateTypeConfigurator` unchanged. It is the only example that uses
  `kotlin-eventsourcing`. Start it with `mvn spring-boot:run -pl :essentials-webshop-demo
  -Dspring-boot.run.profiles=compose` (Docker); `WebshopFlowIT` runs the whole flow against Testcontainers.
  Adding an item to a basket (`POST /api/shopping-baskets/{id}/items`) takes only the product id: the server reads the
  current price from the product's events and answers 409 for a product that was never added. An earlier version
  recorded the price in the request, so a shopper could choose what to pay.
  Its two views fed by several aggregate types, `order_summary_view` and `orders_ready_for_packaging_view`, carry a
  JPA `@Version` column: an `EventLogViewProcessor` runs one subscription per aggregate type, concurrently, so a
  handler that reads, changes and saves a whole row could otherwise overwrite another subscription's concurrent
  change (seen as an order's payment status staying `NOT_REQUIRED` after its hold was placed). With the version
  check the stale write fails and its page is retried. A view of your own with the same shape needs the same - see
  `LLM-traps.md` `ESS-152`.
  The state rows of its two payment automations, `orders_awaiting_hold` and `orders_awaiting_capture`, carry the same
  `@Version` column. An `EventLogInboxProcessor` keeps no order between events of different aggregate types, so with
  more than one consumer on its inbox, two handlers could change one order's row at the same time and one of the changes
  could be lost, which could leave an order whose funds were never held or captured. The demo as configured, on
  `PostgresqlDurableQueues`, has one consumer per inbox across all its instances. An inbox gets several when the
  processor overrides `numberOfParallelInboxMessageConsumers()` to more than 1, or when several instances run on queues
  that keep key order across instances (the shard-owned engine). The version check guards the rows if the demo is
  changed that way or an automation is copied into such a setup: the slower save fails and the inbox redelivers its
  event. The hold automation flushes its save before it calls the gateway, so a handler that read a stale row fails
  before it asks for a hold.
  Its Kafka publisher, `OrderShippedKafkaPublisher`, waits for the broker to accept each record before its handler
  returns. An earlier version ignored the future `KafkaTemplate.send` returns, so the inbox deleted its message while
  the record was only in the producer's memory, and an outage longer than the producer's delivery timeout, or a stop of
  the application, could lose it. A failed send now goes through the inbox's redelivery policy, for about three and a
  half minutes of outage, and is then kept as a dead letter. The handler is `UnitOfWorkMode.NONE`, so it holds no
  database connection while it waits, and the producer's `max.block.ms` and `delivery.timeout.ms` are 10 seconds, so an
  attempt ends before the queue's 30-second `message-handling-timeout`. A handler of your own that calls
  `KafkaTemplate.send` needs the same wait.
  Under the `workflow` profile, `OrderFulfilmentSignals` passes the event's id as the signal id of each signal it sends
  to the `OrderFulfilment` workflow. An inbox can deliver an event more than once; while the order's
  workflow runs, the repeat is now recorded as ignored instead of being a second signal. *Preparing a release: leave
  the part of this entry about the `workflow` profile, not the rest of it, out of the published notes until the durable
  workflows modules ship (decision P4 in `docs/archive/durable-workflows-implementation-plan.md`).*
- **The Kafka publishers of the `postgresql-cqrs`, `postgresql-inbox-outbox` and `mongodb-inbox-outbox` examples wait for
  the broker.** In all three, `ShippingEventKafkaPublisher` ignored the future `KafkaTemplate.send` returns, so the inbox
  (`postgresql-cqrs`) or outbox (the other two) deleted its message while the record was only in the producer's memory,
  and an outage longer than the producer's delivery timeout, or a stop of the application, could lose it. The publisher
  now returns only once the broker has accepted the record. A failed send goes through the redelivery policy and is then
  kept as a dead letter: after about three and a half minutes of outage in `postgresql-cqrs`, after almost two minutes in
  `postgresql-inbox-outbox`, and after about two minutes in `mongodb-inbox-outbox`. In `postgresql-cqrs`, a record that
  cannot be serialized, is too large or is refused as invalid becomes a dead letter at once, and the handler is
  `UnitOfWorkMode.NONE`, so it holds no database connection while it waits. An `Outbox` does not support that mode, so
  the single outbox consumer in `postgresql-inbox-outbox` holds one connection while it waits. The one in
  `mongodb-inbox-outbox` holds none, because it does nothing in MongoDB. All three wait at most 12 seconds for the
  result, and `KafkaConfiguration` sets the producer's `max.block.ms` and `delivery.timeout.ms` to 10 seconds, so an
  attempt ends before the queue's 30-second `message-handling-timeout`. `mongodb-inbox-outbox` had set that timeout to
  5 seconds, and now sets it to 30, so a message whose instance died also takes longer to be delivered again.
  `KafkaConfiguration` also sets `request.timeout.ms` to 4 seconds: Kafka's producer refuses to start when
  `delivery.timeout.ms` is set lower than `linger.ms` plus `request.timeout.ms`, which is 30 seconds by default. If you
  copied one of these publishers, add the same wait and all three producer timeouts, and check that your
  `message-handling-timeout` is longer than an attempt can take.
- **The trading demo's `run-instance.sh` and `run-faults.sh` start on macOS again.** macOS ships bash 3.2, which treats
  an empty array as unbound under `set -u`: `run-instance.sh` stopped with `COMPOSE_FLAGS[@]: unbound variable` whenever
  neither `simulators` nor `observability` was among its profiles, and `run-faults.sh` would stop the same way with a
  single instance. Both now expand those arrays in a form bash 3.2 accepts.
- **`essentials-trading-demo`: under the `event-log,workflows` profiles every real order runs on a durable workflow.**
  `application-workflows.yml` now sets `trading-demo.orders.execution: workflow`, and each placed order starts one
  `OrderExecution` workflow (workflow id = order id) whose activities do the real work: submit the order to the
  configured exchange (the exchange-simulator under `simulators`, the stub otherwise), cancel it there when the customer,
  the end of the day or an operator asks, book each fill on the account and release what is left of the hold or
  reservation once the order has closed. The two processors that did this work, `ExchangeOrderRouter` and
  `OrderLedgerProcessor`, are not started under that property; without it, and on the classic engine, nothing changes.
  Before, the profile's only workflow, `OrderLifecycle`, ran stub steps beside the real order flow, so a simulator fault
  never reached a workflow. Now an exchange outage (`run-faults.sh F-4`) shows as `submit` retries on the admin
  console's *Workflows* page, where *Retry step now* starts the next attempt at once, and an order the exchange cannot be
  reached for within the retry budget (`trading-demo.orders.execution-workflow.*`) is rejected `EXCHANGE_UNAVAILABLE`
  and its hold released, as before. The budget depends on the order type: a limit order is resubmitted for about
  2 minutes (`submit-*`: 2 s doubling to 30 s, 8 attempts), a market order for about 1.75 s (`market-submit-*`:
  250 ms doubling to 2 s, 4 attempts), the same as `ExchangeOrderRouter`: a market order submitted late fills at a
  price the customer never saw. A retried limit order that reaches the exchange after its session closed is rejected
  `MARKET_CLOSED` by the exchange, as any order placed then, and its hold released; the workflow does not hold it for
  the next session. Which fault shows which action:
  `_durable_workflows/CLAUDE.md`, "Try the failure actions". The workflow's queue, `wf:OrderExecution`, runs 16
  handlers per instance (`essentials.workflows.types.OrderExecution.parallel-consumers: 16` in
  `application-workflows.yml`), as `ExchangeOrderRouter` ran 16 inbox consumers: with the default 4 a step waited
  about 1 s in the queue under load before it ran, so an order reached the exchange about 1 s after it was placed. It
  fits the `compose` profile's 60-connection pool, since the router's and the ledger's inbox consumers do not run under
  this profile. Throughput under the load driver with the workflow is not measured yet. `OrderLifecycle` and phase
  11's performance gate are unchanged. *Preparing a release: leave this entry out of the published notes until the
  durable workflows modules ship (decision P4 in `docs/archive/durable-workflows-implementation-plan.md`).*
- **New example: `durable-workflows-reconciliation`, a trade reconciliation import on the durable workflow engine**,
  beside the same import built by hand without it, for comparison. It runs on the durable workflows modules, which are
  not released. *Preparing a release: leave this entry out of the published notes until those modules ship (decision P4
  in `docs/archive/durable-workflows-implementation-plan.md`).*

---

## 6. Documentation

- A new LLM reference, `LLM/LLM-postgresql-event-log.md`, covers the new event store engine (preview, §2.7): when to
  choose it over the classic event store, the starter, the processor base classes, consistency and page transactions,
  porting from the `EventProcessor` family, the settings (including `hole-probe-wait-max`), admin, migration and the
  known limits. The traps index gains `ESS-148`: a classic processor failing start-up once the new engine is on. The
  porting section states plainly what each port keeps: `EventLogInboxProcessor` forwards exactly once, `onRebuild` runs
  once per rebuild with no aggregate type, and `EventLogReactor` is at least once like the classic `EventProcessor`. A contributor reference, `docs/design/event-log.md`, describes the engine as built; its plan documents
  moved to `docs/archive/`. The plugin ships the new reference (§4).
- A new LLM reference, `LLM/LLM-durable-workflows.md`, and a module README, `components/durable-workflows/README.md`,
  cover durable workflows on the event log. Both say that the modules are unreleased. *Preparing a release: leave this
  entry out of the published notes until the durable workflows modules ship (decision P4 in
  `docs/archive/durable-workflows-implementation-plan.md`).*
- The queue LLM docs describe dead-lettering on shard-owned queues (§1.1.2), including the remaining difference from
  `PostgresqlDurableQueues` for a payload that fails to deserialize, and no longer list `NoClassDefFoundError` as a
  permanent error that is dead-lettered: every consumer rethrows it as a critical error. The plugin ships them (§4).
- The admin API's LLM docs gave the contract as 40 operations; it has 67 (the shard-owned queue and event-log
  subscription operations were not counted).
- `LLM/LLM-postgresql-event-log.md` states where old event shapes are converted on the event log (preview, §2.7). The
  starter gives one `JSONEventSerializer` bean to the event store and to the processors, and the processors do not run
  `EventStoreInterceptor`s, so a wrapper around that serializer is the supported shared place for a conversion that is
  the same for every reader; a conversion that differs per subscriber belongs in the handler. The known limits now say
  that there is no upcasting. The plugin ships it (§4).
- **The documented Kafka publishers wait for the broker.** The `EventProcessor` sample (`LLM-postgresql-event-store.md`
  and the `postgresql-event-store` README) and the `Outbox` sample (`LLM-foundation.md` and the `foundation` README)
  ignored the future `KafkaTemplate.send` returns, so a failed send went unnoticed and its message was lost. They now
  wait up to 12 seconds for the result, and the text names the producer timeouts to set with that wait: `max.block.ms`,
  `delivery.timeout.ms` and `request.timeout.ms`. If you copied one of these samples, add the wait and the timeouts. The
  example applications got the same correction (§5). The plugin ships the two LLM references (§4).

---

## 7. Build and tooling

- **MongoDB Java driver 5.17.0** (was 5.13.0) is what Essentials builds and tests against, for four CVEs:
  CVE-2026-118581 (NoSQL injection through a malformed raw BSON document, fixed in 5.14.0), CVE-2026-129933 (NUL
  characters in SASL PLAIN credentials) and CVE-2026-129931 (credentials in connection-string parse errors), both fixed
  in 5.15.0, and CVE-2026-141347 (POJO decoding loads a class named by the document, fixed in 5.16.0). The driver is
  `provided` scope, so **this does not change the version your application runs**: with Spring Boot, set the
  `mongodb.version` property to 5.16.0 or later.
- **Dependency patches.** Essentials builds and tests against the PostgreSQL JDBC driver 42.7.15 (was 42.7.14) and
  Jackson 3.1.10 (was 3.1.7); the persisted JSON format is unchanged. Both are `provided` scope, so your application
  keeps the versions it declares or Spring Boot manages. The other patches are test, contract-check and example
  dependencies: Byte Buddy 1.18.17, XMLUnit 2.14.1, swagger-parser 2.1.49, openapi-diff 2.1.8, snappy-java 1.1.10.13
  and loki-logback-appender 2.1.1.
- **Spring Boot 4.1.4** (was 4.1.2) is what Essentials builds and tests against. It manages Spring Framework 7.0.12,
  Spring Security 7.1.4, Tomcat 11.0.30 and Netty 4.2.22.Final, among others. The supported line is still 4.1.x, and
  your application keeps the Spring Boot version it declares; moving to 4.1.4 is recommended, not required.
