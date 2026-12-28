# PostgreSQL Event Log (new event store engine, preview) - LLM Reference

> Quick reference for LLMs. The new event store engine and its typed processors. **Preview in 0.62.0**: the engine,
> the processor module, the starter and their properties may change in a minor release. The classic event store
> ([LLM-postgresql-event-store.md](LLM-postgresql-event-store.md)) stays the default and fully supported.

## Quick Facts

| Aspect | Details |
|--------|---------|
| **Modules** | `postgresql-event-log` (engine), `postgresql-event-log-processor` (typed API), `postgresql-event-log-migration` (one-way data move), `spring-boot-starter-postgresql-event-log` (auto-configuration) |
| **GroupId** | `dk.trustworks.essentials.components` |
| **Packages** | `dk.trustworks.essentials.components.eventlog` (engine), `…eventlog.processor` (processors, adapter, admin SPI under `…processor.api`), `…eventlog.migration` |
| **Tables** | Prefixed `el_` (`el_progress`, one event table per aggregate type, …) |
| **Status** | Preview, off by default (`essentials.event-log.enabled=false`) |
| **Benefits vs classic + CDC** | Commit-to-handled p50 about 20-31 ms against 171-232 ms; 15-20 % less WAL; no logical replication or gap handling. Throughput and p99 about even (phase-10 gate) |
| **Replaces** | Nothing yet. It runs instead of the classic engine in one application, never beside it on the same aggregate types |

## TOC

