# Essentials Components - PostgreSQL Queue

> **NOTE:** **The library is WORK-IN-PROGRESS**

PostgreSQL implementation of the `DurableQueues` interface for durable message queuing.

**LLM Context:** [LLM-postgresql-queue.md](../../LLM/LLM-postgresql-queue.md)

## Table of Contents
- [Overview](#overview)
- [Maven Dependency](#maven-dependency)
- ⚠️ [Security](#security)
- [PostgreSQL-Specific Configuration](#postgresql-specific-configuration)
- [Polling Mechanisms](#polling-mechanisms)
- [Polling Optimization](#polling-optimization)
- [Table Schema](#table-schema)
- [Usage](#usage)
- [Comparison with MongoDB Implementation](#comparison-with-mongodb-implementation)

## Overview

This module provides `PostgresqlDurableQueues`, a PostgreSQL-backed implementation of the [`DurableQueues`](../foundation/README.md#durablequeues-messaging) interface from the foundation module.

For conceptual documentation on durable queues (why, when, how), see:
- [Foundation - DurableQueues](../foundation/README.md#durablequeues-messaging)
- [Foundation - Inbox Pattern](../foundation/README.md#inbox-pattern)
- [Foundation - Outbox Pattern](../foundation/README.md#outbox-pattern)

## Maven Dependency

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>postgresql-queue</artifactId>
    <version>${essentials.version}</version>
</dependency>
```

## Security

### ⚠️ Critical: SQL Injection Risk

The components allow customization of table/column/index/function names that are used with **String concatenation** → SQL injection risk.
While Essentials applies naming convention validation as an initial defense layer, **this is NOT exhaustive protection** against SQL injection.

The `sharedQueueTableName` parameter is used directly in SQL statements via string concatenation, exposing the component to **SQL injection attacks**.

> ⚠️ **WARNING:** It is your responsibility to sanitize the `sharedQueueTableName` value.  
> See the [Security](../README.md#security) section for more details.

**Mitigations:**
- `PostgresqlDurableQueues` calls `PostgresqlUtil#checkIsValidTableOrColumnName(String)` for basic validation
- This provides initial defense but does **NOT** guarantee complete SQL injection protection

**Developer Responsibility:**
- Only use `sharedQueueTableName` values from controlled, trusted sources
- Never derive table/column/index names from external/untrusted input
- Validate all configuration values during application startup

### What Validation Does NOT Protect Against

- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

## PostgreSQL-Specific Configuration

### Basic Setup

```java
var unitOfWorkFactory = new JdbiUnitOfWorkFactory(jdbi);
var durableQueues = PostgresqlDurableQueues.builder()
    .setUnitOfWorkFactory(unitOfWorkFactory)
    .setJsonSerializer(new Jackson3JSONSerializer(
        DurableQueuesSerialization.createDefaultObjectMapper()))
    .setSharedQueueTableName("message_queue")
    .build();

durableQueues.start();
```

### Spring Integration

```java
@Bean
public Jdbi jdbi(DataSource dataSource) {
    var jdbi = Jdbi.create(new TransactionAwareDataSourceProxy(dataSource));
    jdbi.installPlugin(new PostgresPlugin());
    return jdbi;
}

@Bean
public SpringTransactionAwareJdbiUnitOfWorkFactory unitOfWorkFactory(
        Jdbi jdbi, DataSourceTransactionManager transactionManager) {
    return new SpringTransactionAwareJdbiUnitOfWorkFactory(jdbi, transactionManager);
}

@Bean
public DurableQueues durableQueues(
        HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory) {
    return PostgresqlDurableQueues.builder()
        .setUnitOfWorkFactory(unitOfWorkFactory)
        .setSharedQueueTableName("durable_queues")
        .build();
}
```

### Builder Options

| Option | Default | Description |
|--------|---------|-------------|
| `unitOfWorkFactory` | Required | Transaction factory |
| `jsonSerializer` | Default Jackson | Message serialization |
| `sharedQueueTableName` | `durable_queues` | Database table name |
| `messageHandlingTimeout` | 30s | Timeout before an unacknowledged message is redelivered (a running handler's message too, unless the claim heartbeat is on) |
| `maxClaimRefreshDuration` | `null` (off) | Claim heartbeat, opt-in: a positive duration (e.g. 10 × `messageHandlingTimeout`) keeps a running handler's claim alive that long, so a handler slower than the timeout is not delivered a second time beside itself. When on, the heartbeat holds one pool connection of its own from `start()` to `stop()`: size the pool for running handlers + the change listener + the heartbeat. Spring: `essentials.durable-queues.max-claim-refresh-duration` |
| `changeNotification` | `TABLE_TRIGGER` | How other instances' consumers are woken. `AFTER_COMMIT` (opt-in) drops the queue-table trigger and sends one coalesced `NOTIFY` per queue after the enqueuing transaction commits; enable it only once every instance sharing the table is upgraded. Spring: `essentials.durable-queues.change-notification` |
| `useCentralizedMessageFetcher` | `true` | Polling mechanism |
| `centralizedMessageFetcherPollingInterval` | 20ms | Polling interval |

### Transactions

Queue operations run in their own transactions: queueing, fetching, retrying and dead-lettering are separate, so a
failing handler can never roll back its own retry count. (0.60 removed `TransactionalMode`; its `FullyTransactional`
mode broke exactly that.) A `queueMessage` called inside a caller's `UnitOfWork` joins it, so the enqueue commits or
rolls back with the caller's writes - which is what an Outbox relies on.

The one exception, since 0.60.1: a successfully handled message is acknowledged inside the handler's own transaction,
as its last statement. The handler's writes and the acknowledgement commit together or not at all, and a message
costs one connection checkout and one commit instead of two (measured on its own: about +10% drain throughput
through a 10-connection pool, without LISTEN/NOTIFY). If the acknowledgement fails, the handler's writes roll back and the message is retried; before, they
stayed committed and the message was delivered again after `messageHandlingTimeout`. A `DurableQueuesInterceptor`
on `AcknowledgeMessageAsHandled` therefore runs inside the handler's transaction. The acknowledgement stays separate,
as before, for a handler that requests redelivery, one that marks its unit of work rollback-only (its message is
still consumed), and a handler that owns its unit-of-work boundary (every `EventProcessor` handler, whatever its
`UnitOfWorkMode`, and an `Inbox` with a `UnitOfWorkBoundaryOwningMessageConsumer`, which between them cover every
`UnitOfWorkMode.NONE` handler). A handler that returns with the interrupt flag set while its consumer is stopping may
have given up part-way: its unit of work is marked rollback-only, discarding its writes, and the consumer hands the
message back for redelivery - a plain hand-back, not a handler failure, so it is never dead-lettered. That rollback
reaches only a handler run in the queue's own unit of work: a boundary-owning handler keeps whatever it committed
before returning and is still handed back, so it must be idempotent across a partial run. A crash before the commit
still redelivers, so handlers should stay idempotent.

### Connection pool size in services that only consume queues

HikariCP's `minimumIdle` defaults to `maximumPoolSize`, so a pool keeps every connection open even while its queues
are idle. A service that only consumes queues is idle most of the time, and across its instances those open
connections add up against PostgreSQL's `max_connections`. Essentials changes no HikariCP default. For such a service,
consider a lower `minimumIdle`, for example in Spring Boot:

```properties
spring.datasource.hikari.maximum-pool-size=10
spring.datasource.hikari.minimum-idle=2
```

HikariCP then closes connections above `minimumIdle` once they have been idle for `idleTimeout` (10 minutes by
default; it applies only when `minimumIdle` is below `maximumPoolSize`). The cost is a new connection, and its
handshake, when a burst arrives after an idle period. Keep `minimumIdle` at least 1 above the connections the
application holds permanently: the LISTEN connection of the `MultiTableChangeListener` the Spring Boot starter creates is
borrowed from the same pool and held for as long as the application runs. For connections held by handlers that wait on
other systems, see [`LLM-postgresql-queue.md`](../../LLM/LLM-postgresql-queue.md).

## Polling Mechanisms

PostgreSQL Queue supports two polling approaches:

### CentralizedMessageFetcher (Default - Recommended)

Single polling thread fetches from all queues, distributes to worker threads:

```java
var durableQueues = PostgresqlDurableQueues.builder()
    .setUnitOfWorkFactory(unitOfWorkFactory)
    .setUseCentralizedMessageFetcher(true)
    .setCentralizedMessageFetcherPollingInterval(Duration.ofMillis(20))
    .build();
```

**Benefits:** Reduced database load, batch fetching, built-in ordering coordination

**Saturated queues are refilled at once:** a poll claims at most a queue's free worker slots. When it fills all of
them, the queue is polled again as soon as half its workers are free, instead of at the next interval - so throughput
is bounded by the handler and the database, not by `parallelConsumers / pollingInterval`.

**The builder is wired like the Spring Boot starter:** it creates a `MultiTableChangeListener` (LISTEN/NOTIFY, one
held connection) when none is set, and idle queues back off up to 2 s, woken when a message is added on any node.
`setCreateMultiTableChangeListener(false)` keeps the pre-0.60.1 wiring: no listener, no backoff.

**Draining tables and stale statistics:** a queue table that drains to empty and is then analyzed tells the planner
it has no rows. The claim statements are written to stay fast regardless, except for the ordered claim's per-key
ordering check. If ordered queues regularly drain and refill, keep the table's statistics fresh, for example with
`ALTER TABLE durable_queues SET (autovacuum_analyze_scale_factor = 0, autovacuum_analyze_threshold = 1000)`.

### DefaultDurableQueueConsumer (Traditional)

Individual polling threads per consumer:

```java
var durableQueues = PostgresqlDurableQueues.builder()
    .setUnitOfWorkFactory(unitOfWorkFactory)
    .setUseCentralizedMessageFetcher(false)
    .build();
```

**Benefits:** Simpler architecture, independent consumer operation, fine-grained control, built-in ordering coordination

### Comparison

| Aspect | CentralizedMessageFetcher | DefaultDurableQueueConsumer |
|--------|---------------------------|----------------------------|
| **Database Load** | Low | Higher |
| **Scalability** | Excellent | Good |
| **Complexity** | Higher | Lower |
| **Fault Isolation** | Lower | Higher |

## Polling Optimization

### Why

Continuous polling at a fixed interval wastes database resources when queues are idle.  
Polling optimizers implement **adaptive backoff** — reducing poll frequency during quiet periods and resetting to aggressive polling when messages arrive.

> Optimization controls backoff per queue-name, such that queues with high activity will be polled more frequently, where as queues with low activity will be polled less frequently.

### How It Works

```
Queue Activity Over Time:
┌──────────────────────────────────────────────────────────────────────────────┐
│  Messages       ▓▓▓▓▓                       ▓▓                               │
│  Arriving       ▓▓▓▓▓▓▓                     ▓▓▓                              │
│                                                                              │
│  Poll           │││││││││                   │││││││││││                      │
│  Frequency      │││││││││                   │││││││││││   ← short intervals  │
│  (high)         │││││││││                   │││││││││││                      │
│                                                                              │
│  Poll                     │     │     │                 │     │     │     │  │
│  Frequency                │     │     │                 │     │     │     │  │
│  (backed off)             │     │     │                 │     │     │     │  │
│                           ↑ long intervals ↑                                 │
│                 ──────────────────────────────────────────────────── time    │
└──────────────────────────────────────────────────────────────────────────────┘
```

1. **Message found** → Reset to initial (fast) polling interval
2. **No message found** → Increase delay incrementally using backoff strategy
3. **Message added to queue** → Immediately reset to fast polling (notification via LISTEN/NOTIFY using `MultiTableChangeListener`)

### Optimizer Types

| Optimizer | Used With | Backoff Strategy |
|-----------|-----------|------------------|
| `SimpleQueuePollingOptimizer` | `DefaultDurableQueueConsumer` | Linear increment |
| `CentralizedQueuePollingOptimizer` | `CentralizedMessageFetcher` | Exponential with jitter |

### SimpleQueuePollingOptimizer (for DefaultDurableQueueConsumer)

Uses **linear backoff** — increases delay by a fixed increment each time no messages are found:

```java
var durableQueues = PostgresqlDurableQueues.builder()
    .setUnitOfWorkFactory(unitOfWorkFactory)
    .setUseCentralizedMessageFetcher(false)  // Use traditional consumers
    .setQueuePollingOptimizerFactory(consumeFromQueue ->
        new SimpleQueuePollingOptimizer(
            consumeFromQueue,
            100,    // delayIncrementMs - add 100ms each empty poll
            5000    // maxDelayMs - cap at 5 seconds
        ))
    .build();
```

**Parameters:**  

| Parameter | Description |
|-----------|-------------|
| `delayIncrementMs` | Added to delay after each empty poll (e.g., 100ms) |
| `maxDelayMs` | Maximum delay cap (e.g., 5000ms = 5 seconds) |

**Behavior:** `delay = min(maxDelayMs, currentDelay + delayIncrementMs)`

### CentralizedQueuePollingOptimizer (for CentralizedMessageFetcher)

Uses **exponential backoff with jitter** — multiplies delay and adds randomization to prevent thundering herd:

```java
var durableQueues = PostgresqlDurableQueues.builder()
    .setUnitOfWorkFactory(unitOfWorkFactory)
    .setUseCentralizedMessageFetcher(true)  // Default
    .setCentralizedQueuePollingOptimizerFactory(queueName ->
        new CentralizedQueuePollingOptimizer(
            queueName,
            100,    // initialDelayMs - start at 100ms
            30000,  // maxDelayMs - cap at 30 seconds
            2.0,    // backoffFactor - double each time
            0.1     // jitterFraction - ±10% randomization
        ))
    .build();
```

**Parameters:**
| Parameter | Description |
|-----------|-------------|
| `initialDelayMs` | Starting delay after finding messages (e.g., 100ms) |
| `maxDelayMs` | Maximum delay cap (e.g., 30000ms = 30 seconds) |
| `backoffFactor` | Multiplier for exponential growth (e.g., 2.0 = double) |
| `jitterFraction` | Random variance to prevent synchronized polling (e.g., 0.1 = ±10%) |

**Behavior:** `delay = min(maxDelayMs, currentDelay × backoffFactor) ± jitter`

### Immediate Wake-up via LISTEN/NOTIFY

For instant response when messages arrive (instead of waiting for next poll cycle), configure a `MultiTableChangeListener`:

```java
var multiTableChangeListener = MultiTableChangeListener.builder()
    .setJdbi(jdbi)
    .setJsonSerializer(jsonSerializer)
    .setEventBus(eventBus)
    .setPollingInterval(Duration.ofMillis(100))
    .build();

var durableQueues = PostgresqlDurableQueues.builder()
    .setUnitOfWorkFactory(unitOfWorkFactory)
    .setMultiTableChangeListener(multiTableChangeListener)
    // ... optimizer config
    .build();
```

When a message is added to a queue, PostgreSQL NOTIFY triggers `messageAdded()` on the optimizer, immediately resetting the delay to zero.

## Table Schema

The table is created automatically:

```sql
CREATE TABLE IF NOT EXISTS durable_queues (
    id                      TEXT PRIMARY KEY,
    queue_name              TEXT NOT NULL,
    message_payload         JSONB NOT NULL,
    message_payload_type    TEXT NOT NULL,
    added_ts                TIMESTAMPTZ NOT NULL,
    next_delivery_ts        TIMESTAMPTZ NOT NULL,
    delivery_ts             TIMESTAMPTZ,
    total_attempts          INT DEFAULT 0,
    redelivery_attempts     INT DEFAULT 0,
    last_error              TEXT,
    is_being_delivered      BOOLEAN DEFAULT FALSE,
    is_dead_letter_message  BOOLEAN DEFAULT FALSE,
    meta_data               JSONB,
    delivery_mode           TEXT,
    key                     TEXT,
    key_order               BIGINT
);
```

## Usage

See [Foundation - DurableQueues](../foundation/README.md#durablequeues-messaging) for complete usage patterns including:
- Queueing messages
- Consumer registration
- Pattern matching handlers
- Redelivery policies
- Dead letter handling
- Ordered Message Delivery

## Comparison with MongoDB Implementation

| Aspect | PostgreSQL | MongoDB |
|--------|-----------|---------|
| **Module** | `postgresql-queue` | [`springdata-mongo-queue`](../springdata-mongo-queue/README.md) |
| **Storage** | SQL table with JSONB | MongoDB collection |
| **Transactions** | JDBI/JDBC | Spring Data MongoDB |
| **Notifications** | LISTEN/NOTIFY | Change Streams |
| **Locking** | `FOR UPDATE SKIP LOCKED` | `findAndModify()` |
