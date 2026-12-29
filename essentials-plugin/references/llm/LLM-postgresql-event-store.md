# PostgreSQL Event Store - LLM Reference

> Full documentation: [README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/postgresql-event-store/README.md)

## Quick Facts

- **Package**: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`
- **Purpose**: Full-featured Event Store with durable subscriptions, gap handling, reactive streaming
- **Key deps**: PostgreSQL, JDBI 3, Jackson, Reactor Core (`provided` scope)
- **Pattern**: Separate table per `AggregateType`
- **Security**: ⚠️ Table/column names use String concatenation - MUST sanitize config values
- **Status**: WORK-IN-PROGRESS

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>postgresql-event-store</artifactId>
</dependency>
```

**Dependencies from other modules**:
- `UnitOfWork`, `UnitOfWorkFactory`, `HandleAwareUnitOfWorkFactory` from [foundation](./LLM-foundation.md)
- `FencedLockManager` from [foundation](./LLM-foundation.md) (for exclusive subscriptions)
- `DurableQueues` from [foundation](./LLM-foundation.md) (for `EventProcessor` inbox)
- `AggregateType`, `EventId`, `EventOrder`, `EventName`, `Tenant` from [foundation-types](./LLM-foundation-types.md)
- `JSONSerializer` from [foundation](./LLM-foundation.md)

## TOC