- [When to use it](#when-to-use-it)
- [Enabling it with the starter](#enabling-it-with-the-starter)
- [Processors](#processors)
- [Consistency and transactions](#consistency-and-transactions)
- [Porting from the EventProcessor family](#porting-from-the-eventprocessor-family)
- [Settings](#settings)
- [Observability](#observability)
- [Admin](#admin)
- [Migrating existing data](#migrating-existing-data)
- [Known limits](#known-limits)
- [Gotchas](#gotchas)
- [See Also](#see-also)

## When to use it

Choose the classic event store for production systems today. Consider the event log when you can run a preview and
want what it changes. Measured against the classic engine with CDC in the phase-10 load gate (trading demo, one and two
instances): a typical event reaches its handler much sooner after commit - commit-to-handled p50 about 20-31 ms against
171-232 ms - while throughput and p99 latency are about even (on a par, not better); about 15-20 % less WAL per order;
and it gets there without logical replication (no `wal2json`, replication slot or `output_plugin_libraries`) and without
the classic gap machinery. It costs more database CPU (see [Known limits](#known-limits)).

- **Subscriptions without CDC, gap handler or fenced lock.** A subscription follows the database's own transaction
  visibility (a watermark from the `pg_stat_activity` view, counting only this database's writers), so it never skips a late commit and needs no gap handling.
  Exclusive subscriptions run on leases the engine keeps in `el_progress`, not on a `FencedLockManager`.
- **Two consistency modes**, chosen per subscription: `CONTIGUOUS` (strict global order, never above a hole) for read
  models, `FRESH` (every committed event as soon as it is seen, per-aggregate order only) for reactions.
- **Views committed with their resume point.** A view's writes and its progress commit in one page transaction.
- **Retry, page shrinking and parking are the engine's**: a failing event is retried alone, then parked; the rest of the
  stream continues. A parked aggregate **retries by itself** (1 s, doubling to 5 min, forever) unless its head is
  terminal (a `ParkEventException`, or a payload that is not JSON), so a downstream outage heals without an operator.
  Parked events can also be retried or discarded from the admin API, one at a time or all of a subscription's at once. A parked event holds its aggregate:
  a retry or discard hands the head (on a retry) and the events held behind it to the handler, at most `pageSize` per
  transaction (the next one then heads the aggregate with a retry request). A held event that fails becomes the new
  head, after the events before it are applied - retry or discard it next; nothing gets stuck behind a second poison event.

Aggregates and repositories do not change: the starter provides `EventLogEventStore`, an `EventStore`
(`ConfigurableEventStore<EventLogAggregateEventStreamConfiguration>`) that appends to and loads from the event log.
Snapshots and closing books run on it too. What it does not offer: polling (`pollEvents`/`unboundedPollForEvents` throw
`UnsupportedOperationException`), the `EventStoreSubscriptionManager`, CDC, in-transaction event processors and
multi-aggregate-type subscriptions (a processor with several aggregate types runs one subscription per type).

**Start-up refusal.** The engine refuses to start on a database where one connection cannot see another backend's
`backend_xid` in `pg_stat_activity` (`IllegalStateException: The event log cannot start: …`). Grant the
application's database role `pg_read_all_stats`, or stay on the classic event store. It also refuses an event table
whose `global_order` identity has a `CACHE` other than 1.

## Enabling it with the starter

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-postgresql-event-log</artifactId>
</dependency>
<!-- Same provided dependencies as spring-boot-starter-postgresql: PostgreSQL driver, JDBI, Jackson 3, Reactor -->
```

```yaml
essentials:
  event-log:
    enabled: true          # off by default: without it the starter declares nothing
```

Enabled, the starter (`EventLogAutoConfiguration`) declares:

| Bean | Notes |
|------|-------|
| `EventLog` | Started in its bean method, stopped on shutdown. Who creates the schema follows `essentials.schema.mode`: the engine in `create`, the schema harness through `EventLogSchemaContributor` otherwise |
| `EventLogEventStore` (`essentialsEventStore`) | The `EventStore` for repositories. Backs off from an `EventStore` bean of your own |
| Unit-of-work factory, `EventStoreEventBus`, `JSONEventSerializer`, `PersistableEventMapper`, causation beans | Built as the classic starter builds them; each backs off from a bean of your own |
| `PageTransactionSource` | `SpringPageTransactions` with a `PlatformTransactionManager`, else `UnitOfWorkPageTransactions` |
| `EventLogProcessorDependencies` | Constructor argument of the four base classes below; carries each aggregate type's `AggregateIdSerializer` and `TenantSerializer`, from the event store's configuration (the single-tenant default reads a tenant as `TenantId`) |
| `EventLogProcessorLifecycle` | Starts every `ViewProjection` and `EventReactor` **bean** after refresh (registering its aggregate type first) and stops them before the `EventLog` |
| `EventLogSubscriptionsApi` | With `spring-boot-starter-admin-api` and an `EssentialsSecurityProvider` |

**Beside the classic starter.** With `spring-boot-starter-postgresql-event-store` also on the class path, an
`AutoConfigurationImportFilter` removes the classic `EventStoreConfiguration` while `essentials.event-log.enabled=true`.
Its subscription manager, gap handler, CDC beans, `EventProcessorDependencies` and `ViewEventProcessorDependencies` are
then not declared. Snapshot, closing-books and aggregate admin configurations stay and run on `EventLogEventStore`.
With the property unset or `false`, nothing is removed.

**One serializer, and old event shapes.** The starter gives the same `JSONEventSerializer` bean to `EventLogEventStore`
and to `EventLogProcessorDependencies`, so appends, stream loads and every processor (views, reactors, inbox
processors) read and write events through one instance. There is no upcasting, and processors do not run
`EventStoreInterceptor`s, so an interceptor converts only what goes through the `EventStore`. The supported shared place
to convert an old event shape is therefore the serializer: declare a `JSONEventSerializer` bean of your own that wraps
the default one and converts in `deserialize`; the starter backs off and hands your bean to both. Outside Spring, pass
the same instance to the event store and to `EventDeserializer`. Use it for a conversion that is the same for every
reader (a retyped, split or merged field). When subscribers should treat an old event differently, convert in each
handler instead; a central upcaster registry is not planned. `BeforeCommit` subscribers receive the events just
appended, which are already in the current shape.

**Schema modes.** `create`: the engine creates its tables; registering an aggregate type creates that type's tables.
`validate`: the engine's schema is validated when the `EventLog` bean is built, so a missing one fails start-up with
`SchemaValidationException`. `emit`: an aggregate type's tables go into the emitted script, nothing is written to the
database, and no processor is started. `essentials.event-log.initialize-schema=false` drops the schema contributor, for
when a migration tool owns the schema.

## Processors

All four base classes are abstract, live in `dk.trustworks.essentials.components.eventlog.processor`, take their
aggregate types as **strings**, and implement foundation's `Lifecycle`: in Spring the components starter's lifecycle
manager starts them after refresh, as it starts the classic processors (not in schema mode `emit`). Handlers use
foundation's `@MessageHandler` and take the payload, optionally followed by a `DeliveredEvent` (the counterpart of the
classic `PersistedEvent` parameter: aggregate type and id, `eventOrder()`, `globalOrder()`, `eventId()`, metadata,
tenant, timestamp; `aggregateId()` is the type's id class, e.g. `OrderId`, as on the classic engine). The most specific payload type wins; an event with no handler counts as handled. An aggregate type
not yet registered with the `EventLog` is registered (with the engine's default tables) at `start()`.

Overridable hooks on the view processor and the reactor: `consistency()`, `startFrom()` (`StartFrom.beginning()` by
default), `errorSettings()` (`Optional<ErrorSettings>`, empty = engine defaults) and `tenant()` (empty = every tenant).
They are read at the first `start()`, never in the constructor.

**Where a new processor starts: `startFrom()`**, on all four base classes. The default, `StartFrom.beginning()`, makes a
processor added to a database that already holds events handle every one of them. Override it to return
`StartFrom.head()` for a processor that must handle only the events appended after it first starts (the counterpart of
the classic `isStartSubscriptionFromLatestEvent()` returning `true`), or `StartFrom.globalOrder(n)` for a fixed position:

```java
@Override
protected StartFrom startFrom() {
    return StartFrom.head();
}
```

It applies **only when the subscription has no progress row yet**, that is at the first start of that processor name and
aggregate type against the database. Once the row exists its position wins: changing `startFrom()` later, or deploying
it to a processor that already ran, moves nothing (reset the subscription through the admin operations for that). As on
the classic engine, a head processor never backfills the history behind it. `rebuild()` (view and partitioned view)
resets to the `globalOrder(n)` value when that is the start, else to global order 1, so rebuilding a head view replays
every event.

### `EventLogViewProcessor` - a read model, with a rebuild hook

One `ViewProjection` per aggregate type: `CONTIGUOUS`, exclusive (one instance at a time), each page in one transaction
that also moves the resume point.

```java
@Service
public class OrderSummaryView extends EventLogViewProcessor {
    private final EventStoreUnitOfWorkFactory<?> unitOfWorkFactory;

    public OrderSummaryView(EventLogProcessorDependencies dependencies, EventStoreUnitOfWorkFactory<?> unitOfWorkFactory) {
        super("OrderSummaryView", List.of("Orders"), dependencies);
        this.unitOfWorkFactory = unitOfWorkFactory;
    }

    @MessageHandler
    void on(OrderPlaced placed, DeliveredEvent event) {
        // The page's unit of work (or Spring transaction) is bound: the write commits with the page and its resume point
        unitOfWorkFactory.getRequiredUnitOfWork().handle()
                         .execute("INSERT INTO order_summary(order_id, placed_order) VALUES (?, ?)",
                                  placed.orderId().toString(), event.eventOrder().longValue());
    }

    @Override
    protected void onRebuild(ProjectionContext context) {
        context.handle().execute("TRUNCATE order_summary");   // once per rebuild, for every aggregate type
    }
}
```

`rebuild()` replays the view from `startFrom()`: it stops every aggregate type's subscription, then in **one**
transaction of the page source calls `onRebuild(ProjectionContext)` and resets every subscription, so the cleared view
and the reset resume points commit together or not at all, and starts again if it was started. It returns `false`
(and rolls the clear back) when no subscription has progress yet. Call it outside a unit of work; it needs
`UnitOfWorkPageTransactions` or `SpringPageTransactions`, and throws `IllegalStateException` with
`PageTransactionSource.engine()`. `ProjectionContext` offers `handle()` (JDBI), `connection()`, `resource(Class)` and
`transaction()`; `onRebuild` must not end the transaction - its `connection()` is the guarded page connection, so `commit`,
`rollback`, `setAutoCommit` and `close` throw `IllegalStateException` (as in a page handler). The same holds for
`ViewProjection.rebuild(Truncate)`; code of your own that hands an open page to application code can use
`PageTransaction.guarded(OpenPage)`.

### `EventLogReactor` - side effects

One `EventReactor` per aggregate type: `FRESH`, exclusive, **at least once**, progress saved periodically
(`progress-save-interval`). Handlers are not in a page transaction; make them idempotent. As on the classic
`EventProcessor`, a handler runs in a unit of work of its own (`UnitOfWorkMode.REQUIRED`, the default) unless it is
marked `unitOfWork = UnitOfWorkMode.NONE` - do that for a handler that calls an external system.

```java
@Service
public class ShippingNotifier extends EventLogReactor {
    private final Mailer mailer;

    public ShippingNotifier(EventLogProcessorDependencies dependencies, Mailer mailer) {
        super("ShippingNotifier", List.of("Orders"), dependencies);
        this.mailer = mailer;
    }

    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)   // an external call: no transaction held open around it
    void on(OrderShipped shipped, DeliveredEvent event) {
        mailer.sendOnce(event.eventId(), shipped.customerEmail());   // idempotent by event id: a restart may redeliver
    }
}
```

### `EventLogInboxProcessor` - a reaction that keeps its inbox

The counterpart of a classic inbox-based `EventProcessor`. It reads its aggregate types `CONTIGUOUS`, from the
beginning, one instance at a time, and puts each event whose payload a `@MessageHandler` method handles into the
`Inbox` named after the processor. The inbox consumer then calls that method as the classic processor did: payload,
optionally an `OrderedMessage`, `@MessageHandler(unitOfWork = ...)` honoured, `CausationContext` bound to the event,
failures under the inbox's `RedeliveryPolicy`.

```java
@Service
public class PaymentRouterReaction extends EventLogInboxProcessor {
    private final PaymentRouter router;

    public PaymentRouterReaction(EventLogProcessorDependencies dependencies, Inboxes inboxes,
                                 EventStoreUnitOfWorkFactory<?> unitOfWorkFactory, PaymentRouter router) {
        super("PaymentRouterReaction", List.of("Payments"), dependencies, inboxes, unitOfWorkFactory);
        this.router = router;
    }

    @MessageHandler(unitOfWork = UnitOfWorkMode.REQUIRED)
    void on(DepositRequested requested, OrderedMessage message) {
        router.route(requested);
    }
}
```

A page of up to `forwardPageSize()` events is enqueued in one page transaction that also moves the resume point, so
each event is forwarded **exactly once**. The `unitOfWorkFactory` passed in must be the one the page transactions and
the inbox's queues share (in Spring, the transaction-aware one); outside a page the enqueue fails. The forwarded message
carries the payload, is queued under the key `<aggregateType>|<aggregateId>` (`EventLogPartitionedViewProcessor.qualifiedKey`)
and ordered by event order, and carries the event's metadata plus its aggregate type and event id under
`EventLogInboxProcessor.AGGREGATE_TYPE_METADATA_KEY` / `EVENT_ID_METADATA_KEY`, and the event id also under
`MessageMetaData.CAUSED_BY_EVENT_ID` unless the event's metadata already holds that key. A handler's `OrderedMessage.getKey()` is the
plain aggregate id; ask `inbox().hasOrderedMessageQueuedForKey(...)` with the qualified key. Events of two aggregate types
sharing an id have no order between them and may be handled at the same time when more than one consumer, in one instance
or across instances, serves the inbox: a handler that reads and saves one row for both types must guard against a lost
update. Hooks, named as the classic ones without `get`:
`inboxMessageConsumptionMode()`, `numberOfParallelInboxMessageConsumers()`, `inboxRedeliveryPolicy()` (a
`FailoverRedeliveryPolicy` by default), `forwardPageSize()` (the classic `getForwardBatchSize()`; the engine's
`page-size` by default), `errorSettings()`, `startFrom()` (see [Processors](#processors)).

### `EventLogPartitionedViewProcessor` - a view handled on every instance

The counterpart of the classic `PartitionedViewEventProcessor`, for a view keyed by the aggregate whose handlers should run
on every instance. Needs a `DurableQueues` that keeps key order across instances (the shard-owned engine); `start()`
refuses any other, and refuses `@MessageHandler(unitOfWork = UnitOfWorkMode.NONE)`.

```java
@Service
public class AccountOverviewView extends EventLogPartitionedViewProcessor {
    public AccountOverviewView(EventLogProcessorDependencies dependencies, DurableQueues durableQueues,
                               EventStoreUnitOfWorkFactory<?> unitOfWorkFactory) {
        super("AccountOverviewProjection", List.of("Accounts"), dependencies, durableQueues, unitOfWorkFactory);
    }

    @MessageHandler
    void on(AccountOpened e, OrderedMessage message) {   // message.getKey() = plain aggregate id, getOrder() = event order
        ((EventStoreUnitOfWork) messageUnitOfWork()).handle().execute("INSERT ...");
    }

    @Override
    protected void onRebuild(ProjectionContext context) {
        context.handle().execute("TRUNCATE TABLE account_overview");
    }
}
```

One instance at a time reads the events (`CONTIGUOUS`, from `startFrom()`: the beginning by default) and queues each event a handler takes on
`<name>:queue` with one `queueMessages` per page, inside the page transaction: each event is queued **exactly once**. The
`unitOfWorkFactory` must be the one the page transactions and the queues share. Messages match the classic class's
payload messages: key `<aggregateType>|<aggregateId>` (`qualifiedKey`), order = event order, metadata plus
`AGGREGATE_TYPE_METADATA_KEY` / `EVENT_ID_METADATA_KEY` (the classic key names). A classic *reference* message is refused:
drain the queue before switching. Every instance consumes the queue; each message is handled in one unit of work
(`messageUnitOfWork()`) with `CausationContext` bound. Handlers must be idempotent (guard rows with the event order), as on
classic. Hooks: `numberOfParallelQueuedMessageConsumers()`, `durableQueueRedeliveryPolicy()`, `forwardPageSize()`,
`errorSettings()`, `startFrom()`, `onRebuild(ProjectionContext)`.

`rebuild()` stops this instance's consumers, refuses while another instance consumes the queue (stop it everywhere else
first, as for the classic reset), then in one page-source transaction runs `onRebuild`, purges the queue (dead letters
included) and resets the reading side, and restarts. The cleared view, the empty queue and the reset progress commit
together or not at all: the purge joins the transaction's unit of work (the shard-owned `purgeQueue` does since 0.62.0).

### Lambda builders

Without a base class, `ViewProjection.builder(subscriber, aggregateType)` (`.on(Type.class, (event, ctx) -> …)` or
`.onPage((events, ctx) -> …)`, `.transactions(pageTransactionSource)`, `.build(eventLog, serializer)`) and
`EventReactor.builder(subscriber, aggregateType)` (`.on(Type.class, event -> …)`) build the same processors. Declared as
Spring beans, the starter's `EventLogProcessorLifecycle` starts them. Both builders also take `consistency(…)`,
`ownership(…)`, `startFrom(…)`, `eventTypes(EventTypeFilter)`, `tenant(…)` and `errors(ErrorSettings)`.
`ViewProjection.rebuild(Truncate)` and `EventReactor.reset(StartFrom)` reset one subscription.

## Consistency and transactions

| | `CONTIGUOUS` | `FRESH` |
|---|---|---|
| Order | Strict `global_order` of the aggregate type | Per aggregate only |
| Holes (uncommitted or rolled-back orders) | Waits until the hole commits or is known rolled back | Delivers above holes; picks late commits up afterwards |
| Default for | `EventLogViewProcessor`, `EventLogInboxProcessor`, `EventLogPartitionedViewProcessor`, `ViewProjection` | `EventLogReactor`, `EventReactor` |
| Delivery | Exactly once with page transactions (view writes and resume point commit together) | At least once (resume point saved periodically) |

**Page transactions.** A `ViewProjection` handler runs in a transaction opened by a `PageTransactionSource`:
`UnitOfWorkPageTransactions` binds the page's unit of work (`getRequiredUnitOfWork()`, its `Handle`), and
`SpringPageTransactions` opens a `REQUIRES_NEW` Spring transaction. The progress update is the last statement before
the engine commits. A handler cannot commit or roll the page back: the unit of work and the transaction status refuse
it.

**Failures.** A handler exception reaches the engine unchanged: the page is shrunk, the event retried alone
`retry-attempts` times with a doubling backoff, then parked; the stream continues behind it. `ParkEventException`
(engine package) parks at once. That includes an exception the handler throws from a connection of its own (SQLState
`08*`, `SQLTransientConnectionException`, also wrapped): it is retried and parked like any other. Only a failure of the
engine's own work (the page connection lost, beginning or committing the page, the engine's statements) is retried
indefinitely without shrinking and without parking, so a database outage never parks events. There is **no permanent-error list**: an
`IllegalArgumentException` is retried and parked like any other failure.

**Parked aggregates retry by themselves.** A parked aggregate is retried by the engine, in its order, forever: first
`parked-retry-initial` (1 s) after it parked, then after each failed retry twice as long, at most `parked-retry-max`
(5 min). A head is **terminal** - retried only when an operator asks - when it failed with `ParkEventException`; with the
processors (and so the base classes) also when its payload or metadata text is not JSON at all (blank, truncated), which
`EventDeserializer` reports as a `ParkEventException`. An unknown event class, or valid JSON that does not fit the class,
is an ordinary failure and keeps retrying, so a rolling deployment that brings the class heals it. The latest failure
decides: a terminal head whose operator retry fails with an ordinary exception retries by itself from then on, and a
retrying head that throws `ParkEventException` becomes terminal. The schedule is stored on the parked row and measured by
the database's clock, so a new lease owner continues it; a head parked before the upgrade (no stored schedule) is due at
once. Only the running owner retries, at most four due heads per pass, through the same serve path as an operator's
retry; while nothing is parked or due it sends no extra statement. Every serve, automatic or operator, runs the handler
with no lock on the progress row and locks it only afterwards, so a slow retry never delays lease renewals.

**Check for drift, then apply: lock the stream heads.** An application that previews changes and applies them later
locks the affected streams, compares their versions with the ones the preview was made from, and only then appends, in
one transaction:

```java
// Event store adapter, inside a unit of work
Map<OrderId, EventOrder> heads = eventLogEventStore.lockStreamHeads(ORDERS, List.of(orderA, orderB));
if (!heads.equals(preview.versions())) { /* drift: abort or re-preview, nothing appended */ }
eventLogEventStore.appendToStream(ORDERS, orderA, heads.get(orderA), eventsForA);

// Engine, on the caller's connection (autocommit off)
Map<String, Long> versions = eventLog.lockStreamHeads(connection, "Orders", List.of("a", "b"));
eventLog.append(connection, AppendRequest.afterEventOrder("Orders", "a", versions.get("a"), events));
```

- Locks every existing head (`FOR UPDATE`) in one statement in `aggregate_id` order: two callers with overlapping
  sets never deadlock. Held until the transaction ends; never commits.
- Returns every requested id: the last event order, or "no stream" (`AppendRequest.NEW_STREAM` = -1 /
  `EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED`) for a stream without events. Pass the value straight to the append.
- A concurrent append to a locked stream waits; if the locker moved the stream, it loses its optimistic check without
  drawing a `global_order`.
- A stream without events has no head row, so it is **not** locked; a concurrent creation is still caught only by the
  new-stream append's check.
- Do not detect drift by letting the append fail with `OptimisticAppendToStreamException` (`StreamAppendConflictException`
  on the engine): appends earlier in the same transaction have drawn `global_order` values, the rollback turns them into
  holes, and every `CONTIGUOUS` subscriber of the type pauses until the reader resolves them. Never query the engine's
  head table (`el_<type>_heads`) yourself - its layout is not an API.

## Porting from the EventProcessor family

The classic processors do not run on the new engine: there is deliberately no `EventStoreSubscriptionManager` adapter.
Port each one by swapping its superclass:

| Classic | New engine | Notes |
|---------|------------|-------|
| `ViewEventProcessor` (or an in-transaction view) | `EventLogViewProcessor` | Write through `getRequiredUnitOfWork().handle()` as before; it is the page's |
| `EventProcessor` with an inbox | `EventLogInboxProcessor` | Handlers unchanged, including `OrderedMessage` and `unitOfWork = …` |
| `PartitionedViewEventProcessor` | `EventLogPartitionedViewProcessor` | Handlers unchanged (`OrderedMessage`); same queue name and key; drain classic reference messages first |
| `EventProcessor` whose handlers only cause side effects | `EventLogReactor` | `FRESH`, at least once; no inbox, no redelivery policy |

Steps that keep a port small:

1. **Keep the processor name.** Pass the classic processor's name to the constructor, so logs, admin views and the
   inbox name stay the same.
2. **Aggregate types become strings**: `AGGREGATE_TYPES.stream().map(AggregateType::toString).toList()`.
3. **Replace the second handler parameter.** `PersistedEvent` becomes `DeliveredEvent`; a view handler reading
   `OrderedMessage#getOrder()` reads `event.eventOrder().longValue()` instead. Inbox processors keep `OrderedMessage`.
4. **Drop `@IgnoresEventTypes`**: an event without a handler is skipped.
5. **Move `onSubscriptionsReset(AggregateType, GlobalEventOrder)` to `onRebuild(ProjectionContext)`**, which runs once
   per rebuild for all aggregate types together, not once per type.
6. **`getCommandBus()` and `usingUnitOfWork` from the base class** become an injected `CommandBus` and
   `EventStoreUnitOfWorkFactory`.
7. **A `getForwardBatchSize()` override** becomes a `forwardPageSize()` override, and `getNumberOfParallelQueuedMessageConsumers()`
   becomes `numberOfParallelQueuedMessageConsumers()`.
8. **`isStartSubscriptionFromLatestEvent()` returning `true`** becomes a `startFrom()` override returning
   `StartFrom.head()`. Like the classic flag it decides only where a subscription without stored progress starts.

What each port keeps or changes in delivery:

- **Inbox forwarding is exactly once with `EventLogInboxProcessor`**, because the enqueue and the resume point commit in
  the same page transaction. A forwarder you write yourself gets the same guarantee only if it enqueues inside that page
  transaction; one that enqueues in a unit of work of its own, or from a `FRESH` reactor, forwards an event again when
  the page fails after the enqueue.
- **`onRebuild(ProjectionContext)` runs once per rebuild, with no aggregate type**, where `onSubscriptionsReset` ran
  once per type. A ported `onSubscriptionsReset` that cleared only the rows of the type it was given should clear
  everything the view writes.
- **`EventLogReactor` is at least once**, the same contract as the classic `EventProcessor`: after a restart a handler
  may see an event again, so its handlers are idempotent, as they were before. Use `EventLogInboxProcessor` when a
  reaction needs a durable hand-off.

To run both engines from one code base, keep each handler body in an engine-neutral bean with package-private
`on(Handle, Event)` methods, and add two thin wrappers, one per engine, each gated on a property; the trading demo does
this behind `trading-demo.engine` (`examples/essentials-trading-demo`, `config/CLAUDE.md`).

**`MessageHandlerInterceptor`s** run around every `@MessageHandler` call of all four base classes, as on the classic
processors. The starter hands each processor every `MessageHandlerInterceptor` bean through
`EventLogProcessorDependencies`; without Spring, pass them to its constructor, and give one processor another list with
`dependencies.withMessageHandlerInterceptors(list)`. On `EventLogViewProcessor` and `EventLogReactor` an interceptor sees
the event as an `OrderedMessage` keyed by the aggregate id, ordered by the event order, with the event's metadata plus
its event id; replacing the message (`InvokeMessageHandlerMethod.setMessage`) replaces the payload the handler gets,
while a `DeliveredEvent` parameter stays the event as delivered. The handler's exception passes through the interceptors
unwrapped, so a `ParkEventException` still parks. A view processor's interceptor runs inside the page transaction, again
for each retry of the page.

**`@MessageHandler(unitOfWork = …)`:**

| Processor | `REQUIRED` (the default) | `NONE` |
|---|---|---|
| `EventLogReactor` | a unit of work of its own per call, committed when the handler returns, rolled back when it throws (needs the `UnitOfWorkFactory` the starter puts in `EventLogProcessorDependencies`; without one, no unit of work) | none - use it for a handler that calls an external system |
| `EventLogViewProcessor` | the page's transaction, which also moves the subscription's progress | **refused at `start()`**: a view handler cannot leave the page's transaction |
| `EventLogInboxProcessor` | a unit of work per message, as the classic inbox consumer | none |
| `EventLogPartitionedViewProcessor` | a unit of work per message | refused at `start()` |

A reactor handler's exception still reaches the engine as thrown (not wrapped in a `UnitOfWorkException`), so a
`ParkEventException` parks at once. Without Spring, add the factory with `dependencies.withUnitOfWorkFactory(factory)`.

**Not carried over** from the classic processors: the permanent-error list, inbox redelivery and the `RedeliveryPolicy` (except on
`EventLogInboxProcessor` and `EventLogPartitionedViewProcessor`), Reactor, and the `FencedLock` (exclusivity is the engine's lease).

## Settings

Every `EventLogSettings` value is a property under `essentials.event-log.*`, with the engine's defaults. The ones
most often touched:

| Property | Default | Meaning |
|----------|---------|---------|
| `enabled` | `false` | Turns the starter on |
| `initialize-schema` | `true` | Declare `EventLogSchemaContributor`; `false` when a migration tool owns the schema |
| `backstop-interval` | `1s` | How long a caught-up reader waits before reading again without a wake-up |
| `page-size` | `100` | Most events in one page transaction; also `EventLogInboxProcessor`'s default `forwardPageSize()` |
| `retry-attempts` | `3` | Retries of an event failing alone before it is parked |
| `retry-backoff-initial` / `retry-backoff-max` | `10ms` / `10s` | Doubling backoff between those retries, and after an I/O failure |
| `parked-retry-initial` / `parked-retry-max` | `1s` / `5m` | Automatic retry of a parked, non-terminal aggregate: first wait, doubled per failed retry up to the max; forever. Per subscription: `ErrorSettings.parkedRetryInitial` / `parkedRetryMax` |
| `health.cache-ttl` | `10s` | How long `EventLogParkedHealthIndicator` reuses its parked summary |
| `health.terminal-parked-status` | `DOWN` | Health status while any subscription has a terminal parked head (any Spring Boot status code) |
| `progress-save-interval` | `1s` | Periodic resume-point save of `FRESH` reactors |
| `hole-probe-wait-max` | `100ms` | Most time between two running-set probes of an aggregate type while a hole of it waits (a same-JVM rollback probes at once) |
| `cross-jvm-wake-up` | `true` | `NOTIFY`/`LISTEN` wake-ups between instances |
| `lease-duration` / `lease-renewal-interval` / `lease-local-stop` | `15s` / `4s` / `7s` | Exclusive-subscription leases |
| `node-name` | empty | Prefix of the lease owner id, for operators |
| `event-type-indexed`, `tenant-indexed` | empty | Aggregate types that get the opt-in event-type or tenant index for filtered catch-up |

**Hole probes and `hole-probe-wait-max`.** An append that rolls back leaves a hole in the global order, and a hole
holds every `CONTIGUOUS` subscriber of that aggregate type until a probe of the running transactions proves it can no
longer commit. The probe is paced to cost about 1 % of one core across the cluster, which under load can push the next
probe seconds away. `hole-probe-wait-max` caps the wait while a hole waits, so while holes wait the 1 % probe budget
is a **soft target**, not a limit (one probe per 100 ms per reader at the default). Outside holes nothing changes.
Raise it to spend less database CPU on probes; lower it to retire holes sooner.

A rollback in the same JVM does not wait for that clock. When a unit of work that appended rolls back, the commit
callback (`EventLog.commitCallback()`, registered by `EventLogEventStore`, and the Spring synchronization of
`EventLogCommits.afterSpringCommit`) calls `EventLog.afterRollback(types)`: the type's reader is woken and its next two
probes run at once, so the hole retires in a few milliseconds (measured: about 107 ms before, 5-9 ms after, at the
defaults). Code that appends on a connection it rolls back itself calls `afterRollback` after `rollback()`. It is a hint:
the hole still retires only on a probe that proves nothing can commit into it, so a wrong call costs a read, never an
event. Other JVMs are not told and retire the hole on their own clock, within `hole-probe-wait-max`.

## Observability

**Meters.** `MicrometerEventLogObserver` (`…eventlog.observability.micrometer`, needs `micrometer-core`, `provided` in
the engine) implements `EventLogObserver`. The starter installs it when a `MeterRegistry` bean exists and the application
declares no `EventLogObserver` bean; `essentials.event-log.metrics.enabled=false` switches it off. An application
observer bean **replaces** it - to keep both, extend `MicrometerEventLogObserver` and call `super`. Tags: `subscriber_id`,
`aggregate_type`, optional `Module` (`essentials.tracing-properties.module-tag`), as the old engine's subscription meters.

| Meter | Kind | Meaning |
|---|---|---|
| `essentials.eventlog.subscription.lag` | gauge | `max(0, readerCursor - resumeFrom + 1)`: events past the *saved* resume point (the old `DurableSubscriptions_EventOrder_Diff`). A `PERIODIC` subscription saves every `progress-save-interval`, so it reads up to that much behind what was handled |
| `essentials.eventlog.subscription.failed` | counter | every `onError`: handler and engine failures, retried or parked after. Reader failures count under `subscriber_id=eventlog-reader` |
| `essentials.eventlog.subscription.parked` | counter | parked heads and events held behind them |
| `essentials.eventlog.subscription.lease_lost` | counter | leases an exclusive subscription lost |
| `essentials.eventlog.subscription.page` | timer, `outcome=committed\|failed` | in-transaction page time (handler included); periodic subscriptions have no pages |
| `essentials.eventlog.subscription.parked.heads` | gauge, `state=retrying\|terminal` | parked heads the engine retries by itself, and terminal ones only an operator can release. A growing `terminal` needs action |
| `essentials.eventlog.subscription.parked.retries` | counter, `origin=auto\|operator`, `outcome=released\|failed\|deferred` | serves of a parked head: released (applied or discarded), failed again, or deferred (nothing stored: a reset, takeover or change got there first) |
| `essentials.eventlog.subscription.parked.oldest.age` | time gauge | how long the oldest parked head has been parked; 0 when none is |
| `essentials.eventlog.lease.renewal_failed` | counter, no subscriber tag | lease keeper passes that failed |
| `essentials.eventlog.reader.oldest_candidate_age` | time gauge, `aggregate_type` (and `Module`) only | how long the tail reader's oldest unresolved hole candidate has waited; 0 when none. While it grows the type's watermark stands still and every `CONTIGUOUS` subscriber of the type waits: an append that drew a hole has not ended |

The lag reads 0 on a node that lost or suspended an exclusive subscription's lease (another node delivers) until it
owns it again and saves; a stopped subscription's meters are removed once the last instance of that subscriber on that type stops
(`EventLogObserver.onStarted` / `onStopped`, one pair per delivery thread; instances share their meters). An observer that
throws is logged (WARN at most once a minute) and ignored - it never stops delivery.

Meters are cached per subscription and updated per page, read or failure, never per event. The parked meters come from
two `EventLogObserver` callbacks: `onParkedRetry(subscriber, aggregateType, head, auto, outcome, retries, nextIn)` once
per serve of a parked head, and `onParkedHeads(subscriber, aggregateType, retrying, terminal, oldestAge)` whenever the
held set or the retry schedule changes. A handle's `status()` (`SubscriptionStatus`) carries `retryingHeads` and
`terminalHeads` (they add up to `heldAggregates`).

**Health.** With Spring Boot's health support the starter declares `EventLogParkedHealthIndicator` (`eventLogParked`),
which reads every subscription's parked heads in one statement (`EventLogAdmin.parkedSummary()`), cached for
`essentials.event-log.health.cache-ttl` (10 s). Only retrying heads, or none: `UP` (they heal by themselves; the details
list them). A terminal head: `essentials.event-log.health.terminal-parked-status` (default `DOWN`). A failing read:
`DOWN`. The details name per subscription the terminal and retrying counts, the oldest park, the next retry and the last
failure. A terminal park is a data problem that a restart does not fix and every replica reports alike, so **keep
`eventLogParked` out of the liveness and readiness groups**; point alerting at it instead. Switch it off with
`management.health.eventLogParked.enabled=false`.

**A long transaction and the watermark.** A hole in a type's `global_order` is resolved once no transaction that was
running when it appeared can still commit into it. Any transaction of the database that holds an xid (it has written
something) counts at first; after a candidate has waited 1 s the reader asks `pg_locks` which of them hold a
`RowExclusiveLock` on the type's event table, and only those keep holding it. So a long batch job, a migration or a
session idle in a transaction after a write delays a type's `CONTIGUOUS` subscribers by about a second, but an append
of that type that stays open holds them for as long as it runs. To find it: `SELECT l.pid, a.application_name,
a.state, a.xact_start FROM pg_locks l JOIN pg_stat_activity a USING (pid) WHERE l.relation = 'el_<type>_events'::regclass
AND l.mode = 'RowExclusiveLock'`. Read-only transactions never count.

**Tracing and append timing.** As on the old engine, and under its properties: `RecordExecutionTimeEventStoreInterceptor`
(`essentials.eventstore.metrics.enabled`, `.thresholds.*`) always, `MicrometerTracingEventStoreInterceptor` with
`management.tracing.enabled=true` (`essentials.eventstore.verbose-tracing`). The adapter runs the tracing interceptor as
an enricher, so each appended event's metadata carries the `traceparent` of the appending span.

**Per-event TRACE.** Each subscription logs on `dk.trustworks.essentials.components.eventlog.Subscription.<subscriber>`
(characters outside `[A-Za-z0-9_-]`, dots included, become `_`): `delivering <eventType> global_order <n> event_order <m>
to <subscriber>` per event and `page committed: ...` per in-transaction page. Switch it on for one subscriber, e.g.
`logging.level.dk.trustworks.essentials.components.eventlog.Subscription.orders-view=TRACE`; off, it costs one level check
per page.

**Causation.** Every processor base class (`EventLogViewProcessor`, `EventLogReactor`, `EventLogInboxProcessor`,
`EventLogPartitionedViewProcessor`) binds `CausationContext` to the delivered event around each handler call, so an
event a handler appends records it as `caused_by_event_id` (with `essentials.eventstore.causation.enabled`, default on).
A bare `ViewProjection`/`EventReactor` handler does not bind it.

**Event type filter.** Every processor base class subscribes only to the event types its `@MessageHandler` methods
handle - filtered in SQL, so other events cost no page transaction - when every handled payload type is a final class
(record, enum, final class) outside the JDK; with any interface, non-final class, `Object` or `String` handler it
receives every event type, because dispatch also hands subclasses to a supertype handler. Override
`protected EventTypeFilter eventTypeFilter()` to widen it (`EventTypeFilter.all()` when the serializer maps stored type
names to other classes) or add names. A changed filter keeps the subscription's position.

## Admin

`EventLogSubscriptionsApi` (`…eventlog.processor.api`, implementation `DefaultEventLogSubscriptionsApi(securityProvider,
eventLog)`) answers from the database, so any instance sees every instance's subscriptions. Through
`spring-boot-starter-admin-api` it is served as nine operations under `/event-log/subscriptions` (tag
`event-log-subscriptions`): list, get, parked events, reset, retry or discard a parked event, retry all or discard all of a
subscription's parked heads, delete a retired per-instance subscription. The bulk operations
(`EventLogAdmin.retryAllParked` / `discardAllParked`) store the request on every parked head in one statement and return
how many (`BulkParkedResult`: `subscriptionFound`, `requested`, `nudgedLocally`); the node that runs the subscription
serves them a few per pass, terminal heads included. Subscription rows carry `retryingHeads`, `terminalHeads`,
`oldestParkedAt`, `nextRetryAt`, `maxRetries` and `lastFailedAt`; parked rows `retries`, `nextRetryAt`, `terminal` and
`lastFailedAt`. Reads need `SUBSCRIPTION_READER`, changes `SUBSCRIPTION_WRITER`; `ESSENTIALS_ADMIN` does both.
**Reset refuses a view or processor subscription** (`IllegalArgumentException` naming its owner; HTTP 400) - a
`ViewProjection` bean (call its `rebuild(truncate)`), one of an
`EventLogViewProcessor` or `EventLogPartitionedViewProcessor` (call its `rebuild()`, which clears the view, or purges the
queue, in the same transaction; moving the resume point alone would replay into an uncleared view) or an
`EventLogInboxProcessor` (no `rebuild()`: a reset would hand every event to its handlers again; call
`EventLog.admin().reset(key, from)` from the application if that is intended). Only the processors running in the
application that serves the admin call are known: a subscription of a processor that runs only in another application is
not refused, nor is a `ViewProjection` built outside the context. A reset moves the resume point only: nothing a
handler wrote is undone, so a refused view would re-apply events on top of its rows. The starter wires the refusal; by hand it is
`DefaultEventLogSubscriptionsApi(securityProvider, eventLog, key -> Optional<reason>)`.
The admin console (`spring-boot-starter-admin-ui`) shows them under *Event store → Event-log subscriptions*: retrying
and terminal counts, the oldest parked age, per head its retries, next retry and last failure, and *Retry all parked* /
*Discard all parked* buttons. Details:
[LLM-admin-api.md](LLM-admin-api.md).

## Migrating existing data

`postgresql-event-log-migration` moves aggregate types one way from the classic engine's tables to the event log's,
in the same database: `Migration` (`preflight()`, `prepare()`, repeated online `copyEpoch()`, then `cutover()` with
every classic node stopped, and the `verify…()` checks), also as a command line (`MigrationCli`, a YAML config). It
only reads the classic tables. Subscriptions' resume points are imported per mapping (`ImportedSubscription`;
`trustOldResumePoint` keeps the classic value instead of the safe, earlier one). There is no way back after the
cut-over except restoring a backup; rehearse it on a copy first. Each `copyEpoch()` first waits (up to `epochWaitTimeout`) for
the database's older transactions and for every prepared two-phase transaction (`pg_prepared_xacts`): an orphaned
prepared transaction holds the copy until it is committed or rolled back, and is named in the report's blockers.

The migration's role must see the transactions of every session connected to the database, whichever role the session
belongs to; PostgreSQL can hide those of other roles. If it does, run `GRANT pg_read_all_stats TO <role>` for the
migration's role, or migrate as a role that may see all of the sessions. The classic engine's role is enough only if no
session is hidden from it: another role's session, such as a monitoring tool's, can be. While hidden sessions are
connected, `preflight()` refuses with `SESSIONS_HIDDEN` and `copyEpoch()` throws `IllegalStateException`, copying
nothing; both messages name the grant.

They refuse the same way while a session is connected with the PostgreSQL setting `track_activities` off. Such a session
reports its transactions to no role, so the grant does not help: turn the setting on (`postgresql.conf`,
`ALTER DATABASE`, `ALTER ROLE` or the session's own `SET`) and reconnect the session. Both messages then name the setting
and the sessions' roles.

## Known limits

- **Preview.** API, properties and table layout may change in a minor release.
- **More database CPU.** The phase-10 load gate (trading demo, one and two instances) measured about 1.2-1.3× the classic
  engine's PostgreSQL CPU per order and about 22 % more statements, for 15-20 % less WAL and equal throughput. Since
  then the processors read only the event types they handle; a follow-up on 2026-11-20 (4-day trading-demo runs)
  measured 1.04× the classic engine's PostgreSQL CPU per order with one instance and 1.11× with two. Size the database
  for it.
- **Aggregate types are strings** in the processor constructors and builders, not `AggregateType`.
- **No upcasting.** The event revision is only stored. Convert old shapes in a shared `JSONEventSerializer` wrapper or in
  the handler: [Enabling it with the starter](#enabling-it-with-the-starter).
- **No polling, CDC, `EventStoreSubscriptionManager`, in-transaction event processors or multi-type subscriptions.**
- **One `EventLog` per `DataSource`.**

## Gotchas

- ⚠️ **A classic `EventProcessor`, `ViewEventProcessor`, `PartitionedViewEventProcessor` or `InTransactionEventProcessor` bean fails start-up** once
  `essentials.event-log.enabled=true`, before any bean is created, with one line per such bean naming it, its class and
  its port target, for example `Bean 'orderProjection' (com.x.OrderProjection) is an old-engine ViewEventProcessor. With essentials.event-log.enabled=true it must be ported to EventLogViewProcessor - see LLM-postgresql-event-log.md § Porting from the EventProcessor family.`
  Port it (above).
- ⚠️ **A downstream outage the handler calls parks events.** A handler's own connection error is a handler failure:
  after `retry-attempts` retries the event is parked (as the classic Inbox dead-letters). The engine then retries the
  parked aggregate by itself (`parked-retry-initial` doubling to `parked-retry-max`), so it is released once the
  outage ends, up to `parked-retry-max` (5 min) late; lower that for a faster recovery. Do not throw
  `ParkEventException` for a condition that may pass: it makes the head terminal, and only an operator releases it.
- ⚠️ **`stop()` returns after 30 s even if a handler ignores interrupts**, with a WARN; `isRunning()` stays `true`
  until the delivery thread really ends; until then, in the same `EventLog`, a re-subscribe of the same key (exclusive or
  not) and `deleteRetiredInstance` of its row are refused with `IllegalStateException`. `EventLog.stop()` interrupts
  every subscription first and waits for them together, so several stuck handlers cost one timeout, not one each.
- ⚠️ **A reset during a parked retry wins.** Every parked retry, automatic or operator, runs its handler before it locks
  the progress row, so lease renewals never wait on it and a reset meanwhile goes ahead: an in-transaction retry then
  rolls back, while a periodic subscription's retry has already handled the events and delivers
  them again (at least once).
- ⚠️ **Drift detected by a failing optimistic append leaves `global_order` holes.** In a "check, then apply" flow,
  lock the streams with `lockStreamHeads` and compare before appending (see [Consistency and transactions](#consistency-and-transactions)).
- ⚠️ **A view fed by several aggregate types can lose writes, with no error.** Each aggregate type is its own
  subscription, and they run concurrently with no order between them. A handler that reads a row, changes some of its
  columns and writes the whole row back - JPA `findById` then `save`, or a `SELECT` followed by an `UPDATE` of every
  column - can write a copy it read before another subscription's page committed, putting that page's columns back
  to their old values. Make each write safe against a concurrent writer: a JPA `@Version` column (the stale write
  fails, its page rolls back and is retried against the current row; on an existing table give it
  `@ColumnDefault("0")` and `nullable = false` so `ddl-auto: update` can add it), or an `UPDATE` of only the
  handler's own columns, or `INSERT … ON CONFLICT (id) DO UPDATE SET` those columns. Two subscriptions creating the same
  row at once is the same race, seen as a duplicate-key failure that the engine retries. A view with one aggregate
  type has one subscription and is not affected.
- ⚠️ **Payload columns are `json`, not `jsonb`**: the stored text is the serializer's compact output, byte-equal to the
  classic engine's.

## See Also

- [postgresql-event-store](LLM-postgresql-event-store.md) - the classic engine and its `EventProcessor` family
- [spring-boot-starter-modules](LLM-spring-boot-starter-modules.md#event-log-starter-preview) - the starter
- [admin-api](LLM-admin-api.md) - the event-log subscription endpoints
- [foundation](LLM-foundation.md) - `Inbox`, `UnitOfWork`, `@MessageHandler`, `Lifecycle`
- [Traps](LLM-traps.md#ess-148) - ESS-148