- [Core Concepts](#core-concepts)
- [Setup](#setup)
- [Hybrid CDC](#hybrid-cdc)
- [Event Operations](#event-operations)
- [Subscriptions](#subscriptions)
- [EventProcessor Framework](#eventprocessor-framework)
- [In-Memory Projections](#in-memory-projections)
- [Gap Handling](#gap-handling)
- [Interceptors & EventBus](#interceptors--eventbus)
- [Event Causation](#event-causation)
- [Multitenancy](#multitenancy)
- [Configuration](#configuration)
- [Gotchas](#gotchas)
- ⚠️ [Security](#security)

## Core Concepts

Base package: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`

| Concept | Type/Class | Description |
|---------|------------|-------------|
| **EventStream** | Logical | Events for `AggregateType` (e.g., "Orders" → `orders_events` table) |
| **AggregateEventStream** | `eventstream.AggregateEventStream<ID>` | Events for specific aggregate instance |
| **EventOrder** | `long` (0-based) | Per-aggregate sequence - **strict ordering guaranteed** |
| **GlobalEventOrder** | `long` (1-based) | Per-AggregateType sequence - **may have gaps/out-of-order** |
| **Typed Events** | Default | Java FQCN - auto deserialize via `event().deserialize()` |
| **Named Events** | Optional | String name - manual JSON via `event().getJson()` |
| **Gap** | Temporary | Missing `GlobalEventOrder` (transient or permanent) |

### Key Classes

Base package: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`

| Class | Package Suffix | Role |
|-------|----------------|------|
| `PostgresqlEventStore` | (root) | Main implementation (implements both `EventStore` and `ConfigurableEventStore`) |
| `PersistableEvent` | `persistence` | Event before storage - created by `PersistableEventMapper` |
| `PersistableEventMapper` | `persistence` | Interface - maps domain events to `PersistableEvent` |
| `PersistedEvent` | `eventstream` | Event after storage with metadata |
| `AggregateEventStream<ID>` | `eventstream` | Stream of events for aggregate instance |
| `EventStoreSubscriptionManager` | `subscription` | Subscription lifecycle management |

### EventStore vs ConfigurableEventStore

| Interface | Purpose | When to Use |
|-----------|---------|-------------|
| `EventStore` | Event operations (`appendToStream`, `fetchStream`, polling, subscriptions) | Injected dependencies in application code |
| `ConfigurableEventStore<CONFIG>` | Extends `EventStore` + register types, projectors, interceptors | Setup/configuration phase |

**Implementation**: `PostgresqlEventStore` implements both.

```java
// Setup phase - use ConfigurableEventStore
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.PostgresqlEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.SeparateTablePerAggregateEventStreamConfiguration;

ConfigurableEventStore<SeparateTablePerAggregateEventStreamConfiguration> eventStore =
    PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()...build();
eventStore.addAggregateEventStreamConfiguration(AggregateType.of("Orders"), OrderId.class);
eventStore.addEventStoreInterceptor(new MyInterceptor());

// Application code - inject as EventStore
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore;

public class OrderService {
    private final EventStore eventStore;
    // ...
}
```

## Setup

### Minimal Configuration

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.gap.PostgresqlEventStreamGapHandler;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.EventStoreSubscriptionObserver;

// 1. JDBI
var jdbi = Jdbi.create(url, user, pass);
jdbi.installPlugin(new PostgresPlugin());

// 2. EventStore components
// Canonical Jackson 3 event serializer (EssentialsObjectMappers configuration: the frozen persisted wire format).
// Need extra modules? new Jackson3JSONEventSerializer(EssentialsObjectMappers.createJackson3ObjectMapper(myModule))
var jsonSerializer = EssentialsJSONEventSerializers.create();
var unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);

var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(
    jdbi, unitOfWorkFactory, new MyPersistableEventMapper(),
    SeparateTablePerAggregateTypeEventStreamConfigurationFactory
        .standardSingleTenantConfiguration(
            jsonSerializer,
            IdentifierColumnType.TEXT,
            JSONColumnType.JSONB
        )
);

// 3. EventStore
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setPersistenceStrategy(persistenceStrategy)
                                     // .setEventStoreEventBus(eventBus) - optional, for in-tx publishing
                                     .setEventStreamGapHandlerFactory(es -> new PostgresqlEventStreamGapHandler<>(unitOfWorkFactory))
                                     .build();

// 4. Register aggregate types - REQUIRED before persisting events
eventStore.addAggregateEventStreamConfiguration(
    AggregateType.of("Orders"), OrderId.class);
```

### PersistableEventMapper Implementation

Interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEventMapper`

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.*;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.components.foundation.types.EventOrder;
import dk.trustworks.essentials.components.foundation.types.EventRevision;
import dk.trustworks.essentials.components.foundation.types.EventTypeOrName;
import dk.trustworks.essentials.components.foundation.types.CorrelationId;

public class MyPersistableEventMapper implements PersistableEventMapper {
    @Override
    public PersistableEvent map(Object aggregateId, AggregateTypeConfiguration config,
                                Object event, EventOrder eventOrder) {
        return PersistableEvent.from(
            EventId.random(),
            config.aggregateType,
            aggregateId,
            EventTypeOrName.with(event.getClass()),    // Typed events
            // EventTypeOrName.with(EventName.of("OrderCreated")),  // Named events
            event,
            eventOrder,
            EventRevision.of(1),
            new EventMetaData(),
            OffsetDateTime.now(ZoneOffset.UTC),
            null,                    // causedByEventId (optional)
            CorrelationId.random(),
            null                     // tenant (optional)
        );
    }
}
```

## Hybrid CDC

Hybrid CDC combines logical replication (`pgoutput` by default, `wal2json` optional) with polling semantics.

**Disabled by default — opt in with `essentials.eventstore.cdc.enabled=true`.** No CDC bean is created without it: no slot, no publication changes, no tailer. Without CDC the event store polls, which is the pre-CDC behaviour.

Enabling also requires, on the database side:
- `wal_level = logical` (server restart; on RDS set `rds.logical_replication` and reboot)
- `max_replication_slots` and `max_wal_senders` with headroom for one slot per pipeline
- a role with `REPLICATION` — the tailer opens its own replication connection
- for `wal2json`, on a server that has `output_plugin_libraries` (PostgreSQL 17.12, 18): `wal2json` added to it, or the slot is refused (`library "wal2json" may not be used as an output plugin`). SQL form quotes each name: `ALTER SYSTEM SET output_plugin_libraries = 'pgoutput', 'test_decoding', 'wal2json'`, then `SELECT pg_reload_conf()`
- for `pgoutput`, a publication covering the event-stream tables; let the framework own it with `cdc.pg-output.publication.auto-manage=true` (`mode: FOR_TABLE_LIST` needs table ownership, `FOR_ALL_TABLES` needs superuser)

If a prerequisite is missing, `cdc.mode=auto` (the default once enabled) keeps the application up and subscribers on polling — so a broken CDC setup costs latency, not correctness, and is easy to miss. Verify via `/actuator/health/cdc` or the admin API's `event-store/cdc/status`. Full checklist: [docs/design/cdc.md §1.1](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/design/cdc.md).

Key classes:

- `cdc.WalReplicationTailer` - consumes logical replication stream into `eventstore_cdc_inbox` or publishes directly. In INBOX mode it writes received messages in batches - one transaction per up to `essentials.eventstore.cdc.wal-replication-tailer.inbox-write-batch-size` (500) messages, at most `inbox-write-max-delay` (50ms) late - and acknowledges the replication stream only after the batch commits; the dispatcher acknowledges published rows a batch at a time too
- `cdc.CdcDispatcher` - converts inbox rows to `PersistedEvent` and publishes live events
- `cdc.CdcEventStore` - chooses hybrid (`ACTIVE`) or polling fallback (`INACTIVE`/`FAILED`)
- `cdc.CdcAvailability` - state machine + metrics (`essentials.cdc.active`, `...fallback_total`, `...warmup_poll_total`, `...start_failures_total`). A poll on the inactive path **before** CDC has ever been active is a warm-up (`warmupPollCount`), not a fallback — subscriptions start before the WAL tailer connects, so this happens on every startup and is not an error. A warm-up subscription moves onto the CDC bus as soon as availability is `ACTIVE`; `essentials.eventstore.cdc.health-check.active-cutback-debounce` (default 60 s) delays only a recovery after an interruption, never the first activation after startup. `fallbackCount` counts polls after CDC had been active - a subscription starting on polling, or a running one switching off the CDC bus - one per subscription per outage; that is the alertable signal. `everActive=false` with a non-zero `warmupPollCount` means CDC never came up. **Interruptions** (`CdcAvailability.interruptions()`, `interruptions` in the admin API CDC status, health details `interruptions.*`, metric `essentials.cdc.interruptions_total`) count outages once each - every departure from `ACTIVE` except a requested stop - and keep the last one's time, reason and recovery time after CDC is active again. The availability `reason` is cleared on recovery, so interruptions are where a dropped replication connection that reconnected on its own shows up

Operational model:
- advisory lock per slot ensures one active tailer per slot (`slotLockAcquired`)
- `CdcMode` controls startup semantics:
  - `require`: fail startup if CDC cannot start
  - `auto`: degrade to polling fallback
- `PgSlotMode` controls slot lifecycle (`CREATE_IF_MISSING`, `REQUIRE_EXISTING`, `RECREATE`, `EXTERNAL`)

Message filtering/conversion:
- `pgoutput` is the default plugin and requires a publication (default: `essentials_cdc_publication`)
- only configured aggregate event stream inserts are converted
- non-insert pgoutput messages are ignored by the EventStore CDC path

Poison handling:
- conversion failures mark inbox row `POISON`
- global orders are extracted and registered as permanent gaps
- `CdcPoisonNotifier` (e.g. `SubscriptionResetOnPoisonNotifier`) can reset resume points backward

Design reference:

- [Hybrid CDC design](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/design/cdc.md)

## Event Operations

**All operations require `UnitOfWork` or Spring Managed transaction**. See [foundation UnitOfWork](./LLM-foundation.md#unitofwork-transactions).

### Append Events

```java
import dk.trustworks.essentials.components.foundation.types.AggregateType;

var orders = AggregateType.of("Orders");

// Without concurrency control
eventStore.unitOfWorkFactory().usingUnitOfWork(() -> {
    eventStore.appendToStream(orders, orderId,
        new OrderCreated(orderId, customerId),
        new ProductAdded(orderId, productId, 2));
});

// With optimistic concurrency (recommended)
eventStore.appendToStream(orders, orderId,
    EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED,
    new OrderCreated(orderId, customerId));

eventStore.appendToStream(orders, orderId,
    EventOrder.of(0),  // Expect event 0 exists
    new ProductAdded(orderId, productId, 2));
```

**Exception**: `OptimisticAppendToStreamException` if concurrent modification.

### Fetch Events

```java
// Complete stream
Optional<AggregateEventStream<OrderId>> stream =
    eventStore.fetchStream(orders, orderId);

stream.ifPresent(s -> {
    List<PersistedEvent> events = s.eventList();
    Optional<EventOrder> lastOrder = s.eventOrderOfLastEvent();
    boolean isPartial = s.isPartialStream();
});

// From specific event order
var partial = eventStore.fetchStream(orders, orderId, EventOrder.of(5));

// By global order range
Stream<PersistedEvent> events = eventStore.loadEventsByGlobalOrder(
    orders, LongRange.from(100, 200));
```

### Deserialize Events

```java
// Typed events (default)
PersistedEvent pe = ...;
Object event = pe.event().deserialize();
if (event instanceof OrderCreated oc) { /* handle */ }

// Named events
if (pe.event().getEventName().isPresent()) {
    String name = pe.event().getEventName().get().toString();
    String json = pe.event().getJson();
    // Manual parsing
}

// Bulk deserialization (from eventsourced-aggregates module)
import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamEvolver;

List<OrderEvent> events = EventStreamEvolver.extractEventsAsList(
    stream.eventList(), OrderEvent.class);
```

### Renaming or moving an event class

A typed event is stored under its Java class name: the `event_type` column holds `FQCN:` followed by
`Class.getName()`, the binary name, so a type nested in its sealed parent is stored as
`com.acme.orders.events.OrderEvent$OrderPlaced`. Reading the event back loads that class by name
(`EventType.toJavaClass`), and nothing maps an old name to a new one. A queued message carrying the event
(an `Inbox`, a `DurableQueues` queue) records the same name in `message_payload_type`.

So renaming an event class, moving it to another package, or moving a nested type out to a top-level file
(or the reverse) changes the stored name. Every event already stored under the old name then fails with
`LoadingClassFailedException: Failed to load class '…'` when its aggregate is loaded or a subscription
reaches it.

- Treat the binary name of a persisted event type as stored data, like its JSON property names.
- Splitting a file of top-level Kotlin classes into one file per class in the same package keeps every
  name. That move is safe.
- To change a name anyway, rewrite the stored values in the same release, before the new code reads them:
  `event_type` in each event stream table that holds the type, and `message_payload_type` for queued
  messages that are still pending or dead-lettered. Rehearse it on a copy of real data.

### PersistedEvent API

Interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent`

| Method | Type | Description |
|--------|------|-------------|
| `eventId()` | `EventId` | Unique identifier |
| `eventOrder()` | `EventOrder` | Per-aggregate (0-based) |
| `globalEventOrder()` | `GlobalEventOrder` | Per-type (1-based) |
| `aggregateType()` | `AggregateType` | Type classification |
| `aggregateId()` | `Object` | Instance ID |
| `event()` | `EventJSON` | Call `.deserialize()` or `.getJson()` |
| `timestamp()` | `OffsetDateTime` | UTC timestamp |
| `correlationId()` | `Optional<CorrelationId>` | Correlation tracking |
| `tenant()` | `Optional<Tenant>` | Multi-tenancy |

## Subscriptions

Interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.EventStoreSubscriptionManager`

### Setup SubscriptionManager

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.*;

var subscriptionManager = EventStoreSubscriptionManager.builder()
    .setEventStore(eventStore)
    .setEventStorePollingBatchSize(10)
    .setEventStorePollingInterval(Duration.ofMillis(100))
    .setFencedLockManager(fencedLockManager)  // Required for exclusive
    .setSnapshotResumePointsEvery(Duration.ofSeconds(10))
    .setDurableSubscriptionRepository(
        new PostgresqlDurableSubscriptionRepository(jdbi, eventStore))
    .build();

subscriptionManager.start();
```

Resume points are saved every `snapshotResumePointsEvery` (builder default 1s), and only those that changed are written.
After an ungraceful stop, events handled since the last save are redelivered. To bound that by count as well as time,
opt in with `.setSnapshotResumePointsAfterEvents(n)`: a resume point that has moved `n` global orders past its last
save is written early. The check runs in memory every tenth of `snapshotResumePointsEvery`, kept between 50 ms and
1 s. `0` (default) disables it.

### Subscription Types

| Type | Transaction | Exclusive | Resume Points | Use Case |
|------|------------|-----------|---------------|----------|
| **Async** | Out-of-tx | No | Yes | External integrations |
| **Exclusive Async** | Out-of-tx | Yes (FencedLock) | Yes | Single processor |
| **In-Transaction** | Same tx | No | No | Consistent projections |
| **Exclusive In-Tx** | Same tx | Yes (FencedLock) | No | Critical projections |

### Async Subscription

Handler interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.PersistedEventHandler`

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.*;
import dk.trustworks.essentials.components.foundation.types.*;

subscriptionManager.subscribeToAggregateEventsAsynchronously(
    SubscriberId.of("EmailNotifier"),
    AggregateType.of("Orders"),
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,  // onFirstSubscriptionSubscribeFromAndIncluding
    Optional.empty(),  // tenant filter
    new PatternMatchingPersistedEventHandler() {
        @SubscriptionEventHandler
        void handle(OrderCreated event, PersistedEvent metadata) {
            sendEmail(event.customerId);
        }
    }
);
```

- **Resume Points**: Tracks last processed `GlobalEventOrder`
- **First Subscription**: `onFirstSubscriptionSubscribeFromAndIncluding` only applies when no resume point exists
- **Handler failures**: by default retried, then the subscription stops at the event and resumes by itself until it succeeds - see [Direct async subscribers retry, stop and resume at a failing event](#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event)

### Exclusive Async Subscription

```java
subscriptionManager.exclusivelySubscribeToAggregateEventsAsynchronously(
    SubscriberId.of("InventoryManager"),
    AggregateType.of("Orders"),
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,
    Optional.empty(),
    new FencedLockAwareSubscriber() {
        public void onLockAcquired(FencedLock lock, SubscriptionResumePoint resumePoint) {}
        public void onLockReleased(FencedLock lock) {}
    },
    new PersistedEventHandler() {}
);
```

### In-Transaction Subscription

Handler interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.TransactionalPersistedEventHandler`

```java
// Non-exclusive
subscriptionManager.subscribeToAggregateEventsInTransaction(
    SubscriberId.of("OrderProjection"),
    AggregateType.of("Orders"),
    Optional.empty(),
    new TransactionalPersistedEventHandler() {
        public void handle(PersistedEvent event, UnitOfWork uow) {
            // Runs in SAME tx - exception rolls back entire tx
            updateProjection(event, uow);
        }
    }
);

// Exclusive
subscriptionManager.exclusivelySubscribeToAggregateEventsInTransaction(
    SubscriberId.of("CriticalProjection"),
    AggregateType.of("Orders"),
    Optional.empty(),
    new FencedLockAwareSubscriber() {},
    new PatternMatchingTransactionalPersistedEventHandler() {}
);
```

**No Resume Points**: Events processed synchronously within `appendToStream` transaction.

### Pattern Matching Handlers

**PatternMatchingPersistedEventHandler** (async):

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.*;

public class OrderHandler extends PatternMatchingPersistedEventHandler {
    @SubscriptionEventHandler
    void handle(OrderCreated event) {}  // Event only

    @SubscriptionEventHandler
    void handle(ProductAdded event, PersistedEvent metadata) {}  // Event + metadata

    @SubscriptionEventHandler
    void handle(String json, PersistedEvent metadata) {}  // Named events (raw JSON)

    @Override
    public void onResetFrom(EventStoreSubscription sub, GlobalEventOrder order) {
        // Clear projections on reset
    }
}
```

**Unmatched Events**: Default throws `IllegalArgumentException`. Call `allowUnmatchedEvents()` to ignore or override `handleUnmatchedEvent(...)`.

**PatternMatchingTransactionalPersistedEventHandler** (in-tx):

```java
public class OrderProjection extends PatternMatchingTransactionalPersistedEventHandler {
    @SubscriptionEventHandler
    void handle(OrderCreated event, UnitOfWork uow) {}

    @SubscriptionEventHandler
    void handle(ProductAdded event, UnitOfWork uow, PersistedEvent metadata) {}

    @SubscriptionEventHandler
    void handle(String json, UnitOfWork uow, PersistedEvent metadata) {}  // Named events
}
```

**Unmatched Events**: Same as async version.

### Batched Subscription

```java
subscriptionManager.batchSubscribeToAggregateEventsAsynchronously(
    SubscriberId.of("Analytics"),
    AggregateType.of("Orders"),
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,
    Optional.empty(),
    100,                      // max batch size
    Duration.ofSeconds(5),    // max latency
    events -> analyticsService.processBatch(events)
);
```

## EventProcessor Framework

Base package: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor`

### Choose Processor

| Processor | Processing | Exclusive | Latency | Consistency | Replay | Best For |
|-----------|-----------|-----------|---------|-------------|--------|----------|
| `EventProcessor` | Async (Inbox) | Yes | Higher | Eventual | Yes | External integrations, long ops |
| `InTransactionEventProcessor` | Sync (in-tx) | Configurable | Lowest | Strong | No | Consistent projections |
| `ViewEventProcessor` | Async Direct + queue on failure | Yes | Low | Eventual | Yes | Low-latency views |
| `PartitionedEventProcessor` | Async (Inbox), handlers on every instance | Reader only | Higher | Eventual, per-aggregate order only | Yes (stopped everywhere) | Spreading handler work; shard-owned engine only |
| `PartitionedViewEventProcessor` | Async (queue), handlers on every instance | Reader only | A few ms | Eventual, per-aggregate order only | Yes (stopped everywhere) | Views keyed by aggregate, spread over instances; shard-owned engine only |

Note: All `@MessageHandler` annotated methods accept an optional `OrderedMessage` parameter as 2. parameter.

Note: the processors that queue events queue each under the key `<aggregateType>|<aggregateId>`
(`PartitionedViewEventProcessor.qualifiedKey(...)`), ordered by event order; handlers see the plain id as
`OrderedMessage.getKey()`. Events of two aggregate types sharing an id have no order between them. **Up to 0.61.1**
`EventProcessor`, `PartitionedEventProcessor` and `ViewEventProcessor` used the plain aggregate id. Messages queued then keep
that key through retries and dead letters and are still handled, but a newer event of the aggregate can be handled before
them; and an old instance cannot resolve a message a new one queued (it normally dead-letters). Before upgrading: let
`Inbox:<processorName>` / `<processorName>:queue` run empty, resolve their dead letters, and stop every old instance before
starting a new one.

Note: `@MessageHandler(unitOfWork = UnitOfWorkMode.NONE)` runs a handler with no `UnitOfWork` — and therefore no database connection — held, for handlers doing blocking I/O. Supported by `EventProcessor` only; see [Blocking I/O in a handler](#blocking-io-in-a-handler-unitofworkmodenone).

### EventProcessor (Inbox-based)

For asynchronous external system integrations (Kafka, email, webhooks), long-running operations, operations needing retry. Events queued to `Inbox` with configurable parallelism and redelivery.
Only supports exclusive processing.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.EventProcessor;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode;

public class ShippingKafkaPublisher extends EventProcessor {
    @Override
    public String getProcessorName() { return "ShippingKafkaPublisher"; }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("ShippingOrders"));
    }

    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)       // no database connection held during the wait
    void handle(OrderShipped event) throws Exception {
        kafkaTemplate.send("shipping", event)
                     .get(12, TimeUnit.SECONDS);            // wait until the broker has accepted the record
    }

    @Override
    protected RedeliveryPolicy getInboxRedeliveryPolicy() {
        return RedeliveryPolicy.exponentialBackoff(
            Duration.ofMillis(200), // initialRedeliveryDelay
            Duration.ofMillis(200), // followupRedeliveryDelay
            1.1d,                   // followupRedeliveryDelayMultiplier
            Duration.ofSeconds(3),  // maximumFollowupRedeliveryDelayThreshold
            20);                    // maximumNumberOfRedeliveries
    }
}
```

**Wait for the send result.** `KafkaTemplate.send` returns before the broker has the record, and the inbox deletes its
message when the handler returns. Without the wait, a failed send goes unnoticed and the event is lost. With it, a
failed send throws and the `RedeliveryPolicy` applies. Set the producer's timeouts to fit the wait:

- `max.block.ms` (how long `send` itself can block) plus the wait stays below the queue's `message-handling-timeout`
  (30 s by default), and `delivery.timeout.ms` stays below the wait. For the 12 s wait above, 10 s for each.
- `request.timeout.ms`, for example 4 s. With its default of 30 s the producer refuses to start when
  `delivery.timeout.ms` is set to 10 s: it must be at least `linger.ms` plus `request.timeout.ms`.

The record can be sent more than once, so its consumers must tolerate duplicates. See
[Blocking I/O in a handler](#blocking-io-in-a-handler-unitofworkmodenone).

**Features**: Exclusive (`FencedLock`), ordered per-aggregate (`OrderedMessage` via `Inbox`), redelivery (`RedeliveryPolicy`), command handling (`@CmdHandler` via `DurableLocalCommandBus`).

A handler that fails throws; see [Handler failures](#handler-failures) for redelivery, dead letters and what to alert on.

#### Throughput: inbox consumers and the batched forward

Two knobs, and they only pay together. `getNumberOfParallelInboxMessageConsumers()` (default 1) sets how many threads
handle the inbox; with `MessageConsumptionMode.SingleGlobalConsumer` (the default) one aggregate's messages still stay
in order on any number of them. `getForwardBatchSize()` (default 1, event by event) lets the processor's exclusive
subscription hand events over in batches and forward each batch to the inbox in one unit of work, together with the
resume point, instead of committing per event; `getForwardMaxLatency()` (default 20 ms) bounds how long a partial batch
waits. Batching alone does not shorten the drain while one consumer handles the inbox - it only fills the inbox faster;
more consumers alone leave the forward as the limit. Measured (`EventProcessorForwardBenchmarkIT`, 10 000 events, every
one handled): one consumer 5.3 s either way, 8 consumers 1.9 s, 8 consumers and batches of 100 1.1 s. Each consumer
holds a pooled connection while it handles a message - size the pool for it.

```java
@Override protected int getNumberOfParallelInboxMessageConsumers() { return 8; }
@Override protected int getForwardBatchSize() { return 100; }
```

Switching either way keeps the processor's resume point and fenced lock (same subscriber id). With a batch, the
`SubscriptionErrorPolicy` retries and stops at the batch as a whole. A policy that skips first forwards the failed
batch's events again one per unit of work, each tried once more on its own without the policy's retries, so the skip
loses only the events that cannot be forwarded on their own either. A replay that fails with an I/O or connection error
(`IOExceptionUtil.isIOException`, e.g. the database unreachable) ends at once and skips nothing: the subscription stops
at the batch's first event, is auto-resumed like a stopping policy, and forwards the whole batch again - events the
replay already forwarded are delivered twice, so their handling must be idempotent. Up to a batch is still skipped
when a stopping policy turns into a skip after `AutoResume.maxAttempts()` resumes. Whether the policy skips is read from the policy the subscription was built with, whichever
`EventStoreSubscriptionManager` built it. An override of
`forwardEventToInbox` still applies to each event, in a batch and in the replay.

#### Several instances: `PartitionedEventProcessor`

The subscription is exclusive, and by default so is the inbox: `SingleGlobalConsumer` puts the `@MessageHandler`s behind
a fenced lock of their own (`Inbox:<processorName>`), so with several instances they all run on the instance holding
that lock - usually the first one started. To run them on every instance, extend `PartitionedEventProcessor` instead of
`EventProcessor`:

```java
public class OrderLedgerProcessor extends PartitionedEventProcessor {
    public OrderLedgerProcessor(EventProcessorDependencies dependencies) { super(dependencies); }
    // getProcessorName(), reactsToEventsRelatedToAggregateTypes() and @MessageHandler methods as for an EventProcessor
}
```

- **What it does:** one instance reads and forwards (batched, `getForwardBatchSize()` default 100); every instance handles
  its share of the aggregates; one aggregate's events stay in order.
- **What it does not do:** keep order across aggregates; or start where `Inboxes.keepsKeyOrderAcrossInstances()` is
  `false` (`PostgresqlDurableQueues`, MongoDB) - `start()` throws. It needs the shard-owned engine
  (`essentials.shard-owned-queue.durable-queues-enabled=true`) in every environment, tests included.
  `getInboxMessageConsumptionMode()` is final.
- **Be aware:** handlers run on several instances at once. Not for a handler with in-memory state across aggregates, or
  one calling something that takes one caller only - keep those on `EventProcessor`. Handlers of different aggregates
  writing one shared stream conflict on it more often (redelivered). Handlers must be idempotent.
- An `EventProcessor` that overrides `getInboxMessageConsumptionMode()` to `GlobalCompetingConsumers` on a queue without
  cross-instance key order (`PostgresqlDurableQueues`, MongoDB) still starts, but logs a WARN at start (since 0.61): with
  more than one instance it can handle one aggregate's events out of order. Remove the override, or move to the
  shard-owned engine and `PartitionedEventProcessor`, which refuses to start on such a queue.

#### Views on several instances: `PartitionedViewEventProcessor`

The view counterpart of `PartitionedEventProcessor`. The holder of `<processorName>:lock` reads and forwards the events in
batches (`getForwardBatchSize()`, default 100) to `<processorName>:queue`; every instance consumes the queue and handles
its share of the aggregates, each message in its own `UnitOfWork` with its acknowledgement. Takes
`ViewEventProcessorDependencies`.

```java
public class AccountActivityProjection extends PartitionedViewEventProcessor {
    public AccountActivityProjection(ViewEventProcessorDependencies dependencies) { super(dependencies); }

    @Override public String getProcessorName() { return "AccountActivityProjection"; }
    @Override protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() { return List.of(ACCOUNTS); }

    @MessageHandler
    void on(FundsHeld e, OrderedMessage m) {
        // idempotent: write only if m.getOrder() is above the order stored with the row
    }
}
```

- **Per-aggregate order only.** Not for a view that needs one aggregate's row before another's, or that read-modify-writes
  rows shared by many aggregates - keep those on `ViewEventProcessor`.
- **No inline path**: every event goes through the queue. **Handlers must be idempotent** (re-forward after a reader
  failover, redelivery when a unit moves). No `FENCED_LOCK_TOKEN` metadata. `UnitOfWorkMode.NONE` is refused.
- **Refuses to start** without `DurableQueues.keepsKeyOrderAcrossInstances()` - the shard-owned engine, everywhere.
- **Queue key** is `<aggregateType>|<aggregateId>`; handlers see the plain id as `OrderedMessage.getKey()`.
- **A forward that fails:** as for a batched `EventProcessor` - the `SubscriptionErrorPolicy` retries and stops at a
  batch as a whole; a policy that skips first queues the failed batch's events again one per unit of work, so the skip
  loses only the events that cannot be queued on their own either; an I/O failure in that replay stops at the batch
  and queues all of it again once resumed, as there.
- **Lag** = reader lag + queue depth of `<processorName>:queue`; the resume point means *forwarded*.
- **`forwardsEventPayloads()`** (default `false`): `true` queues each event itself instead of a reference, saving the
  event-store load per event on the handling side, for larger queue rows (measured: ~8 % less CPU, ~11 % more WAL).
- **Switching from `ViewEventProcessor`** keeps resume point, lock and queue names - stop the view on every instance first.
  **Coming from 0.61.1 or earlier, drain the queue first**: a `ViewEventProcessor` queued under the plain aggregate id
  then, this class queues under `<aggregateType>|<aggregateId>`, so a redelivery or dead letter the old
  processor left in `<processorName>:queue` is not ordered with newer events of the same aggregate (it lands on top of them) and `awaitProcessed` does not see it. Wait for
  `getTotalMessagesQueuedFor` to reach 0 and resolve every dead letter before switching; nothing checks this at start.

#### Resetting a partitioned processor

`PartitionedEventProcessor` and `PartitionedViewEventProcessor` reset **only while stopped on every instance** -
`resetAllSubscriptions()`/`resetSubscriptions(...)` throw `IllegalStateException` otherwise (unlike `EventProcessor`,
whose reset runs live on the reading instance). Refused while: the processor is started on the calling instance; any
instance holds a reader lock; the queue counts a live consumer (`DurableQueues.getQueueConsumers`); or a **departed**
instance still holds part of the queue - crashed, or stopped while a handler was running. The engine cannot tell those
two apart, so the refusal lasts as long as the unit is held. After a crash: start and cleanly stop one instance, or -
having made sure the old process is gone - `resetAllSubscriptionsIgnoringDepartedInstances()`. A start registers its
consumer under `<processorName>:reset`, which the reset holds, so a start never slips in mid-reset. The reset may run on
any instance, also one that never read.
The reset methods of both partitioned processors are `final`, so a subclass cannot route a reset around these checks;
to act on a reset (for example, code a `ViewEventProcessor` ran in an overridden `resetSubscriptions`), override
`onSubscriptionsReset(AggregateType, GlobalEventOrder)`, which the reset calls once per aggregate type it resets.

#### Blocking I/O in a handler: `UnitOfWorkMode.NONE`

A `@MessageHandler` method runs inside a `UnitOfWork` by default — i.e. holding a pooled connection with an open transaction. For a handler that blocks on an external system (HTTP, SOAP, SFTP, a slow gRPC call) that connection sits in `idle in transaction` for the whole round trip, one per parallel consumer, writing nothing. Declare such a handler `UnitOfWorkMode.NONE` and wrap only the database work that follows it:

```java
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.UnitOfWorkMode;

public class InstrumentRiskApprovalProcessor extends EventProcessor {
    @Override
    public String getProcessorName() { return "InstrumentRiskApprovalProcessor"; }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("Instruments"));
    }

    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
    void on(InstrumentRegistered e) {
        var assessment = riskService.assess(e.instrumentId(), e.symbol());  // blocking, no UnitOfWork, no connection

        usingUnitOfWork(() -> {                                            // the transactional tail
            var instrument = instruments.getInstrument(e.instrumentId());
            instrument.recordRiskApproval(assessment.riskRating());
        });
    }

    @MessageHandler                                                        // REQUIRED (default), unchanged
    void on(InstrumentSuspended e) { ... }
}
```

**Helpers** (on `AbstractEventProcessor`, available to every processor subclass):

| Helper | Signature | Use |
|--------|-----------|-----|
| `usingUnitOfWork(...)` | `void usingUnitOfWork(CheckedRunnable)` | Transactional tail with no result |
| `withUnitOfWork(...)` | `<R> R withUnitOfWork(CheckedSupplier<R>)` | Transactional tail returning a value |
| `getCurrentUnitOfWork()` | `Optional<EventStoreUnitOfWork> getCurrentUnitOfWork()` | The active `UnitOfWork`; empty in a `NONE` handler outside the wrappers, a constructor, `onSubscriptionsReset` |
| `getRequiredUnitOfWork()` | `EventStoreUnitOfWork getRequiredUnitOfWork()` | The active `UnitOfWork`, or `NoActiveUnitOfWorkException` where `getCurrentUnitOfWork()` is empty. Never opens one |
| `getUnitOfWorkFactory()` | `EventStoreUnitOfWorkFactory<EventStoreUnitOfWork> getUnitOfWorkFactory()` | The event store's factory - the one the processor handles with. For `usingUnitOfWork(uow -> ...)` or to hand to a collaborator |

`usingUnitOfWork`/`withUnitOfWork` join an already active `UnitOfWork` if there is one. A processor never needs a `UnitOfWorkFactory` injected next to its dependencies: inside a handler use `getRequiredUnitOfWork()`, outside one `getUnitOfWorkFactory()`. There is deliberately no processor `usingUnitOfWork(uow -> ...)` overload: beside the no-argument one, Kotlin's `usingUnitOfWork { ... }` would no longer compile (overload ambiguity). Between the blocking call and the wrapper there is no ambient `UnitOfWork`, so touching a transactional resource there fails fast rather than quietly opening a transaction — loading the aggregate *before* the call is the mistake to watch for.

**Processor support**:

| Processor | `UnitOfWorkMode.NONE` |
|-----------|----------------------|
| `EventProcessor` | **Supported.** Its inbox consumer owns the `UnitOfWork` boundary; the event reference is resolved in its own short `UnitOfWork`, and the handler's scope is the handler's own |
| `ViewEventProcessor` | **Rejected at start-up** (`IllegalStateException`). It handles each message in a single `UnitOfWork` so that the view update and the acknowledgement commit together |
| `InTransactionEventProcessor` | **Rejected at start-up** (`IllegalStateException`). It processes inside the transaction that appended the event by definition, so there is no `UnitOfWork`-free window. Don't put blocking I/O here |

**Requirements the mode shifts onto the handler**:

1. **Idempotency is mandatory.** The blocking call is no longer part of the transaction that acknowledges the message: a failure after it returned but before the tail committed redelivers the event and repeats the call. Guard on state (e.g. the aggregate applies nothing once the decision exists), don't assume once-only.
2. **The blocking call must time out well inside `DurableQueues` `messageHandlingTimeout`** (`essentials.durable-queues.message-handling-timeout`, 30s by default). Past it the message is reset as stuck and can be redelivered while the first attempt is still blocked — on `PostgresqlDurableQueues` and `MongoDurableQueues` with the opt-in claim heartbeat enabled (`setMaxClaimRefreshDuration`, Spring `essentials.durable-queues.max-claim-refresh-duration`; off by default), only past `maxClaimRefreshDuration`, as the heartbeat keeps a running handler's claim alive until then.
3. **Ordering degrades on that timeout** — a stuck-message reset can hand the same `OrderedMessage` key to another consumer thread, so the per-key guarantee holds only while handlers complete inside the timeout (on `PostgresqlDurableQueues` and `MongoDurableQueues` with the opt-in claim heartbeat enabled: inside `maxClaimRefreshDuration`). On the shard-owned engine the bound is `leaseTtl` instead (`essentials.shard-owned-queue.lease-ttl`, 30 s): a handler running longer while its instance stops renewing (a GC pause, overload) can have its key started on another instance beside it. The engine WARNs, at most once a minute, when a handler outlasts the lease ([LLM-postgresql-queue-shard-owned.md](LLM-postgresql-queue-shard-owned.md)).

Worked example: `market_data/use_cases/risk_approve_instrument` in `examples/essentials-trading-demo`. See also `UnitOfWorkMode` in [LLM-foundation.md](./LLM-foundation.md#blocking-io-in-a-message-handler-unitofworkmode) for handlers dispatched by an `Inbox`/`Outbox` rather than a processor.

**`@CmdHandler` + Delayed Messages:**
```java
@MessageHandler
void on(OrderConfirmed event, OrderedMessage message) {
    // Schedule delayed command (grace period check after 15 min)
    getCommandBus().sendAndDontWait(new CheckGracePeriod(event.orderId()), Duration.ofMinutes(15));
}

@CmdHandler
void handle(CheckGracePeriod cmd) {
    // Called after delay - check state before acting (idempotent)
    if (todo.getStatus() == Status.AWAITING_GRACE_PERIOD) {
        getCommandBus().sendAndDontWait(new InitiatePayment(cmd.orderId()));
    }
}
```

### InTransactionEventProcessor

For synchronous view projections requiring atomic consistency with events. Processing happens synchronously within same database transaction. Failure rolls back entire tx including event append.
Supports exclusive as well as non-exclusive processing.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.*;

public class OrderViewProcessor extends InTransactionEventProcessor {
    public OrderViewProcessor(EventProcessorDependencies deps) {
        super(deps, true);  // true = exclusive, false = non-exclusive
    }

    @Override
    public String getProcessorName() { return "OrderViewProcessor"; }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("Orders"));
    }

    @MessageHandler
    void handle(OrderCreated event, OrderedMessage msg) {
        // Runs in SAME tx as event append
        orderViewRepo.save(new OrderView(event.orderId()));
    }
}
```

### ViewEventProcessor

For asynchronous view projections where low latency is critical but occasional failures acceptable. Events handled asynchronously directly (no queue) for minimal latency. On failure, queued to `DurableQueue` for retry. 
If the queue has pending messages for a given aggregate id, new events related to the same aggregate-id are queued to maintain ordering.
Only supports exclusive processing. A handler that fails throws; see [Handler failures](#handler-failures).

Rejects `@MessageHandler(unitOfWork = UnitOfWorkMode.NONE)` handlers at start-up: the view update and the acknowledgement commit in one `UnitOfWork` here, which a `NONE` handler would break. Blocking I/O belongs in an `EventProcessor`.

The direct handler runs under a savepoint in the subscription's transaction, so a failed SQL statement (e.g. a constraint violation) rolls back only the handler's own writes and the event is still queued; an event whose payload cannot be deserialized is queued too (and dead-lettered there).

A savepoint only undoes SQL. When the failed handler left `UnitOfWork` state that a savepoint cannot undo, committing the `UnitOfWork` to queue the event would act on that state although the handler failed, so the event is **not** queued in that `UnitOfWork`. That is the case when the handler:

- appended events through the `EventStore` (committing would publish them although their rows were rolled back, and a queued retry would append them again)
- left a resource registered for commit-time processing **with pending changes** - e.g. an aggregate it applied an event to, whose uncommitted events the repository's callback persists at commit. Every registered resource is asked (`UnitOfWorkLifecycleCallback.hasPendingChanges(resource)`), not only one the handler registered, since a repository hands out the instance already registered in the `UnitOfWork`. A handler that only **loaded** an aggregate leaves nothing pending and is queued as before. A custom callback that doesn't override `hasPendingChanges` answers `true` (the default), so any resource registered with it forces escalation
- marked the `UnitOfWork` rollback-only - e.g. a failure inside a joined `usingUnitOfWork`/`withUnitOfWork`

Instead the whole `UnitOfWork` rolls back - nothing the failed handler did is persisted or published - and the subscription's `SubscriptionErrorPolicy` runs its retries as for any failure (see [Direct async subscribers retry, stop and resume at a failing event](#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event)). When the policy would give up - skip under `skip()`/`retryThenSkip(...)`, stop under `stop()`/`retryThenStop(...)` (the default) - the processor takes the event over instead (`PersistedEventHandler#handOffFailedEvent`) and queues it in a `UnitOfWork` of its own, after the rollback. From there the queue's `RedeliveryPolicy` and dead-letter handling apply, exactly as for any other failed event: **under every policy the event ends up in the view or in the queue, never lost**, and a stopping policy does not stop the subscription for it. One WARN line records the hand-off. Only if that queueing itself fails does the policy give up on the event. The subscriber moves its resume point past the event only after the queued message committed, and later events for the same aggregate find it queued and queue behind it. A `UnitOfWork` implementation that cannot report this state (the `EventStoreUnitOfWork.getNumberOfEventsPersisted()` / `UnitOfWork.hasLifecycleCallbackResourcesWithPendingChanges()` defaults throw `UnsupportedOperationException`) is treated as having it; every Essentials implementation reports it. The stateful, flex and decider repository callbacks report pending changes only while there are uncommitted events.

#### Throughput: handling in batches

`getDirectHandlingBatchSize()` (default 1, event by event) lets the processor handle up to that many events in one
`UnitOfWork` - one commit, together with the resume point, per batch - instead of one per event; `getDirectHandlingMaxLatency()`
(default 20 ms) bounds how long a partial batch waits. Each event still runs under a savepoint of its own, so a failing event
is queued exactly as above and the batch's other events commit; a later event of the batch for the same aggregate queues
behind it. Measured (`EventProcessorForwardBenchmarkIT`, 50 000 events, every one handled): 3 600 events/s event by event,
6 900 in batches of 100. A projection that handles few of its aggregate type's events gains little - events it has no
handler for already cost almost nothing.

```java
@Override protected int getDirectHandlingBatchSize() { return 100; }
```

What changes with a batch:

- **An escalating failure** (the cases above a savepoint cannot undo) rolls the **whole batch** back, the events before it
  included. The `SubscriptionErrorPolicy` retries the batch; once it gives up, the batch is handled again one event per
  `UnitOfWork` through the event-by-event path, so only the failing event is queued and the others commit
  (`BatchedPersistedEventHandler#handOffFailedBatch`). Nothing is lost.
- **A failure the replay cannot get past either** (the database is unreachable, say) leaves the policy's skip or stop to the
  **whole batch**: under `skip()`/`retryThenSkip(...)` up to a batch of events can be missing from the view, where event by
  event it would be one. Events the replay had already committed are handled again by a subscription that restarts at the
  batch - delivery is at least once, so keep projections idempotent (*Version = EventOrder* below).
- **Row locks are held for the length of a batch.** A view that updates rows shared across aggregates (per-instrument
  totals, say) can deadlock with the queue consumer; the batch is retried, nothing is lost, throughput suffers.
- Switching either way keeps the processor's resume point (same subscriber id).

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.ViewEventProcessor;

public class OrderDashboard extends ViewEventProcessor {
    @Override
    public String getProcessorName() { return "OrderDashboard"; }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("Orders"));
    }

    @MessageHandler
    void handle(OrderCreated event, OrderedMessage msg) {
        // Direct handling (low latency) - on error, queued for retry
        dashboardService.addOrder(event);
    }
}
```

**JDBI view writes - use the handler's own `UnitOfWork`, not an injected factory.** Every `ViewEventProcessor` handler runs inside the `UnitOfWork` that also records the processor's progress, so a write through `getRequiredUnitOfWork().handle()` commits or rolls back together with it. A constructor and `onSubscriptionsReset` have no active `UnitOfWork`; open one through `getUnitOfWorkFactory()`:
```java
public OrderDashboard(ViewEventProcessorDependencies dependencies) {
    super(dependencies);                                                   // no UnitOfWorkFactory parameter
    getUnitOfWorkFactory().usingUnitOfWork(uow -> uow.handle().execute("CREATE TABLE IF NOT EXISTS order_dashboard (...)"));
}

@MessageHandler
void handle(OrderCreated event) {
    getRequiredUnitOfWork().handle()
                           .createUpdate("INSERT INTO order_dashboard (order_id) VALUES (:orderId) ON CONFLICT DO NOTHING")
                           .bind("orderId", event.orderId().toString())
                           .execute();
}

@Override
protected void onSubscriptionsReset(AggregateType aggregateType, GlobalEventOrder resubscribeFromAndIncluding) {
    getUnitOfWorkFactory().usingUnitOfWork(uow -> uow.handle().execute("TRUNCATE TABLE order_dashboard"));
}
```

**Version = EventOrder Pattern** (for JDBI/JPA view entities):
```java
@MessageHandler
void on(OrderConfirmed event, OrderedMessage message) {
    var view = repository.getById(event.orderId());
    long loadedVersion = view.version();  // Previous EventOrder
    var updated = view.withStatus(OrderStatus.CONFIRMED, message.getOrder()); // version = EventOrder

    int rows = repository.update(updated, loadedVersion); // WHERE version = :expectedVersion
    if (rows == 0) throw new OptimisticLockingException("OrderListView", event.orderId());
}
```

### Handler failures

Applies to `EventProcessor` and `ViewEventProcessor`. **A `@MessageHandler` throws on a failure it cannot handle.**
Never catch and log it: a swallowed exception acknowledges the event, so the view or the side effect is silently
missing for good.

What a throw does:

1. The event is redelivered through the processor's queue - the `Inbox` (`getInboxRedeliveryPolicy()`) for an
   `EventProcessor`, the durable queue (`getDurableQueueRedeliveryPolicy()`) for a `ViewEventProcessor` once its direct
   handling failed. The queue's built-in permanent-error list applies, so an `IllegalArgumentException` dead-letters on
   the first attempt (see [LLM-foundation.md § The built-in permanent-error list](LLM-foundation.md#the-built-in-permanent-error-list)).
2. When the redeliveries are used up, the message becomes a dead letter. **The default policy retries for about 10 s**
   (20 redeliveries, 200 ms growing ×1.1 to 3 s). A handler that throws until another processor's work is there ("not
   yet") can dead-letter with that budget while the other work fails over to another instance (lock timeout 15 s,
   queue window 30-60 s). Such a processor overrides the getter with the opt-in failover policy (since 0.61):
   `failoverRedeliveryPolicy(inboxes.maxUnservedAfterInstanceLoss()).policy()` in `getInboxRedeliveryPolicy()`, or
   `failoverRedeliveryPolicy(getDurableQueues().maxUnservedAfterInstanceLoss()).policy()` in a view's
   `getDurableQueueRedeliveryPolicy()` - quick first retries (200 ms, doubling to 10 s), for 4 × (lock timeout + the
   queue's `maxUnservedAfterInstanceLoss()`, twice the `message-handling-timeout` on `PostgresqlDurableQueues`), about
   5 minutes with the PostgreSQL starter's defaults. The cost: a poison message dead-letters only after that long. To
   size your own `Inbox` policy the same way, use `FailoverRedeliveryPolicy.outlasting(lockTimeOut, queueWindow)`.
   `start()` logs which budget is in use.
3. The subscription's resume point **keeps advancing**: the event is in the queue, so the processor goes on with the
   next events. Only that aggregate is held: messages are ordered per aggregate type and id (the queue key), and later
   events of the same aggregate wait behind its dead letter (a `ViewEventProcessor` queues them behind it), while every
   other aggregate keeps flowing.

Operating it:

- **Alert** on the `essentials.messaging.durable_queues.dead_lettered` counter (tag `queue_name` =
  `processor.getDurableQueueName()`: `Inbox:<processorName>` or `<processorName>:queue`), or on
  `DurableQueuesHealthIndicator` (see [LLM-foundation.md § Delivery observability](LLM-foundation.md#delivery-observability)).
- **Fix the cause**, then **resurrect** the dead letter: `durableQueues.resurrectDeadLetterMessage(queueEntryId,
  deliveryDelay)`, or the admin API's `durable-queues` resurrect operation. The held events of that aggregate follow
  it in order.

### @MessageHandler Signatures

| Parameters | Description |
|------------|-------------|
| `(Event)` | Event only |
| `(Event, OrderedMessage)` | Event + metadata (aggregateId, messageOrder) |

> ⚠️ **Two different requirements, often conflated.**
> - `@MessageHandler` is **mandatory**: an un-annotated method is not a handler. A `ViewEventProcessor` allows unmatched
>   messages, so the event is skipped — no exception, the handler just never runs. Since 0.60.1 the skip is a WARN
>   (opt out per type with `@IgnoresEventTypes`): see [Unhandled event types](#unhandled-event-types).
> - `OrderedMessage` is **optional to the dispatcher** (single-argument handlers are invoked normally) but **required for a
>   versioned projection**: `message.getOrder()` is the `EventOrder` your update compares against the stored version (see
>   *Version = EventOrder Pattern* above). Without it, a redelivered event is applied twice. A handler with no versioned
>   state can drop it.

Attributes:

| Attribute | Values | Description |
|-----------|--------|-------------|
| `unitOfWork` | `REQUIRED` (default), `NONE` | `REQUIRED` invokes the method inside a `UnitOfWork`. `NONE` invokes it with none active, for blocking I/O — `EventProcessor` only, and the handler wraps its own transactional tail. See [Blocking I/O in a handler](#blocking-io-in-a-handler-unitofworkmodenone) |

### Start position

An `EventProcessor` or `ViewEventProcessor` keeps one durable resume point per aggregate type, under the subscriber id
`<processorName>:<aggregateType>` (`AbstractEventProcessor.resolveSubscriberId`). Two hooks on `AbstractEventProcessor`
choose where it starts. They apply **only while no resume point exists** for that id, i.e. on its first start. After
that the subscription resumes where it left off, and changing a hook has no effect.

| Hook | Default | Effect |
|---|---|---|
| `protected boolean isStartSubscriptionFromLatestEvent()` | `false` | `false`: start at `GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER` (global order 1), so the whole history is replayed. `true`: start after the highest global order persisted for the aggregate type when the subscription first subscribes |
| `protected Function<AggregateType, GlobalEventOrder> resolveStartSubscriptionFromGlobalEventOrder()` | applies the flag above | Override it for any other start, per aggregate type |

⚠️ A projection that starts from the latest event **never backfills its history**: aggregates whose events were
appended before its first start never get a row. Use the latest-event start for processors that only react to new
events (notifications, integrations), not for views. To fill a view after the fact, clear it in `onSubscriptionsReset`
and call `resetAllSubscriptions()` or `resetSubscriptions(Map<AggregateType, GlobalEventOrder>, boolean)` on the
instance that holds the processor's lock (see
[LLM-foundation-test.md § What makes this safe with Essentials](LLM-foundation-test.md#what-makes-this-safe-with-essentials)).

`InTransactionEventProcessor` has no resume point and no start position: it handles events inside the `UnitOfWork`
that appends them, never history.

### Subscriber ids and several instances

The processor name is the identity of everything durable a processor owns: the subscriber ids
`<processorName>:<aggregateType>` (a `durable_subscriptions` row each, keyed by subscriber id and aggregate type), the
queue (`EventProcessor`: the `Inbox` named `<processorName>`; `ViewEventProcessor`: `<processorName>:queue`) and the
locks (`ViewEventProcessor`: `<processorName>:lock`; `EventProcessor`: one per subscription,
`[<processorName>:<aggregateType>-<aggregateType>]`, plus `Inbox:<processorName>` for its default
`SingleGlobalConsumer` inbox, which is where the `@MessageHandler`s run).

- **Keep `getProcessorName()` stable across restarts and identical on every instance.** Never derive it from a host
  name, pod name or random id. A per-instance name does not give each instance every event: each new identity starts
  over at its [start position](#start-position) (replaying the whole history from global order 1, or, with
  `isStartSubscriptionFromLatestEvent()`, missing everything appended before it), and the old identity's resume-point
  rows stay behind. Nothing deletes them (`DurableSubscriptionRepository.deleteResumePoint(subscriberId, aggregateType)`
  does, by hand).
- **Two instances on one database split a processor's events.** Both processors are exclusive: only the instance
  holding the processor's `FencedLock` handles events (for an `EventProcessor`, the holder of `Inbox:<processorName>`),
  and the lock moves when that instance stops or loses it. So each event is handled once between them, never once per
  instance. An in-process cache above a projection is evicted only
  in the instance that handled the event.
- **The lock holder's code decides the behaviour.** When the instances run different code (your branch and a
  colleague's build against a shared development database, or two versions during a rolling deploy), the code of the
  instance holding the lock is what runs. A handler added on your branch never fires while the other instance holds the
  lock, which looks exactly like a broken handler.
- **Finding the holder.** `GET /fenced-locks` lists each lock with `lockedByLockManagerInstanceId` (the
  `essentials.fenced-lock-manager.instance-id`, `<hostname>:<pid>` by default). `GET /event-store/subscriptions` lists
  every subscriber id with its durable resume point (`currentGlobalOrder`, shared by all instances) and, for the
  instance that answers, `runningInThisInstance`, `active` (holds the lock) and `inMemoryGlobalOrder` (see
  [LLM-admin-api.md](LLM-admin-api.md)). A `ViewEventProcessor` also logs `FencedLock '<processorName>:lock' for
  ViewProcessor '…' … was ACQUIRED` at INFO in the instance that won it.

Container reuse in tests turns every build on a host into one shared database, with the same effect - see
[LLM-foundation-test.md § What makes this safe with Essentials](LLM-foundation-test.md#what-makes-this-safe-with-essentials).

### Awaiting a processor (`awaitProcessed`)

Since 0.60.1. A barrier that returns once a processor has processed a given event — for read-your-writes flows and
integration tests, in place of polling a read model under a guessed timeout.

```java
// Blocking - EventProcessor, ViewEventProcessor (AbstractEventProcessor) and InTransactionEventProcessor
processor.awaitProcessed(AggregateType aggregateType, GlobalEventOrder globalEventOrder, Duration timeout);
processor.awaitProcessed(PersistedEvent event, Duration timeout);
// Non-blocking: completes empty, or signals AwaitProcessedTimeoutException
Mono<Void> processor.awaitProcessedAsync(AggregateType aggregateType, GlobalEventOrder globalEventOrder, Duration timeout);
```

What "processed" means per processor type:

| Processor | Released when |
|-----------|---------------|
| `EventProcessor` | its subscription's resume point is past the event **and** no message for the event's aggregate id is queued in its `Inbox` (the subscription only forwards the event there) |
| `ViewEventProcessor` | its subscription's resume point is past the event **and** no message for the event's aggregate id is queued in its durable queue (a failed direct handling queues the event, and later events of that aggregate behind it) |
| `InTransactionEventProcessor` | at once — it handles the event inside the appending `UnitOfWork`, so a committed event has been handled |

- A transient gap counts as not processed: a subscription that moved past the event while it was still uncommitted
  handles it later as a gap fill, and the barrier waits for that.
- The gap check asks the event store through the role interface `AwaitedGapInspector`
  (`isAwaitedAsGap(subscriberId, aggregateType, globalEventOrder)`), which `PostgresqlEventStore` and `CdcEventStore`
  implement: transient-gap rows and the middles of wide gaps awaited in memory only - under CDC also one the running
  subscription found itself. An `EventStore` you write that decorates one of them must implement it and forward to
  its delegate, like `forgetGapMiddlesAwaitedInMemory` - `transientGapsReadFrom()` included, or a `CdcEventStore`
  over it reads the transient gaps a second time (same answer, one extra lookup). Forward both or neither:
  `transientGapsReadFrom()` may return a gap handler only if `isAwaitedAsGap` reads that handler's transient gaps on
  every call; otherwise a `CdcEventStore` over it skips them, and `awaitProcessed` can report an event still awaited as
  a gap as processed. When in doubt, return empty. A decorator that does not implement `AwaitedGapInspector` turns the check off (one WARN per processor, logged
  when it starts and worded "If you call awaitProcessed…"; a `CdcEventStore` over such a store WARNs once too and
  answers fully only while CDC is active), and an event that committed after a later one can be reported processed before its gap fill was
  handled.
- Dead letters count as queued, so a dead-lettered event is **never** reported processed — the call times out.
- Conservative: a later event of the same aggregate still queued holds the barrier too.
- **What the timeout bounds.** `awaitProcessed` checks immediately, then every 25 ms, and returns as soon as a check
  finds the event processed. It compares the deadline only between checks, so it can return or throw later than
  `timeout` by the check in progress: a few database reads (resume point, the event, the queue), and under a
  `CdcEventStore` up to 10 s more while a deferred gap recording holds one of the subscription's delivery gates.
  `Duration.ZERO` means one check.
- `awaitProcessedAsync` runs each check on `Schedulers.boundedElastic()` and holds no thread between checks. Its
  timeout starts when the `Mono` is subscribed, not when the method is called, and fires on time even while a check
  is running.
- **On timeout** `awaitProcessed` throws, and `awaitProcessedAsync` signals, `AwaitProcessedTimeoutException` naming the
  processor, aggregate type, global event order, timeout, the resume point seen by the last check (or "unknown"), why
  the event does not count yet and the queue's queued/dead-letter counts (also as accessors). Nothing is cancelled: the
  processor may still handle the event afterwards.
- **It reads this JVM's processor, and times out where the processor does not run here.** When the processor has no
  subscription for the aggregate type in this JVM - not started, or a `ViewEventProcessor` or
  `PartitionedViewEventProcessor` whose lock this instance never acquired - every check answers "not yet" and the call
  times out. An `EventProcessor` whose exclusive subscription has not held its lock in this JVM has no resume point and
  times out too; one that held it and lost it reads the resume point last saved to the database on every check, which
  trails the lock holder's by up to the subscription manager's `snapshotResumePointsEvery`. A `ViewEventProcessor`
  that lost its lock keeps the resume point it had then: an event it handled before still counts, a later one times out.
- Call it **after** the appending `UnitOfWork` committed; inside it the subscription cannot see the event, and a global
  event order with no committed event behind it times out; once the subscription has moved past that order, the
  exception's reason says no committed event with it exists.
- `IllegalArgumentException`, thrown by the call (also by `awaitProcessedAsync`, never signalled), for an aggregate
  type the processor does not react to, a `null` argument or a negative timeout. An interrupted `awaitProcessed` throws
  `IllegalStateException` and keeps the thread's interrupt flag set.
- `InTransactionEventProcessor` checks the aggregate type and the `null` arguments the same way, then returns at once
  (`awaitProcessedAsync`: an empty `Mono`); it does not use the timeout.

Where N comes from: `eventStore.appendToStream(...)` returns the `PersistedEvent`s. When the append happens further
down - a `commandBus.send(...)`, a repository - wrap the call in `AppendedEvents.recordDuring(...)`
(`dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.AppendedEvents`, since 0.60.1):

```java
var recorded = AppendedEvents.recordDuring(() -> commandBus.send(new PlaceOrder(orderId)));
Object returned = recorded.result();                                       // what send returned
orderViewProcessor.awaitProcessed(recorded.lastAppendedEvent().orElseThrow(), Duration.ofSeconds(10));
```

- Records every event `PostgresqlEventStore.appendToStream` persists during the action, once each, whoever appends:
  `EventStreamDecider` adapters, decider `CommandHandler`s, Kotlin deciders, `StatefulAggregateRepository`, direct
  `appendToStream`. A decorator such as `CdcEventStore` delegates to it, so its appends are recorded once too.
- Calling thread only (a `ScopedValue`): `send`, not `sendAsync`/`sendAndDontWait`, whose handler runs on another
  thread. Synchronous subscribers that append on that thread during the action (event-bus subscribers, in-transaction
  handlers) are recorded too. Recordings nest.
- A repository that appends at `UnitOfWork` commit (`StatefulAggregateRepository`, `FlexAggregateRepository`, decider
  `CommandHandler`) is recorded only if that commit happens during the action - true when the
  `UnitOfWorkControllingCommandBusInterceptor` created the `UnitOfWork`, false inside an outer one.
- The `GlobalEventOrder` is assigned at append, before commit; a rolled-back event stays recorded. Await only after the
  appending `UnitOfWork` committed.
- Several aggregate types: `recorded.highestGlobalEventOrder(aggregateType)` per type.

**Integration-test example:**

```java
@Test
void placing_an_order_shows_it_in_the_order_view() {
    var placed = unitOfWorkFactory.withUnitOfWork(() ->
            eventStore.startStream(ORDERS, orderId, List.of(new OrderPlaced(orderId))).firstEvent());

    orderViewProcessor.awaitProcessed(placed, Duration.ofSeconds(10));   // no Awaitility, no guessed timeout

    assertThat(orderView.find(orderId)).isPresent();                    // read once
}
```

Await the **last** event the assertion depends on, on the processor that writes the read model you assert on.

### Testing asynchronous projections

An `EventProcessor` or `ViewEventProcessor` handles events after the appending `UnitOfWork` commits, so a test that
appends and then reads its read model at once races it. Rules:

- **Await the last event you appended**, not an earlier one: a processor past the first event may not have reached
  the third. Use `eventStore.appendToStream(...).lastEvent()`, or `AppendedEvents.recordDuring(...)` around a
  `commandBus.send(...)` and its `lastAppendedEvent()`. When the command appended to several aggregate types, await
  per type with `recorded.highestGlobalEventOrder(aggregateType)` and `awaitProcessed(aggregateType, order, timeout)`.
- **Await the seam the code under test actually reads.** If the assertion reads a view, await the processor that
  writes that view, with [`awaitProcessed`](#awaiting-a-processor-awaitprocessed). If it reads something a processor
  only starts - an aggregate a policy updates through `sendAndDontWait`, a cache refreshed by a listener - the
  processor being done does not mean that seam is; await the seam itself.
- **An existence check that must not lag asks the write side.** An idempotency probe ("does this order already
  exist?") reads the aggregate - a repository's `findX`, `tryLoad(id)` or `eventStore.fetchStream(...)` - never an
  eventually consistent view.
- **`awaitProcessed` sees only the processor in this JVM.** When the processor is not started here, or another
  instance holds its lock (a second application on the same test database, a reused container), the call throws
  `AwaitProcessedTimeoutException` once the timeout has passed: a `ViewEventProcessor` or `EventProcessor` that never
  held the lock here has no resume point to read. One that held it and lost it reads a stale resume point instead - a
  `ViewEventProcessor` the one it had when it lost the lock, an `EventProcessor` the last one saved to the database,
  which lags by up to `snapshotResumePointsEvery`.

For the seams `awaitProcessed` cannot cover - an aggregate fold or a cache downstream of a processor, or a processor
whose lock another instance holds - poll with an assertion and a deadline (e.g. Awaitility's
`await().atMost(Duration.ofSeconds(10)).untilAsserted(...)`, test scope).

### Unhandled event types

Since 0.60.1 (CB-4). Every processor allows unmatched messages, so an event type without a `@MessageHandler` was dropped
without a trace. How loudly it is reported now depends on the processor, because only a view is harmed by a skip:

| Processor | Ignored event | At `start()` |
|---|---|---|
| `ViewEventProcessor` | Counted + **WARN** per event type, at most once an hour, with the number ignored since the last one | INFO: handled types and the `@IgnoresEventTypes` list; **WARN** for the types a sealed event type permits that the view neither handles nor ignores |
| `EventProcessor`, `InTransactionEventProcessor` | Counted + DEBUG - skipping events is normal there | INFO: handled types |

Why the view WARNs: a view that silently skips an event type does not see every `EventOrder` of that aggregate, so a
projection checking that the order is contiguous breaks, and the view is incomplete with no one noticing.

- **Opt out per type** with `@IgnoresEventTypes` on the view class. Listed types (a supertype covers its subtypes) are
  still counted, but neither WARN mentions them. `eventNames` matches events persisted by event name only (no Java type).
  ```java
  @IgnoresEventTypes(value = {OrderShipped.class, OrderLineEvent.class}, eventNames = "LegacyOrderArchived")
  public class OrderSummaryView extends ViewEventProcessor { ... }
  ```
- **The start-up check only sees sealed hierarchies.** For each sealed supertype of a handled type it walks
  `getPermittedSubclasses()` recursively; an event type that shares no sealed supertype with a handled one is found
  only when it is delivered (the per-event WARN). A permitted `non-sealed` branch the view handles part of is not
  reported. The event tables are never read. Every handled type's sealed supertypes count, so a sealed type spanning
  several aggregates WARNs about the other aggregates' events too - list it (or its branches) in `@IgnoresEventTypes`.
- **Counter:** each ignored event is reported to `EventStoreSubscriptionObserver.eventTypeNotHandledByProcessor(processorName, event)`
  (default no-op). `MeasurementEventStoreSubscriptionObserver` counts it as
  `essentials.eventstore.processor.unhandled_event_type` (tags `processor`, `aggregate_type`, `event_type`, optional
  `Module`) whenever it has a `MeterRegistry` - the starter wires that when one is present.
- Logger: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor.UnhandledEventTypes`. With
  a Spring Boot starter the start-up WARN is repeated in the startup report block
  ([LLM-spring-boot-starter-modules.md § Run Report](LLM-spring-boot-starter-modules.md#run-report)).

## In-Memory Projections

```java
// Register projector
eventStore.addGenericInMemoryProjector(new OrderSummaryProjector());

// Project events
Optional<OrderSummary> summary = eventStore.inMemoryProjection(
    AggregateType.of("Orders"), orderId, OrderSummary.class);
```

### Custom Projector

Interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.InMemoryProjector`

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.InMemoryProjector;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.EventStore;

public class OrderSummaryProjector implements InMemoryProjector {
    public boolean supports(Class<?> projectionType) {
        return OrderSummary.class.equals(projectionType);
    }

    public <ID, PROJECTION> Optional<PROJECTION> projectEvents(
            AggregateType type, ID id, Class<PROJECTION> projClass, EventStore store) {
        return store.fetchStream(type, id).map(stream -> {
            var summary = new OrderSummary();
            stream.eventList().forEach(pe -> {
                switch (pe.event().deserialize()) {
                    case OrderCreated e -> summary.orderId = e.orderId();
                    case ProductAdded e -> summary.itemCount++;
                    default -> {}
                }
            });
            return (PROJECTION) summary;
        });
    }
}
```

**See also**: [eventsourced-aggregates](./LLM-eventsourced-aggregates.md) for `@EventHandler`, `AnnotationBasedInMemoryProjector`, `EventStreamEvolver` patterns.

## Gap Handling

**What are gaps?** Missing `GlobalEventOrder` values from concurrent transactions.

**Example**:
```
TX1: Insert (GlobalOrder=1) ──────────────── Commit
TX2:      Insert (GlobalOrder=2) ── Commit
TX3:           Insert (GlobalOrder=3) ── Commit

Subscription sees: 2, 3 (gap at 1!)
Later TX1 commits → resolves: 1, 2, 3
```

### Gap Types

| Type | Cause | Resolution |
|------|-------|------------|
| **Transient** | Concurrent tx not yet committed | Subscription waits/retries |
| **Permanent** | Tx rolled back (timeout exceeded) | Excluded from queries |

A poll records a new gap (a hole below the highest event it read) as transient gaps only
`SubscriptionGapHandler.MAX_AWAITED_ORDERS_PER_GAP_END` (5,000) orders deep from each end - the orders an in-flight
transaction normally holds. The middle of a wider gap (sequence `setval` forward, restore, a huge append overtaken by a
concurrent commit) is awaited in memory only, as on CDC: each poll re-queries it with one indexed lookup, a late commit there
within `transientGapGiveUpThreshold()` (120 s by default) is delivered once as a gap fill, and then it is given up writing no
rows. The middle survives a re-subscribe of the same subscriber and aggregate type on the same event store instance - the
resume after a `SubscriptionErrorPolicy` stop, a stop and start - keeping its original timeout; a restart, crash,
`resetFrom`, unsubscribe or fenced-lock release (hand-over) inside that window loses it. An `EventStore` decorating one of
Essentials' must forward `forgetGapMiddlesAwaitedInMemory`. A custom `AggregateEventStreamPersistenceStrategy` should override
`findLowestGlobalEventOrderPersisted(uow, aggregateType, LongRange)` with an index lookup (the default loads the range):
a poll after an empty one also uses it to read straight from the lowest order persisted at or above its read position, so
events after a sequence jump arrive at the next poll instead of after hours of empty polls widening the range.

Each poll re-asks for the subscriber's open transient gaps. Default `PostgresqlEventStreamGapHandler` constructors: all open
gaps up to 50; beyond that the 20 highest + 10 lowest + a rotating window of 20 (max 50 per poll). A custom
`ResolveTransientGapsToIncludeInQueryStrategy` (longer constructors) replaces that; compose
`ResolveTransientGapsToIncludeInQueryStrategy.defaultSelection()` to keep it (each subscription keeps its own rotation
per instance, also when it is wrapped or called from your strategy; call each instance once per ask; only on the gap
handler's own thread - from an executor/`CompletableFuture` an instance falls back to one rotation shared by all). A gap is promoted only if the poll asked for it and its event was missing; every poll also asks for gaps old
enough to promote (max 50 more). Build the handler on the event store's `EventStoreUnitOfWorkFactory`: a foreign one WARNs
once and resolves gaps in its own transaction. Tenant-filtered polls never read other tenants' payloads. Transient gaps are per subscriber;
permanent gaps are shared by every subscriber of the `AggregateType`. A tenant-filtered subscription loads every tenant's
events in the polled range and filters in memory (polling and CDC alike), so other tenants' orders are never gaps. The
filter compares tenants by `TenantSerializer.serialize(...)` under the aggregate type's `TenantSerializer`, as the SQL
predicates do, not by `toString()`. CDC looks the serializer up at the first event with a tenant (an aggregate type
configured later is picked up); until then it compares `toString()` and WARNs once - polling fails instead.
A gap is resolved only once its event has been handled, so a stop or crash before that redelivers the fill rather
than losing it. `EventStoreSubscriptionManager` subscriptions do this out of the box: the subscriber acknowledges each
event via a `SubscriberAcknowledgement` and the store deletes the fill's gap inside the handler's unit of work.
Polling yourself: `SubscriberAcknowledgement.create()` per subscription (one instance serves exactly one subscription; a
registration while another is still active WARNs once; `retry()`/`repeat()` of the flux disposes the ended subscribe's
registration, no WARN, and an unacknowledged fill from it is handed on again), pass it to the `pollEvents(...)` /
`unboundedPollForEvents(...)` overload taking one (and `setSubscriberAcknowledgement(..)` on the subscriber builders),
then `acknowledge(...)` each event handled or given up on - never one skipped because you stopped. Without it the gap
resolves on hand-on, and a stopped batched subscriber holds its resume point at the lowest fill it had queued.
A custom `SubscriptionGapHandler` gets default `resolveFilledGaps(AggregateType, List<PersistedEvent>)`, serialized calls
per subscription, and must not promote a gap whose event is in the events it is given. When a CDC subscription gives up
waiting for a gap's event (after `transientGapGiveUpThreshold()`) it calls the handler's
`giveUpTransientGapRanges(AggregateType, List<LongRange>)`, one range per gap (default: lists the orders and calls
`giveUpTransientGaps(AggregateType, List<GlobalEventOrder>)`), so the give-up is durable: a late-committing event for that
gap is dropped by the running subscription and after a restart. Recorded with the next event delivered and when the
subscription ends, retried after a failed write. A give-up is a permanent gap of the whole aggregate type (every subscriber
skips it), so the caller must have waited at least `transientGapGiveUpThreshold()` for each gap passed: gaps CDC drops
because > 10,000 are waited for at once stay transient, and a restarted subscription waits for them again.
CDC records at most 5,000 orders at each end of a new gap as transient gaps (what in-flight transactions can hold); the
middle of a wider gap (sequence `setval` forward, restore, big rollback) is awaited in memory only - a late commit there
within the timeout is delivered, then it is given up writing no rows. It survives a re-subscribe on the same instance (the
subscription hands it to the next one as it ends, with its original timeout; a late commit is then delivered from the bus);
a restart, crash, `resetFrom`, unsubscribe or fenced-lock release (hand-over) inside that window loses it. The
lower end is recorded via `addTransientGaps(AggregateType, LongRange)` - default records nothing, so a custom handler's
restart skips it.
`PostgresqlEventStreamGapHandler` promotes given-up gaps immediately
at the give-up when the promotion strategy states a threshold (`thresholdBased(n)` / `permanentGapThreshold()`), else only those
the strategy deems ready; a custom handler may override the default. CDC records a gap a bus event opens without claiming any
transient gap was queried, so on the CDC path promotion happens only through queries on the polling/back-fill leg and the give-up. Mocking a store wrapped by
`CdcEventStore`? Stub the `pollEvents` overload taking a `SubscriberAcknowledgement`.

### Ordering Guarantees

| Order Type | Guarantee | Reason |
|------------|-----------|--------|
| `EventOrder` | **Strict per-aggregate** | Unique constraint + optimistic concurrency |
| `GlobalEventOrder` | **No strict guarantee** | Events across aggregates may arrive out-of-order |

**Per-aggregate ordering is always preserved** - gaps only affect `GlobalEventOrder` across different aggregates.

**A subscriber can receive an event below a `GlobalEventOrder` it already handled** - on polling when a gap fills (TX1
above), and under Hybrid CDC whenever a transaction that took a lower order commits after one with a higher order (the
CDC bus delivers in commit order). Each event is still delivered once. Under CDC the gap a bus event opens is recorded
with the subscriber's gap handler, so a restart before the late event arrives does not lose it, and it is waited for up
to the gap handler's promotion threshold (`thresholdBased(n)`; 120 s by default and when the handler or a lambda
promotion strategy states none - override `permanentGapThreshold()` on the strategy). **Never deduplicate in a handler by "highest `GlobalEventOrder` seen"**:
it drops exactly these events. Deduplicate by event id, or rely on `EventOrder` per aggregate.

### Configuration

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.gap.*;

// Enable - PostgresqlEventStore.withGapHandling(unitOfWorkFactory, persistenceStrategy) is the shorthand
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     ...
                                     .setEventStreamGapHandlerFactory(es -> new PostgresqlEventStreamGapHandler<>(unitOfWorkFactory))
                                     .build();

// Disable - NoEventStreamGapHandler is the builder's default, so just leave the factory unset
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     ...
                                     .build();

// Reset permanent gaps
eventStreamGapHandler.resetPermanentGapsFor(AggregateType.of("Orders"));
```

## Interceptors & EventBus

### EventStoreInterceptor Interface

**Interface**: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptor`

Allows modification of events before persistence or after load/fetch. Each method supports before, after, or around interception logic.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptor;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptorChain;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateEventStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.PersistedEvent;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.operations.*;

public interface EventStoreInterceptor extends Interceptor {
    // Intercept appendToStream/startStream
    default <ID> AggregateEventStream<ID> intercept(
            AppendToStream<ID> operation,
            EventStoreInterceptorChain<AppendToStream<ID>, AggregateEventStream<ID>> chain) {
        return chain.proceed();
    }

    // Intercept fetchStream
    default <ID> Optional<AggregateEventStream<ID>> intercept(
            FetchStream<ID> operation,
            EventStoreInterceptorChain<FetchStream<ID>, Optional<AggregateEventStream<ID>>> chain) {
        return chain.proceed();
    }

    // Intercept loadLastPersistedEventRelatedTo
    default <ID> Optional<PersistedEvent> intercept(
            LoadLastPersistedEventRelatedTo<ID> operation,
            EventStoreInterceptorChain<LoadLastPersistedEventRelatedTo<ID>, Optional<PersistedEvent>> chain) {
        return chain.proceed();
    }

    // Intercept loadEvent
    default Optional<PersistedEvent> intercept(
            LoadEvent operation,
            EventStoreInterceptorChain<LoadEvent, Optional<PersistedEvent>> chain) {
        return chain.proceed();
    }

    // Intercept loadEvents
    default List<PersistedEvent> intercept(
            LoadEvents operation,
            EventStoreInterceptorChain<LoadEvents, List<PersistedEvent>> chain) {
        return chain.proceed();
    }

    // Intercept loadEventsByGlobalOrder
    default Stream<PersistedEvent> intercept(
            LoadEventsByGlobalOrder operation,
            EventStoreInterceptorChain<LoadEventsByGlobalOrder, Stream<PersistedEvent>> chain) {
        return chain.proceed();
    }
}
```

### EventStoreInterceptorChain Interface

**Interface**: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptorChain`

```java
public interface EventStoreInterceptorChain<OPERATION, RESULT> {
    RESULT proceed();
    OPERATION operation();
    EventStore eventStore();
}
```

### Interceptor Management

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptor;

// Add single interceptor
eventStore.addEventStoreInterceptor(new LoggingEventStoreInterceptor());

// Add multiple interceptors
eventStore.addEventStoreInterceptors(List.of(interceptor1, interceptor2));

// Remove interceptor
eventStore.removeEventStoreInterceptor(interceptor);
```

### Interceptor Ordering

Uses `@InterceptorOrder` from `dk.trustworks.essentials.shared.interceptor`. **Lower value = higher priority (runs first)**.

```java
import dk.trustworks.essentials.shared.interceptor.InterceptorOrder;

@InterceptorOrder(1)   // Runs FIRST
public class SecurityInterceptor implements EventStoreInterceptor { ... }

@InterceptorOrder(10)  // Runs SECOND (default order is 10)
public class LoggingInterceptor implements EventStoreInterceptor { ... }
```

⚠️ Interceptors automatically sorted by `ConfigurableEventStore` on registration.

### Custom Interceptor Example

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptor;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.EventStoreInterceptorChain;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateEventStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.operations.AppendToStream;
import dk.trustworks.essentials.shared.interceptor.InterceptorOrder;

@InterceptorOrder(5)
public class LoggingEventStoreInterceptor implements EventStoreInterceptor {
    @Override
    public <ID> AggregateEventStream<ID> intercept(
            AppendToStream<ID> op,
            EventStoreInterceptorChain<AppendToStream<ID>, AggregateEventStream<ID>> chain) {
        log.info("Appending {} events to {}/{}", op.getEventsToAppend().size(),
            op.aggregateType, op.aggregateId);
        var result = chain.proceed();
        log.info("Persisted: {}", result.eventList().stream()
            .map(e -> e.globalEventOrder().longValue()).toList());
        return result;
    }
}
```

### Built-in Interceptors

**Base package**: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor`

| Interceptor | Package Suffix | Purpose |
|-------------|----------------|---------|
| `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream` | — | Publish events at `CommitStage.Flush` (requires `EventStoreEventBus`) |
| `MicrometerTracingEventStoreInterceptor` | `.micrometer` | Distributed tracing with Micrometer |
| `RecordExecutionTimeEventStoreInterceptor` | `.micrometer` | Execution time metrics |

None of the three carries `@InterceptorOrder`, so all run at the default order 10; interceptors with equal orders keep
their registration order (the sort is stable).

### Changing what is appended or loaded

The shared contract ([LLM-shared.md § Changing what an operation carries](./LLM-shared.md#changing-what-an-operation-carries)):
change the input with the operation's setter before `chain.proceed()`, the output by returning something else.

- **Input setters**: `AppendToStream.setEventsToAppend(...)`, `setAppendEventsAfterEventOrder(...)`;
  `FetchStream.setEventOrderRange(...)`, `setTenant(...)`; `LoadEventsByGlobalOrder.setGlobalEventOrderRange(...)`,
  `setIncludeAdditionalGlobalOrders(...)`, `setOnlyIncludeEventIfItBelongsToTenant(...)`. `LoadEvent`, `LoadEvents`,
  `LoadEventsCausedBy` and `LoadLastPersistedEventRelatedTo` carry query keys only - transform their result.
- **Output copies**: `PersistedEvent.withEvent(EventJSON)` and `withMetaData(EventMetaDataJSON)` copy every other
  property. The copy is a `DefaultPersistedEvent` and `equals` the original (same `eventId`); use `valueEquals` to tell
  them apart.
- **Rebuilding a `FetchStream` result** needs the aggregate type's stream configuration, which only
  `ConfigurableEventStore` exposes:

```java
@Override
public <ID> Optional<AggregateEventStream<ID>> intercept(FetchStream<ID> operation,
        EventStoreInterceptorChain<FetchStream<ID>, Optional<AggregateEventStream<ID>>> chain) {
    var configuration = ((ConfigurableEventStore<?>) chain.eventStore())
            .getAggregateEventStreamConfiguration(operation.aggregateType);
    return chain.proceed().map(stream -> AggregateEventStream.of(configuration,
                                                                 stream.aggregateId(),
                                                                 stream.eventOrderRangeIncluded(),
                                                                 stream.events().map(e -> e.withEvent(decrypt(e.event())))));
}
```

⚠️ **Encrypting on append, with `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream`.** It publishes the
`AggregateEventStream` its `proceed()` returned to in-transaction subscribers. An encrypting interceptor ordered after
it (order > 10, inside it) must return the plaintext events in its result, or those subscribers receive ciphertext;
one ordered before it (order < 10) leaves nothing to restore, because publication has already happened when its
`proceed()` returns.

### EventStoreEventBus

Optional shared event bus. If not provided, default instance created.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.bus.EventStoreEventBus;

var eventBus = new EventStoreEventBus(unitOfWorkFactory);
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     ...
                                     .setEventStoreEventBus(eventBus)
                                     .build();

// Sync and async subscribers receive a PersistedEvents for EVERY commit stage - filter on commitStage
eventBus.addSyncSubscriber(event -> {        // on the committing thread, inside the transaction at BeforeCommit
    if (event instanceof PersistedEvents persisted && persisted.commitStage == CommitStage.BeforeCommit) {
        persisted.events.forEach(e -> updateProjection(e));
    }
});
eventBus.addAsyncSubscriber(event -> {
    if (event instanceof PersistedEvents persisted && persisted.commitStage == CommitStage.AfterCommit) {
        persisted.events.forEach(e -> sendNotification(e));
    }
});
```

**CommitStage**: `Flush` (with interceptor), `BeforeCommit`, `AfterCommit`, `AfterRollback`.

**Order**: sync subscribers run one at a time, lowest `@EventHandlerOrder` first
([LLM-reactive.md](./LLM-reactive.md#ordering-synchronous-event-handlers)). An exception at `BeforeCommit` stops the
subscribers after it and rolls the transaction back.

**Events appended by a `BeforeCommit` subscriber** (also an `InTransactionEventProcessor` handler) are saved in the same
transaction and published at `BeforeCommit` themselves, in a new round to all subscribers. That holds for a direct
`appendToStream` as well as for repositories and deciders that append at commit. So:

- `BeforeCommit` can be published several times per commit, each time with only the events not published there before, and
  the list can be empty. `AfterCommit` is published once, with all of them.
- ⚠️ Never append unconditionally: check the event types first. A subscriber that directly appends in reaction to its own events fails
  the commit with a `UnitOfWorkException` after 1000 rounds; one that does so through a repository never finishes.

## Event Causation

Every persisted event can record the id of the event that caused it: `PersistedEvent.causedByEventId()`, column
`caused_by_event_id`. Design: [`docs/design/event-causation.md`](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/design/event-causation.md).

**On by default with the Spring Boot starter.** `essentials.eventstore.causation.enabled=false` turns off everything
that writes it. Correlation ids are not populated - use trace context (OpenTelemetry) for "what did this request do".

### What records a cause

The framework binds "the event that caused the current work" (`CausationContext`, a `ScopedValue` in
[foundation](./LLM-foundation.md#event-causation)) around every handler it delivers a `PersistedEvent` to, and
`CausationPersistableEventEnricher` writes it on every event appended inside that binding:

| Delivery | Cause bound |
|---|---|
| `EventProcessor` `@MessageHandler` (`REQUIRED` and `UnitOfWorkMode.NONE`) | the delivered event, enclosing the handler's UnitOfWork commit |
| `ViewEventProcessor`, `InTransactionEventProcessor` | the delivered event |
| Async and in-transaction subscriptions (`PersistedEventHandler`, `TransactionalPersistedEventHandler`) | the delivered event |
| Batched subscriptions (`BatchedPersistedEventHandler`) | **nothing** - bind per event yourself (below) |
| `Inbox`, `Outbox`, `DurableLocalCommandBus.sendAndDontWait` | the cause bound when the message was queued (carried in `MessageMetaData`) |
| `CommandBus.send`; `sendAsync` / `LocalCommandBus.sendAndDontWait` | the sender's cause (the async ones via `CausationCommandContextPropagator`) |
| HTTP requests, schedulers | nothing - no causing event; correct |

Lazily appending repositories (`StatefulAggregateRepository`, `FlexAggregateRepository`, decider `CommandHandler`)
record the cause bound when the aggregate *joined the UnitOfWork*, not the one bound at commit.

**Rules**
- A cause set by your own `PersistableEventMapper` is never overwritten.
- No cause bound = no cause written; never an error.
- A cause a UUID-typed event-id column cannot hold is dropped with a WARN; it never fails the append.
- A policy waiting for two inputs records the event whose delivery completed it.

### Binding a cause yourself

```java
// A webhook answering an event you can look up (e.g. by idempotency key)
CausationContext.where(fundsCaptureRequestedEventId)
                .run(() -> inbox.addMessageReceived(new RecordCaptureOutcome(paymentId)));

// A batch handler reacting per event
for (var event : events) {
    CausationContext.where(event.eventId()).run(() -> react(event));
}

// Read it (logging, or recording it in your own state). Deciders are never given it.
Optional<EventId> cause = CausationContext.current();
```

Bindings nest - the innermost wins. `CausationContext.where(Optional.empty())` binds "no cause" and hides an outer one.

### Looking causes up

```java
// What caused this? Searches every registered aggregate type; uses the event-id index.
Optional<PersistedEvent> event = eventStore.findEvent(eventId);
Optional<PersistedEvent> cause = event.flatMap(PersistedEvent::causedByEventId).flatMap(eventStore::findEvent);

// What did this cause? Direct effects; table-name order, then global order within a type.
List<PersistedEvent> effects = eventStore.loadEventsCausedBy(eventId);   // needs the index below
```

Both need an active UnitOfWork. Only aggregate types registered with this event store are searched.

**The caused-by index** (`essentials.eventstore.causation.index-enabled=true`, or
`SeparateTablePerAggregateTypePersistenceStrategy.enableCausationIndex()`): a partial index
(`WHERE caused_by_event_id IS NOT NULL`) on every event-stream table, created by the schema harness. Off by default;
without it `loadEventsCausedBy` throws `CausationIndexNotEnabledException` instead of scanning every table.
On a large existing table, build it concurrently first with the statement from
`SeparateTablePerAggregateTypePersistenceStrategy.causationIndexStatement(configuration)` (replace `CREATE INDEX` with
`CREATE INDEX CONCURRENTLY`); enabling the property then finds it in place. In `essentials.schema.mode=validate` the
index is a schema change to apply first.

The admin API exposes both directions, and lists an aggregate's recent events as the place to start - see
[admin API](./LLM-admin-api.md). The console's *Event causation* page takes an aggregate type and id, or an event id.

**Cost** (performance lab, `EventCausationCostIT`): no measurable throughput or latency difference on appends or
through an `EventProcessor`; WAL grows by the stored id (~40 bytes per event). Across a durable queue, ~116 bytes of
WAL per message and about 0.5% throughput.

## Multitenancy

Configure `TenantSerializer` with `SeparateTablePerAggregateTypePersistenceStrategy` and expand `PersistableEventMapper` with tenant mapping.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.TenantSerializer;

// Enable multi-tenancy
var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(
    jdbi, unitOfWorkFactory, eventMapper,
    SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardConfiguration(
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB,
        new TenantSerializer.TenantIdSerializer()  // Enable
    )
);

// Associate tenant in PersistableEventMapper
return PersistableEvent.from(..., tenantResolver.getCurrentTenant());

// Tenant-scoped queries
Stream<PersistedEvent> stream = eventStore.fetchStream(orders, orderId, tenant);
Stream<PersistedEvent> events = eventStore.loadEventsByGlobalOrder(
    orders,
    LongRange.from(GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER.longValue()),
    List.of(),
    tenant
);

// Read tenant
event.tenant().ifPresent(t -> log.info("Tenant: {}", t));
```

**Built-in**: `TenantId`, `TenantSerializer.TenantIdSerializer`, `TenantSerializer.NoSupportForMultiTenancySerializer`.
A custom `TenantSerializer` must round-trip: equal tenants serialize to equal strings, since tenant filtering compares the serialized form.

## Configuration

### EventStoreSubscriptionObserver

Interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.EventStoreSubscriptionObserver`

Observability for `EventStore` operations and subscription lifecycle.

**Tracks**: Subscription lifecycle, event polling, event handling, resume point resolution.

**Implementations**:

| Implementation | Use Case |
|----------------|----------|
| `NoOpEventStoreSubscriptionObserver` | Default - no observability |
| `MeasurementEventStoreSubscriptionObserver` | Micrometer metrics (production) |
| `StatisticsCollectingEventStoreSubscriptionObserver` | Decorator - records per-subscription statistics for the admin API, then forwards to a delegate |

**Failure and error-policy callbacks**:

| Callback | Called when |
|----------|-------------|
| `handleEventFailed(PersistedEvent, PersistedEventHandler, Throwable, EventStoreSubscription)` | Async `PersistedEventHandler` failed and the `SubscriptionErrorPolicy` gave up (event about to be skipped, or stopped at) |
| `handleEventBatchFailed(List<PersistedEvent>, BatchedPersistedEventHandler, Throwable, EventStoreSubscription)` | Same for a `BatchedPersistedEventHandler` - batch failures arrive **here, not** in `handleEventFailed`. Default no-op |
| `handleEventFailed(PersistedEvent, TransactionalPersistedEventHandler, Throwable, EventStoreSubscription)` | In-transaction handler failed (the exception then rolls back the caller) |
| `subscriptionStoppedByErrorPolicy(GlobalEventOrder stoppedAtGlobalEventOrder, Throwable cause, EventStoreSubscription)` | A stopping policy (`stop()`, `retryThenStop(...)` - the default) halted an async subscription. Once per stop, after the failure callback, with `isStoppedByErrorPolicy()` already `true`; for a batch, `stoppedAtGlobalEventOrder` is the batch's first event. An event that keeps failing stops the subscription again after every auto-resume, so it fires again each time. Default no-op. Unlike the failure callbacks it fires for stops only, never for skipped events. To alert, use the `essentials.eventstore.subscription.stopped` gauge (below) |
| `subscriptionSkippedEventAfterAutoResumes(GlobalEventOrder skippedGlobalEventOrder, int autoResumes, Throwable cause, EventStoreSubscription)` | Opt-in `AutoResume.skippingAfter(...)` only: the subscription had been resumed `maxAttempts` times at the event, failed again, and skipped it instead of stopping - after the failure callback; the resume point moves past it and it is not redelivered. For a batch, the batch's first event. Default no-op. The callback to alert on for an event given up for good |

None of them fires for an event whose retries were abandoned because the subscription was being stopped - it is handled again on restart.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.micrometer.*;

// No observability: NoOpEventStoreSubscriptionObserver is the builder's default
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()...build();

// With Micrometer
var observer = new MeasurementEventStoreSubscriptionObserver(
    MeasurementTaker.builder()
                    .setLoggingRecorder(MeasurementEventStoreSubscriptionObserver.class,
                                        LogThresholds.defaultThresholds())   // Log slow operations
                    .setMeterRegistry(meterRegistry)
                    .build(),
    null,            // Optional module tag
    meterRegistry);  // Failure counters - null (or the 2-arg constructor) records none
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     ...
                                     .setEventStoreSubscriptionObserver(observer)
                                     .build();
```

The third argument enables the failure counters. They count whether or not the `MeasurementTaker` records timings;
the Spring Boot starter always passes its `MeterRegistry`.

| Counter | Counts | Tags |
|---------|--------|------|
| `essentials.eventstore.subscription.handle_event_failed` | Async events given up on - skipped or stopped at, see [Direct async subscribers retry, stop and resume at a failing event](#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event). A failed batch counts each event | `subscriber_id`, `aggregate_type`, `event_handler`, `event_type`, optional `Module` |
| `essentials.eventstore.subscription.handle_event_transactional_failed` | In-transaction handler failures | same |
| `essentials.eventstore.subscription.stopped_by_error_policy` | Async subscriptions halted by a stopping policy, one per stop (an auto-resume that fails again adds one) - a history, **not** the alerting signal | `subscriber_id`, `aggregate_type`, optional `Module` |
| `essentials.eventstore.subscription.skipped_after_auto_resumes` (`MeasurementEventStoreSubscriptionObserver.SUBSCRIPTION_SKIPPED_EVENT_AFTER_AUTO_RESUMES_METRIC`) | Events (batches) skipped by opt-in `AutoResume.skippingAfter(...)` once their resumes were used up - each one given up for good; alert on `increase(...) > 0` | `subscriber_id`, `aggregate_type`, optional `Module` |

**Alert on the gauge, not the counter.** A counter records that a stop happened, not that a subscription is stopped
now: `increase(...[window]) > 0` resolves while the projection is still halted, raw `> 0` keeps firing after a
restart, `resetFrom` or fenced-lock hand-over started it again. `SubscriptionStoppedMicrometerMonitor` publishes the
level-triggered gauge `essentials.eventstore.subscription.stopped` - `1` while `isStoppedByErrorPolicy()` or
`isRecoveringFromErrorPolicyStop()` (resumed, but not yet past the failed event), else `0` - so it stays `1` through the
automatic resumes of a poison event, and an alert's `for:` duration is not reset by them;
tags `subscriber_id`, `aggregate_type`, optional `Module`. It is an `EventStoreSubscriptionMonitor`, so it is
registered by `EventStoreSubscriptionMonitorManager` within one monitoring interval of the subscription becoming
active, and read live on every scrape (an unsubscribed subscription reads `0`). Per JVM: an exclusive subscription
reads `1` only where it holds the lock, so aggregate with `max`, not `sum`.

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.monitoring.*;

var monitorManager = new EventStoreSubscriptionMonitorManager(
    true, Duration.ofMinutes(1), subscriptionManager,
    List.of(new SubscriptionStoppedMicrometerMonitor(subscriptionManager, meterRegistry, null)));  // null = no Module tag
monitorManager.start();
// alert: max by (subscriber_id, aggregate_type) (essentials_eventstore_subscription_stopped) == 1
```

The Spring Boot starter wires it whenever a `MeterRegistry` is present (not gated by `management.tracing.enabled`);
`essentials.eventstore.subscription-monitor.enabled=false` turns it off together with every other monitor.

The lag gauge `DurableSubscriptions_EventOrder_Diff` (`SubscriberGlobalOrderMicrometerMonitor`, same constructor shape plus
the `EventStoreUnitOfWorkFactory`) is wired the same way since 0.60.1. It reads `highest global order persisted - resume
point + 1` (the resume point is the next order to read), so `0` = caught up, `1` = one event unread; holes count as
events. A resume point ahead of the head - a reset or restored database, where the subscriber silently skips events -
reads `0` and logs one WARN per episode.

The SPI has a single slot, so collecting statistics **composes** with the metrics observer rather than replacing it:

```java
var statisticsRegistry = new SubscriptionStatisticsRegistry();      // read by EventStoreApi
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     ...
                                     .setEventStoreSubscriptionObserver(new StatisticsCollectingEventStoreSubscriptionObserver(observer, statisticsRegistry))
                                     .build();
```

The Spring Boot starter wires exactly that by default (`essentials.eventstore.subscription-manager.statistics.enabled=true`, `...max-tracked-subscriptions=1000`). Defining your own `EventStoreSubscriptionObserver` bean replaces both - wrap it the same way to keep the statistics.

**Statistics scope**: counters live in the JVM that runs the subscription. `EventStoreApi.findAllSubscriptions` reports database-backed resume points and therefore every instance's subscriptions; `findSubscriptionStatistics` only answers for subscriptions running in the instance queried. An exclusive subscription handles events only where it holds its fenced lock, so zero throughput on the other instances is normal. Polling counters are not zero under CDC: a subscription polls when it is established while CDC is not yet active (common at start-up) and whenever it falls back to polling, and stops once it switches to the CDC bus; the CDC catch-up (backfill) before that switch is not counted as polling. `resetFrom(...)` does not clear the counters - it is reported as a reset instead.

**Gap statistics** (`SubscriptionStatistics.gaps()`, admin API `gaps`): `newTransientGaps`, `resolvedTransientGaps`, `promotedToPermanentGaps`, plus when the last new and last promoted gap happened. Counted on every path that reconciles gaps, CDC backfill included, from the rows the reconciliation actually changed, and only after its unit of work commits. Transient gaps appearing and resolving is normal under concurrent writers; a rising `promotedToPermanentGaps` means global orders this subscriber stopped waiting for. `polling.gapReconciliations` is not a gap count - it is one per poll that ran reconciliation, gap or no gap. A custom `SubscriptionGapHandler` reports its outcome by overriding `reconcileGapsAndReport`; the default reports nothing.

See [README EventStoreSubscriptionObserver](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/postgresql-event-store/README.md#eventstoresubscriptionobserver) for metrics and custom implementations.

### Schema ownership and notify triggers

Every schema-owning class - `SeparateTablePerAggregateTypePersistenceStrategy`, `PostgresqlDurableSubscriptionRepository`,
`PostgresqlEventStreamGapHandler`, `CdcInboxRepository` - creates its tables itself by default, and takes a
`SchemaOwnership` (builder setter or constructor overload) to leave them to a schema harness instead
([LLM-foundation.md](./LLM-foundation.md#database-schema-harness)). The persistence strategy is a `DynamicSchemaContributor`: event-stream tables registered after the
harness ran go through its applier, so in `validate` mode registering an `AggregateType` whose table is not in the
ledger throws `SchemaValidationException`.

NOTIFY-driven polling wake-up (without Spring): `var eventStreamTables = EventStreamTableNotificationDuplicationFilter.registerWith(listener);`
then `strategy.enableNotifyTriggers(eventStreamTables::listenTo)`. The filter collapses each event-stream table's
notifications to one per listener poll (it needs the listener's `filterDuplicateNotifications=true`, else it only WARNs)
and leaves every other table's notifications - the durable queues' - alone; without it the listener publishes one bus
event per appended transaction, and a slow asynchronous subscriber on the bus delays every subscription wake-up.
Spring wires it for you.
The `pg_notify` trigger is then part of each table's schema. `enableNotifyTriggerInstallation(NotifyTriggerInstaller)`
is deprecated - it runs the trigger DDL itself, where `validate`/`emit` cannot see it - and the two exclude each other.

Interruptible wake-up (opt-in, S2): `new NotifyPollingSettings(true, initialDelay, maxDelay, multiplier, true)` (or
`.withInterruptibleWait(true)`; Spring: `essentials.eventstore.subscription-manager.notify-polling.interruptible-wait=true`)
makes `NotifyAwareEventStorePollingOptimizer` end the wait between polls when the table's notify epoch moves, instead of
only shortening the next wait. `max-delay` then caps the query rate of a quiet subscription without being its wake-up
latency; the latency floor is the shared `MultiTableChangeListener` polling interval (Spring
`essentials.multi-table-change-listener.polling-interval`, default 50 ms - lowering it runs no SQL, but also changes the
durable queues' wake-ups). Early wake-ups are capped at one per `initialDelay` per subscription. A custom
`EventStorePollingOptimizer` can do the same through the default methods `eventStorePollingStarting()` (read what you
compare against **before** the poll, or a NOTIFY landing mid-poll is lost) and `awaitNextPoll(delayMs)` (default
`Thread.sleep`; must return within `delayMs` and let an interrupt end it). A **decorating** optimizer (metrics/logging
wrapper) must forward **both** methods to its delegate: forwarding neither silently makes the wake-up latency the full
`max-delay`; forwarding only `awaitNextPoll` makes the subscription poll every `initialDelay` for ever. Nothing logs either.
Lost NOTIFYs: when the listener re-establishes a lost LISTEN connection it publishes `ListenConnectionReestablished` on its
bus and `NotifyEpochSource` advances every epoch, so every waiting subscription polls once at once (one extra poll each)
instead of sleeping out `max-delay`. A NOTIFY lost any other way (a bus dropping on overflow) still costs up to `max-delay`,
so keep `max-delay` an acceptable worst-case latency even with the interruptible wait.

### IdentifierColumnType

Enum: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.IdentifierColumnType`

| Value | PostgreSQL Type | Use Case |
|-------|-----------------|----------|
| `UUID` | UUID | UUID-based IDs (recommended - requires all IDs are UUIDs / use `RandomIdGenerator`) |
| `TEXT` | TEXT | String-based IDs |

### JSONColumnType

Enum: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.JSONColumnType`

| Value | PostgreSQL Type | Use Case |
|-------|-----------------|----------|
| `JSONB` | JSONB | **Recommended** - indexable, queryable |
| `JSON` | JSON | Raw JSON |

### EventStreamTableColumnNames

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.EventStreamTableColumnNames;

// Use defaults (recommended)
var columns = EventStreamTableColumnNames.defaultColumnNames();

// Custom (⚠️ sanitize all names - see Security section)
var columns = EventStreamTableColumnNames.builder()
    .globalOrderColumn("global_order")
    .timestampColumn("timestamp")
    .eventIdColumn("event_id")
    .aggregateIdColumn("aggregate_id")
    .eventOrderColumn("event_order")
    .eventTypeColumn("event_type")
    .eventRevisionColumn("event_revision")
    .eventPayloadColumn("event_payload")
    .eventMetaDataColumn("event_metadata")
    .causedByEventIdColumn("caused_by_event_id")
    .correlationIdColumn("correlation_id")
    .tenantColumn("tenant")
    .build();
```

### Event Polling (Low-Level)

**Prefer `EventStoreSubscriptionManager` for production.**

```java
// Backpressure-supporting
Flux<PersistedEvent> flux = eventStore.pollEvents(
    aggregateType,
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,
    Optional.of(100),                            // batch size
    Optional.of(Duration.ofMillis(500)),         // poll interval
    Optional.of(tenant),
    Optional.of(SubscriberId.of("custom")),
    Optional.of(EventStorePollingOptimizer.simpleJitterAndBackoff("custom"))
);

// An EventStorePollingOptimizer whose currentDelayMs() is 0 after an empty poll still waits the polling interval, unless it
// overrides mayRepollImmediatelyAfterAnEmptyPoll() to return true (only NotifyAwareEventStorePollingOptimizer does).
// A polling worker whose thread is interrupted without a cancel ends the flux with an InterruptedException (+ WARN):
// never interrupt the polling thread from a handler

// No backpressure
Flux<PersistedEvent> unbounded = eventStore.unboundedPollForEvents(...);

// Synchronous
Stream<PersistedEvent> events = eventStore.loadEventsByGlobalOrder(
    orders, LongRange.from(1, 1000));
```

**Transactions.** Each poll runs in a `UnitOfWork` of its own, which it commits (or rolls back on error) before the
events reach your subscriber — your handling of an event is not part of the poll's transaction. `pollEvents` always
polls on a dedicated thread. The first poll of `unboundedPollForEvents` runs on the thread that subscribes; if that
thread is already inside a `UnitOfWork`, the poll joins it and leaves ending it to you (on a polling error it only marks
it rollback-only). Up to and including 0.50.0 both methods could leave a poll's transaction open when the subscription
was disposed right after an idle poll — the connection stayed `idle in transaction` and held a lock that blocks
`DROP`/`TRUNCATE`/`ALTER TABLE` on the event table — and the unbounded variant committed a joined `UnitOfWork`. Fixed in
0.60.0.

## Gotchas

### ✅ Do

- Use `InTransactionEventProcessor` for consistent projections
- Use optimistic concurrency: `appendToStream(orders, id, EventOrder.of(5), event)`
- Handle `OptimisticAppendToStreamException` and retry with current state
- Use `JSONB` for better query performance
- Use `standardSingleTenantConfiguration()` or `standardConfiguration()` factory methods
- Use immutable event classes (records or final fields)
- Include `OrderedMessage` parameter in `@MessageHandler` when needed
- Use durable subscriptions (`EventStoreSubscriptionManager`) for production
- Declare a blocking-I/O handler `@MessageHandler(unitOfWork = UnitOfWorkMode.NONE)` on an `EventProcessor`, make it idempotent, and time the call out well inside `messageHandlingTimeout`

### ❌ Don't

- Skip concurrency control: `appendToStream(orders, id, event)` (lower performance, no optimistic concurrency)
- Use mutable events with setters
- Use transient subscriptions for critical processing
- Trust `GlobalEventOrder` for strict ordering - only `EventOrder` guaranteed per-aggregate
- Forget to sanitize table/column names from external input
- Use `EventProcessor` for projections - use `InTransactionEventProcessor` or `ViewEventProcessor`
- Process events outside `UnitOfWork` when using in-transaction subscriptions
- Perform blocking I/O in a default (`REQUIRED`) handler - it holds a pooled connection in `idle in transaction` for the whole call; use `UnitOfWorkMode.NONE` and wrap the tail
- Use a non-exclusive `subscribeToAggregateEventsAsynchronously(...)` for a consumer that must run once per cluster - it runs on every instance that subscribes, so each instance handles the events and nothing orders the handling across instances; use `exclusivelySubscribeToAggregateEventsAsynchronously(...)`, which holds a `FencedLock` so only one subscriber per `SubscriberId` is active at a time

### Common Mistakes

| Mistake | Problem | Solution |
|---------|---------|----------|
| `appendToStream(orders, id, event)` | No concurrency control | Use `appendToStream(orders, id, EventOrder.of(n), event)` |
| Using `eventStore.pollEvents()` | Transient, loses events on restart | Use `subscriptionManager.subscribeToAggregateEventsAsynchronously()` |
| Using `EventProcessor` for projections | Eventual consistency | Use `InTransactionEventProcessor` (strong) or `ViewEventProcessor` (low-latency) |

### Direct async subscribers retry, stop and resume at a failing event

A `PersistedEventHandler` or `BatchedPersistedEventHandler` subscribed with `subscribeToAggregateEventsAsynchronously`,
`exclusivelySubscribeToAggregateEventsAsynchronously` or `batchSubscribeToAggregateEventsAsynchronously` runs in its own
`UnitOfWork`. I/O errors are retried forever; **any other exception goes to the subscription's `SubscriptionErrorPolicy`**
(`dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription`). The default,
`SubscriptionErrorPolicy.defaultPolicy()`, retries the event 3 times (`DEFAULT_MAX_RETRIES`), then stops the subscription
*at* it and resumes it by itself until the event succeeds: no event is skipped and no subscription stays halted - but an
event that can never succeed (a poison event) holds up every later event of that subscription until it is fixed.
**0.50 skipped the event instead** - one ERROR line, the resume point past it, never redelivered; `skip()` keeps that.

| Policy | On a non-I/O handler exception |
|---|---|
| `SubscriptionErrorPolicy.defaultPolicy()` (default) | `retryThenStop(3)` with `AutoResume.defaults()` - retry, stop, resume by itself (below) |
| `SubscriptionErrorPolicy.skip()` | Log at ERROR ("Skipping … event because of error"), advance past the event, continue. Never redelivered, not after a restart either - a projection silently misses the event |
| `SubscriptionErrorPolicy.retryThenSkip(n[, initialBackoff, maxBackoff])` | Call the handler again up to `n` times (new `UnitOfWork` each, exponential backoff, later events wait), then skip as above |
| `SubscriptionErrorPolicy.stop()` | On the **first** failure: log at ERROR and stop at the event without advancing the resume point; the subscription continues *at* it when resumed - by itself (auto-resume, below) or by hand (`EventStoreSubscription#resumeIfStoppedByErrorPolicy()`, admin API) - or started again (restart, fenced-lock hand-over, `resetFrom`). A permanent failure stops it again - the subscription stalls rather than loses the event |
| `SubscriptionErrorPolicy.retryThenStop(n[, initialBackoff, maxBackoff])` | Retry as `retryThenSkip`, then stop as `stop()` - the default's mode, and **the choice for a projection that must not skip**: `stop()` also halts on a transient non-I/O failure (serialization failure / deadlock `40001`/`40P01`, `55P03`, optimistic-concurrency conflict), which `IOExceptionUtil` does not retry |

**A stopped subscription resumes by itself.** The policy's `autoResume()` component, a
`SubscriptionErrorPolicy.AutoResume(enabled, initialDelay, maxDelay, maxAttempts)` (ignored by the skipping modes), schedules
`resumeIfStoppedByErrorPolicy()` after each stop; the delay doubles with every resume at the same event and the count
starts over at another event:

| `AutoResume` | Behaviour |
|---|---|
| `AutoResume.defaults()` (default) | Resume after 10 s (`DEFAULT_INITIAL_DELAY`), doubling up to 5 min (`DEFAULT_MAX_DELAY`), for as long as the event fails - `maxAttempts` = `UNLIMITED_ATTEMPTS` (`0`), never skips |
| `AutoResume.unlimited(initialDelay, maxDelay)` | The same with your own delays |
| `AutoResume.skippingAfter(maxAttempts, initialDelay, maxDelay)` | Once resumed `maxAttempts` times at the same event, the next give-up **skips** it instead of stopping: ERROR log, observer `subscriptionSkippedEventAfterAutoResumes(...)`, counter `essentials.eventstore.subscription.skipped_after_auto_resumes`. Count is in-memory per instance - a restart, redeploy, lock hand-over or re-subscribe starts it over; a resume that throws doesn't count |
| `AutoResume.disabled()` | Stays stopped until resumed by hand or started again |

Set it with `policy.withAutoResume(AutoResume)` / `policy.withoutAutoResume()`; `resumesAutomatically()` is true when the
mode stops and auto-resume is enabled. Every factory and the 4-argument constructor carry `AutoResume.defaults()`. Every
stop is still reported (log, `subscriptionStoppedByErrorPolicy`, the `stopped_by_error_policy` counter) and
`isStoppedByErrorPolicy()` stays `true` between attempts. A pending resume is cancelled when the subscription is stopped,
unsubscribed or `resetFrom` (which also forgets the count), loses its fenced lock, or the application starts shutting down;
a manual resume runs at once and cancels it. **Only subscriptions an `EventStoreSubscriptionManager` creates resume by
themselves** - a subscriber built directly with `PersistedEventSubscriberBuilder` / `BatchedPersistedEventSubscriberBuilder`
has no subscription to resume it, and those builders still default to `skip()`.

**`skippingAfter(...)` is opt-in for a reason.** For an `EventProcessor` (Inbox-forwarding) the policy governs only the
forward step - deserializing the event and adding it to the `Inbox`; a skip there drops the event *before* it reaches the
`Inbox`, so its dead-letter queue and DLQ monitoring never see it. A plain `PersistedEventHandler` has no dead-letter queue
at all. (`ViewEventProcessor` hands business failures off to its durable queue, so its policy rarely gives up.) Opt in only
where liveness beats the event, and alert on the skip counter.

```java
EventStoreSubscriptionManager.builder()
    // ...
    .setSubscriptionErrorPolicy(SubscriptionErrorPolicy.retryThenStop(5)
            .withAutoResume(SubscriptionErrorPolicy.AutoResume.unlimited(Duration.ofSeconds(30), Duration.ofMinutes(10))))
    // 0.50's behaviour instead: .setSubscriptionErrorPolicy(SubscriptionErrorPolicy.skip())
    .build();
```

Spring Boot: `essentials.eventstore.subscription-manager.error-policy.mode=skip|retry-n-then-skip|stop|retry-n-then-stop` (default `retry-n-then-stop`),
plus `.max-retries` (default 3, used by the two `retry-n-then-*` modes only - `stop` never retries), `.initial-backoff` (100ms), `.max-backoff` (1s),
and `.auto-resume.enabled` (`true`), `.auto-resume.initial-delay` (10s), `.auto-resume.max-delay` (5m), `.auto-resume.max-attempts` (`0` = unlimited).
Built directly, `PersistedEventSubscriberBuilder` and `BatchedPersistedEventSubscriberBuilder` take the same `setSubscriptionErrorPolicy(...)`.
The policy is per manager (a handler can override it - below), applies to a batch as a whole, does not touch in-transaction
subscriptions (the exception rolls back the caller), and for an Inbox-forwarding subscription governs the forward step only
(the message's handling is the Inbox's `RedeliveryPolicy`). Alert on the Micrometer counter
`essentials.eventstore.subscription.handle_event_failed` (tags `subscriber_id`, `aggregate_type`, `event_handler`,
`event_type`), which counts every event that exhausted the policy's retries. For durable per-event retry with dead-lettering,
forward to an `Inbox` (`EventProcessor`) instead.

**One manager, different policies per subscription.** A handler's own policy wins over the manager's, for its subscription only:
override `default Optional<SubscriptionErrorPolicy> subscriptionErrorPolicy()` on `PersistedEventHandler` /
`BatchedPersistedEventHandler` (default `Optional.empty()` = the manager's policy). `ViewEventProcessor` and `EventProcessor`
take it by overriding `protected Optional<SubscriptionErrorPolicy> getSubscriptionErrorPolicy()`. So projections can
`retryThenStop(...)` while side-effect subscribers on the same manager skip. Spring Boot has no per-subscriber property - the
`error-policy.*` properties set the manager's policy only.

```java
@Override
protected Optional<SubscriptionErrorPolicy> getSubscriptionErrorPolicy() {   // in a ViewEventProcessor / EventProcessor
    return Optional.of(SubscriptionErrorPolicy.retryThenStop(5));
}
```

**A handler can take a failed event over instead of the policy giving up.** `PersistedEventHandler#handOffFailedEvent(event, failure)`
(default `false`) is called on the delivery thread once the policy has used up its retries, in place of skipping or stopping, after
the event's `UnitOfWork` was rolled back - so take the event over in a `UnitOfWork` of your own (e.g. queue it). Return `true` and the
subscription carries on as if the event had been handled: no skip, no stop, no `handleEventFailed` callback, the resume point moves past
it. Return `false`, or throw, and the policy gives up as usual. Async subscriptions only, not in-transaction ones. A batched subscription's
`BatchedPersistedEventHandler#handOffFailedBatch(events, failure)` is the same for a whole batch; the subscriber calls its
overload `handOffFailedBatch(events, failure, subscriptionErrorPolicy)`, which hands over the policy that gave up on the batch and by
default delegates to the two-argument one. `ViewEventProcessor` uses `handOffFailedEvent` to
queue failures it could not queue in the subscription's `UnitOfWork`, and the two-argument `handOffFailedBatch` to handle a failed batch again event by event - see
[ViewEventProcessor](#vieweventprocessor).

**Retries block only their own subscription.** They are synchronous on the subscription's delivery thread (that is what keeps
events in order), and every async subscription has its own: polling `Publish-<subscriber>-<aggregateType>`, CDC
`Cdc-<subscriber>-<aggregateType>` (handed over from the shared `cdc-dispatcher` thread, which a handler never holds), batched
`BatchedEventSubscriber-<subscriber>-<aggregateType>-Handler`. Under CDC a subscription never back-pressures the CDC bus:
its hand-over buffers one polling page (`eventStorePollingBatchSize`), and a subscription further behind than that leaves
the bus on its own, catches up from the database and rejoins the bus - nothing lost or delivered twice. Each such overflow
logs a WARN and counts `essentials.cdc.eventstore.live_source.overflow.count` (not a CDC fallback), and rejoining logs
`Caught up after falling behind the CDC bus` at INFO; the other CDC subscriptions of its `AggregateType` and the dispatcher
are not held up, under either `essentials.eventstore.cdc.event-bus.overflow-policy`. Size `eventStorePollingBatchSize` to
absorb an ordinary burst; a larger one costs the subscription a catch-up. Every move onto the bus (warm-up, recovery from a
replication outage, after an overflow) catches up the same way first, so it is gap-free.

**Stopping during retries does not skip.** A stop while a retry is under way (shutdown, fenced-lock hand-over, `resetFrom`,
unsubscribe) abandons the retries: no failure callback, no ERROR, the resume point stays at the event, and the restarted
subscription handles it again. Stopping also interrupts a handler in progress - a single event on the polling path, a whole
batch for a batched subscription - and that event/batch is likewise handled again. Handlers must tolerate the repeat.
Only a real stop counts: under CDC a subscription switches between polling and the CDC bus (at boot, when replication drops or
recovers), which interrupts its delivery thread too, but a retry backoff it interrupts is waited out and the retries continue.

**Detect a stop explicitly** - a stopped subscription looks like a healthy one with no new events, and auto-resume does not
make a stop harmless: a subscription that keeps stopping at the same event is stuck on a poison event that needs a fix (fix the
handler or data, `resetFrom` past it, or opt in to `AutoResume.skippingAfter(...)`).
`EventStoreSubscription#isStoppedByErrorPolicy()` (true until the subscription is resumed or started again - and again after
every resume at an event that keeps failing), gauge
`essentials.eventstore.subscription.stopped` (`1` from the stop until the failed event is handled, handed off or skipped -
through every resume in between - **alert on this**; `EventStoreSubscription#isRecoveringFromErrorPolicyStop()` is the
resumed-but-not-yet-past half), observer callback
`subscriptionStoppedByErrorPolicy(...)`, counter `essentials.eventstore.subscription.stopped_by_error_policy` (one per stop -
records that a stop happened, so not an alert on its own), and admin API `ApiSubscription.stoppedByErrorPolicy`. **`isActive()` stays `true` after a stop, on purpose**: it means "running here" ("holds
the fenced lock" for exclusive subscriptions), the lock is kept so the event doesn't flap to a node that fails the same way,
and the manager's periodic checkpoint only saves active subscriptions - which is what persists the held resume point if the
process later dies without a graceful stop. Never use `isActive()` to detect a stop.

**Resume a stopped subscription without a restart** once the cause is fixed (auto-resume does the same on its schedule; a
manual resume runs at once and cancels the pending automatic one): `EventStoreSubscription#resumeIfStoppedByErrorPolicy()`,
`EventStoreSubscriptionManager#resumeSubscriptionIfStoppedByErrorPolicy(subscriberId, aggregateType)`, or the admin API
(`POST /event-store/subscriptions/{subscriberId}/aggregate-types/{aggregateType}/resume`, role `essentials_subscription_writer`).
Delivery restarts at the held resume point - the failed event (batch) is handled again first, nothing is skipped, and if it fails
again the policy applies again. Polling and CDC alike; an exclusive subscription keeps its fenced lock throughout. Returns `false`
and does nothing for a subscription that is not stopped - or not running in this instance: only the instance running it (for an
exclusive subscription, the lock holder) can resume it.

### Flush-published events cannot be recalled

With `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream` configured (Spring Boot:
`essentials.eventstore.auto-flush-and-publish-after-append-to-stream=true`), every `appendToStream` publishes the new events on
the local `EventStoreEventBus` at `CommitStage.Flush`, **before** the transaction commits. Rolling the transaction back undoes
the rows and the SQL of in-transaction subscribers, but not the publication: an async `EventBus` subscriber, or a sync
subscriber's non-transactional side effect (in-memory state, a remote call), has already seen events that never commit. When
the work that appended them is retried - a `SubscriptionErrorPolicy` retry, a durable-queue redelivery, your own retry - the
events are appended and published at `Flush` again. Subscribe to `Flush` only for work that rolls back with the transaction,
or make the subscriber tolerate uncommitted and repeated events.

### Handlers without their annotation

A handler method that lacks its `@MessageHandler` / `@EventHandler` annotation is never called. Whether anything
notices depends on the dispatcher:

| Dispatcher | Unmatched message/event |
|---|---|
| `ViewEventProcessor` | Ignored — it calls `allowUnmatchedMessages()`; since 0.60.1 counted and WARNed about (see [Unhandled event types](#unhandled-event-types)) |
| `EventProcessor`, `InTransactionEventProcessor` | Ignored — they call `allowUnmatchedMessages()`; since 0.60.1 counted and logged at DEBUG |
| Aggregates (`AggregateRoot`, `FlexAggregate`, `AggregateState`), `AnnotationBasedInMemoryProjector` | Ignored — an aggregate need not handle every event |
| `PatternMatchingMessageHandler`, `PatternMatchingQueuedMessageHandler`, `PatternMatchingPersistedEventHandler` | `IllegalArgumentException`, unless `allowUnmatchedMessages()` / `allowUnmatchedEvents()` was called |

In the first three rows a forgotten annotation drops the event with no error: a projection simply never updates, an
aggregate's state never changes. In the last row, on a durable queue, the `IllegalArgumentException` is a permanent
error and dead-letters the message on its first delivery (see
[LLM-foundation.md § The built-in permanent-error list](LLM-foundation.md#the-built-in-permanent-error-list)).
Annotate every handler explicitly, and assert in a test that each event type the processor or aggregate is meant to
handle actually changes something.

## Security

### ⚠️ Critical: SQL Injection Risk

Components allow customization of table/column/index/function names used with **String concatenation** → SQL injection risk.
Essentials applies naming convention validation as initial defense layer - **NOT exhaustive protection**.

**MUST sanitize**:
- `AggregateType` (converted to table name)
- `eventStreamTableName`
- All `EventStreamTableColumnNames` values
- `durableSubscriptionsTableName`

**Mitigation**:
- `PostgresqlUtil.checkIsValidTableOrColumnName()` provides initial validation
- **NOT** complete protection - NEVER use external/untrusted input
- Derive from controlled, trusted sources only
- Validate at application startup

See [README Security](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/postgresql-event-store/README.md#security) for details.

### What Validation Does NOT Protect Against

- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

## Related Modules

| Module | Purpose |
|--------|---------|
| [eventsourced-aggregates](./LLM-eventsourced-aggregates.md) | Aggregate patterns, `EventStreamEvolver`, `@EventHandler` |
| [spring-postgresql-event-store](./LLM-spring-postgresql-event-store.md) | Spring transaction integration |
| [spring-boot-starter-postgresql-event-store](./LLM-spring-boot-starter-modules.md#event-store-starter) | Spring Boot auto-configuration |
| [foundation](./LLM-foundation.md) | `UnitOfWork`, `FencedLock`, `DurableQueues`, `Inbox` |
| [postgresql-distributed-fenced-lock](./LLM-postgresql-distributed-fenced-lock.md) | Distributed locking |
| [postgresql-queue](./LLM-postgresql-queue.md) | Durable queues |
| [foundation-types](./LLM-foundation-types.md) | `AggregateType`, `EventId`, `EventOrder`, etc. |
