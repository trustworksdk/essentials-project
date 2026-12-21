# MongoDB Queue - LLM Reference

> **Foundation**: [LLM-foundation.md](./LLM-foundation.md#durablequeues-messaging) | **Developer docs**: [README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/springdata-mongo-queue/README.md)

## TOC
- [Quick Facts](#quick-facts)
- [Configuration](#configuration)
- [Transactions](#transactions)
- [Document Schema](#document-schema)
- [Polling Optimization](#polling-optimization)
- [Common Pitfalls](#common-pitfalls)
- [Monitoring](#monitoring)
- [Integration](#integration)
- [PostgreSQL vs MongoDB](#postgresql-vs-mongodb)
- ⚠️ [Security](#security)

## Quick Facts
- **Package**: `dk.trustworks.essentials.components.queue.springdata.mongodb`
- **Implementation**: `MongoDurableQueues`
- **Storage**: MongoDB collection with BSON
- **Locking**: `findAndModify()` atomicity
- **Notifications**: Change Streams (MongoDB 4.0+ replica set required)
- **Dependencies**: Spring Data MongoDB (`provided`), foundation module
- **Status**: WORK-IN-PROGRESS

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>springdata-mongo-queue</artifactId>
</dependency>
```

**Dependencies from other modules**:
- `DurableQueues`, `QueueName`, `ConsumeFromQueue`, `RedeliveryPolicy` from [foundation](./LLM-foundation.md)
- `SpringMongoTransactionAwareUnitOfWorkFactory` from [foundation](./LLM-foundation.md)

## Configuration

### Construction
```java
// Base package: dk.trustworks.essentials.components.queue.springdata.mongodb

// All defaults
new MongoDurableQueues(mongoTemplate, Duration.ofSeconds(10))   // messageHandlingTimeout

// Anything else: the builder
MongoDurableQueues.builder()
                  .setMongoTemplate(mongoTemplate)
                  .setMessageHandlingTimeout(Duration.ofSeconds(10))
                  .setSharedQueueCollectionName("durable_queues")         // optional
                  .setQueuePollingOptimizerFactory(queuePollingOptimizerFactory) // optional
                  .setUnitOfWorkFactory(unitOfWorkFactory)                // optional - see Transactions
                  .build();
```

| Builder setter | Type | Purpose |
|-------|------|---------|
| `setMongoTemplate` | `MongoTemplate` | Spring Data MongoDB template. Required |
| `setMessageHandlingTimeout` | `Duration` | Stuck message timeout: a claim whose `deliveryTimestamp` is older is taken back. Defaults to `DEFAULT_MESSAGE_HANDLING_TIMEOUT` (30s). A live handler's claim is taken back too, unless the claim heartbeat is on; with it on, a live instance refreshes its running handlers' claims (every timeout/3, one bulk write, only for handlers in flight that long), so only a dead instance's or a capped handler's claim ages out |
| `setMaxClaimRefreshDuration` | `Duration` | Claim heartbeat, **opt-in** (default `null` = off): a positive duration (e.g. 10 × `messageHandlingTimeout`) is how long it keeps a running handler's claim alive; past it a WARN is logged and the message can be redelivered beside the handler. `null`/`Duration.ZERO` = no heartbeat. `messageHandlingTimeout()` returns max(timeout, this). Same option and default as `PostgresqlDurableQueues` (no dedicated connection needed on MongoDB). Spring: `essentials.durable-queues.max-claim-refresh-duration` |
| `setConsumerStopTimeout` | `Duration` | How long a stopping consumer waits for its running handlers to finish before interrupting them (WARN logged). Default `DEFAULT_CONSUMER_STOP_TIMEOUT` (10s); `Duration.ZERO` interrupts at once. A setter on `MongoDurableQueues`; no Spring property and no shutdown-budget cap, unlike `PostgresqlDurableQueues` |
| `setSharedQueueCollectionName` | `String` | Collection name (⚠️ [injection risk](#security)) |
| `setQueuePollingOptimizerFactory` | `Function<ConsumeFromQueue, QueuePollingOptimizer>` | Custom optimizer |
| `setUnitOfWorkFactory` | `SpringMongoTransactionAwareUnitOfWorkFactory` | Optional; a `queueMessage` inside a caller's `UnitOfWork` joins it (Outbox). The handler is **not** run in a `UnitOfWork` - see [Transactions](#transactions) |

Timing margin of the heartbeat: a claim is due once it has gone timeout/3 without a write, and the heartbeat runs every timeout/3, so the worst-case gap between two writes of a claim is about 2/3 of the timeout plus the refresh duration. The last third must absorb a slow or failed refresh (WARN once per run of failures), scheduling delay and clock skew between instances (the writer stamps the delivery timestamp from its clock, the resetting instance compares with its own) - keep clocks synchronised well within timeout/3.

### Basic Setup
```java
// Base package: dk.trustworks.essentials.components.queue.springdata.mongodb
import dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues;
import dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues;

@Bean
public DurableQueues durableQueues(MongoTemplate mongoTemplate) {
    var queues = new MongoDurableQueues(mongoTemplate, 
                                        Duration.ofSeconds(10) // Message handling timeout
                                        );
    queues.start();  // ⚠️ Required - enables Change Streams (or register dk.trustworks.essentials.components.foundation.lifecycle.DefaultLifecycleManager as bean)
    return queues;
}
```

### Spring Integration
```java
// Base packages:
// - dk.trustworks.essentials.types.springdata.mongo.converters (SingleValueTypeConverter)
// - dk.trustworks.essentials.components.foundation.types.* (QueueEntryId, QueueName)

@Bean
public MongoTemplate mongoTemplate(MongoDatabaseFactory factory, MongoConverter converter) {
    MongoTemplate template = new MongoTemplate(factory, converter);
    template.setWriteConcern(WriteConcern.ACKNOWLEDGED);
    template.setWriteResultChecking(WriteResultChecking.EXCEPTION);
    return template;
}

@Bean
public MongoCustomConversions mongoCustomConversions() {
    return new MongoCustomConversions(List.of(
        new SingleValueTypeConverter(QueueEntryId.class, QueueName.class)
    ));
}

@Bean
public DurableQueues durableQueues(MongoTemplate mongoTemplate) {
    var queues = new MongoDurableQueues(mongoTemplate, Duration.ofSeconds(10));
    queues.start(); // - enables Change Streams (or register dk.trustworks.essentials.components.foundation.lifecycle.DefaultLifecycleManager as bean)
    return queues;
}
```

## Transactions

Every queue operation runs in its own transaction: queueing, fetching, acknowledging, retrying and dead-lettering are
separate single-document operations, so a handler failure can never roll back the retry count. (0.60 removed
`TransactionalMode`; its `FullyTransactional` mode broke exactly that.)

With a `SpringMongoTransactionAwareUnitOfWorkFactory` (`setUnitOfWorkFactory`, requires a replica set) a
`queueMessage` called inside a caller's `UnitOfWork` joins it - the enqueue commits or rolls back with the caller's
writes, which is what an Outbox relies on. A plain Spring `@Transactional`/`TransactionTemplate` on the
`MongoTransactionManager` is joined too.

The factory does **not** put the message handler in a `UnitOfWork`: unlike `postgresql-queue`, the MongoDB queue has
no interceptor that wraps handling in one, so a handler's MongoDB writes commit one by one, apart from the message's
acknowledgement. A handler that needs its writes to be atomic opens a transaction itself
(`unitOfWorkFactory.usingUnitOfWork(...)` or a `TransactionTemplate`); a failure then rolls those writes back and the
message is retried as a failed attempt. Either way the acknowledgement is its own transaction, so a rollback inside
the handler never un-acknowledges a message that was already acknowledged.

An enqueue **outside** any `UnitOfWork` or Spring transaction commits on its own and is not undone by a later
rollback of the caller's work - e.g. `Outbox.sendMessage` called before the business transaction starts. The first
enqueue from a call site logs a WARN with its stack trace, for up to 4 call sites per innermost application frame and up to 32 such
frames per `DurableQueues`; past that budget enqueues are not logged, so a silent enqueue is not proof of a transaction. A call site is the
first three stack frames outside Essentials, the JDK, Reactor, Kotlin and Spring, so two callers of one application wrapper (a gateway
around `Outbox.sendMessage`) are two call sites, but they share that wrapper's budget of 4. Opt in to failing instead with
`setRequireActiveUnitOfWorkForEnqueue(true)` on the builder, or in Spring Boot
`essentials.durable-queues.require-active-unit-of-work-for-enqueue=true`: such an enqueue then throws
`NoActiveUnitOfWorkException` and queues nothing. A plain Spring `@Transactional`/`TransactionTemplate` counts as
active. `Inbox.addMessageReceived` opens a `UnitOfWork` itself and is unaffected; `DurableLocalCommandBus.sendAndDontWait`
outside a transaction is not. Dead-letter enqueues are never checked.

## Document Schema

```javascript
{
  _id: QueueEntryId,
  queueName: QueueName,
  isBeingDelivered: Boolean,
  messagePayload: BinData,              // Serialized byte[]
  messagePayloadType: String,           // Java class name
  addedTimestamp: ISODate,
  nextDeliveryTimestamp: ISODate,       // Supports delayed delivery
  deliveryTimestamp: ISODate,
  totalDeliveryAttempts: NumberInt,
  redeliveryAttempts: NumberInt,
  lastDeliveryError: String,
  isDeadLetterMessage: Boolean,
  metaData: Object,

  // OrderedMessage only:
  deliveryMode: String,                 // "NORMAL" | "IN_ORDER"
  key: String,                          // Ordering key
  keyOrder: NumberLong                  // Sequence
}
```

### Indexes
Auto-created on `start()`:
```javascript
{ queueName: 1, nextDeliveryTimestamp: 1, isDeadLetterMessage: 1,
  isBeingDelivered: 1, key: 1, keyOrder: 1 }  // Primary delivery
{ queueName: 1, key: 1, keyOrder: 1 }          // Ordered messages
{ queueName: 1, deliveryTimestamp: 1, isBeingDelivered: 1 }  // Stuck detection
{ _id: 1, isBeingDelivered: 1 }                // Message lookup
{ _id: 1, isDeadLetterMessage: 1 }             // DLQ resurrection
```

## Polling Optimization

### SimpleQueuePollingOptimizer
Linear backoff - only option for MongoDB.

**Algorithm**: `delay += increment` on empty poll, reset on message/notification. Since 0.60.1 it also polls when a
retry, delayed enqueue or delayed resurrection made by this node comes due, instead of sleeping past it.

```java
// Base package: dk.trustworks.essentials.components.foundation.messaging.queue
import dk.trustworks.essentials.components.foundation.messaging.queue.SimpleQueuePollingOptimizer;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;

MongoDurableQueues.builder()
                  .setMongoTemplate(mongoTemplate)
                  .setSharedQueueCollectionName("durable_queues")
                  .setMessageHandlingTimeout(Duration.ofSeconds(10))
                  .setQueuePollingOptimizerFactory(consumeFromQueue -> new SimpleQueuePollingOptimizer(
                      consumeFromQueue,
                      100,    // delayIncrementMs
                      5000))  // maxDelayMs
                  .build();
```

| Param | Description |
|-------|-------------|
| `delayIncrementMs` | Added per empty poll (100ms) |
| `maxDelayMs` | Cap (5000ms) |

**Defaults** (if no factory):
- `delayIncrementMs` = 50% of the consumer's polling interval
- `maxDelayMs` = 20× the consumer's polling interval

Before 0.60.1 the builder ignored `setQueuePollingOptimizerFactory`, so these defaults always applied.

### Change Streams
Automatically enabled on `start()` - triggers immediate polling on message arrival.

```java
durableQueues.start();  // Creates MessageListenerContainer
// Watches: insert, update, replace operations
// Calls: pollingOptimizer.messageAdded() → delay resets to 0
```

**Requirements**:
- MongoDB 4.0+ with replica set
- AWS DocumentDB: See [Change Streams docs](https://docs.aws.amazon.com/documentdb/latest/developerguide/change_streams.html)

## Common Pitfalls

**1. Standalone MongoDB (no replica set)**
```java
// ❌ "mongodb://localhost:27017/myapp"  // No transactions/Change Streams
// ✅ "mongodb://localhost:27017,localhost:27018/myapp?replicaSet=rs0"
```

**2. Expecting the handler's writes and the acknowledgement to commit together**
```java
// ❌ Relying on a rollback in the handler to un-acknowledge the message - acknowledgement is its own transaction
// ✅ Make the handler idempotent; a retried delivery repeats it
```

**3. Forgetting start()**
```java
// ❌ var queues = MongoDurableQueues.builder()...build();  // Change Streams inactive
// ✅ var queues = MongoDurableQueues.builder()...build(); queues.start();
```

**4. Missing type converters**
```java
// ❌ new MongoCustomConversions(List.of())
// ✅ new MongoCustomConversions(List.of(
//       new SingleValueTypeConverter(QueueEntryId.class, QueueName.class)))
```

**5. A stalled connection holds the consumer's poll**
Queue operations set no timeout of their own, and the MongoDB driver's `socketTimeoutMS` defaults to 0 (wait forever),
so a fetch on a half-open connection blocks the polling thread indefinitely. Set `socketTimeoutMS` in the connection
string, well above the longest operation the application runs.

## Monitoring

### DurableQueues API
Standard monitoring via `DurableQueues` interface:

```java
// Base package: dk.trustworks.essentials.components.foundation.messaging.queue
import dk.trustworks.essentials.components.foundation.messaging.queue.*;

// Queue depth and dead letter counts
QueuedMessageCounts counts = durableQueues.getQueuedMessageCountsFor(queueName);
long queuedMessages = counts.getTotalQueuedMessages();
long deadLetterMessages = counts.getDeadLetterMessages();

// Dead letter messages (paginated)
List<QueuedMessage> dlq = durableQueues.getDeadLetterMessages(
    queueName, QueueingSortOrder.ASC, 0, 100);

// All queue names
Set<QueueName> queueNames = durableQueues.getQueueNames();
```

### Interceptors (Micrometer)
Add metrics/tracing via interceptors:

```java
// Base packages:
// - dk.trustworks.essentials.components.foundation.messaging.queue.micrometer
// - dk.trustworks.essentials.components.foundation.interceptor.micrometer

import dk.trustworks.essentials.components.foundation.messaging.queue.micrometer.*;
import dk.trustworks.essentials.components.foundation.interceptor.micrometer.*;

var durableQueues = new MongoDurableQueues(mongoTemplate, 
                                           Duration.ofSeconds(10) // Message handling timeout
                                           );
durableQueues.addInterceptors(new DurableQueuesMicrometerInterceptor(meterRegistry, "MyService"), 
                              new DurableQueuesMicrometerTracingInterceptor(tracer, propagator, registry),
                              new RecordExecutionTimeDurableQueueInterceptor(meterRegistry, "MyService"));
```

**Interceptor Classes**:

| Class | Package | Purpose |
|-------|---------|---------|
| `DurableQueuesMicrometerInterceptor` | `.messaging.queue.micrometer` | Queue size gauges, counters (processed, handled, retries, DLQ) |
| `DurableQueuesMicrometerTracingInterceptor` | `.messaging.queue.micrometer` | Distributed tracing via Micrometer Observation |
| `RecordExecutionTimeDurableQueueInterceptor` | `.interceptor.micrometer` | Operation execution time |

Base package: `dk.trustworks.essentials.components.foundation`

### Logging
Configure loggers for queue operations:

| Logger Name | Purpose |
|-------------|---------|
| `dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues` | MongoDB queue implementation |
| `dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer` | Consumer operations |
| `dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures` | Message handling failures |
| `dk.trustworks.essentials.components.foundation.messaging.queue.SimpleQueuePollingOptimizer` | Linear backoff optimizer |

```yaml
# Logback/Spring Boot
logging.level:
  dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues: DEBUG
  dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer: DEBUG
  dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures: WARN
```

```xml
<!-- Logback.xml -->
<logger name="dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues" level="DEBUG"/>
<logger name="dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer" level="DEBUG"/>
<logger name="dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueueConsumer.MessageHandlingFailures" level="WARN"/>
```

### MongoDB Queries (Advanced)
Direct MongoDB queries for custom metrics:

```java
// Dead letter count
long deadLetterCount = mongoTemplate.count(
    Query.query(Criteria.where("queueName").is(queueName)
                        .and("isDeadLetterMessage").is(true)),
    "durable_queues");

// Stuck messages
long stuckCount = mongoTemplate.count(
    Query.query(Criteria.where("queueName").is(queueName)
                        .and("isBeingDelivered").is(true)
                        .and("deliveryTimestamp")
                        .lt(Instant.now().minus(Duration.ofMinutes(5)))),
    "durable_queues");
```

### Change Streams Health
Monitor Change Streams for errors:

```java
@Bean
public ApplicationListener<MessageListenerContainerErrorEvent> errorListener() {
    return event -> {
        log.error("Change Stream error: {}", event.getCause().getMessage());
    };
}
```

## Integration

### Spring Boot Starter
```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-mongodb</artifactId>
</dependency>
```

See [LLM-spring-boot-starter-modules.md](./LLM-spring-boot-starter-modules.md#mongodb-starter).

### Related Modules
- **[foundation](./LLM-foundation.md#durablequeues-messaging)** - `DurableQueues` interface
- **[postgresql-queue](./LLM-postgresql-queue.md)** - PostgreSQL implementation
- **[types-springdata-mongo](./LLM-types-springdata-mongo.md)** - MongoDB type converters
- **[reactive](./LLM-reactive.md)** - Event/command bus integration

## PostgreSQL vs MongoDB

| Aspect | PostgreSQL | MongoDB |
|--------|-----------|---------|
| **Storage** | SQL table + JSONB | Collection + BSON |
| **Transactions** | JDBI/JDBC | Spring Data MongoDB |
| **Notifications** | LISTEN/NOTIFY | Change Streams |
| **Locking** | `FOR UPDATE SKIP LOCKED` | `findAndModify()` |
| **Polling** | Centralized + Linear/Exponential | Linear only |
| **Config** | Builder pattern | Constructor |

## Security

### ⚠️ NoSQL Injection Risk

`sharedQueueCollectionName` used directly in MongoDB operations.

See [README Security](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/springdata-mongo-queue/README.md#security) for full details.

**Quick rules**:
```java
// ❌ DANGEROUS
String collectionName = userInput + "_queue";
MongoDurableQueues.builder().setMongoTemplate(mongoTemplate).setSharedQueueCollectionName(collectionName).build();

// ✅ SAFE - hardcoded value
MongoDurableQueues.builder().setMongoTemplate(mongoTemplate).setSharedQueueCollectionName("durable_queues").build();

// ⚠️ Validate if from config
MongoUtil.checkIsValidCollectionName(collectionName);  // Basic validation (not exhaustive)
```

**Mitigations**:
- `MongoUtil.checkIsValidCollectionName()` provides initial defense (NOT exhaustive)
- Only use collection names from controlled, trusted sources
- Never derive from external/untrusted input

### What Validation Does NOT Protect Against

- NoSQL injection via **values** (use Spring Data MongoDB's type-safe query methods)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- Query operator injection (e.g., `$where`, `$regex`, `$ne`)

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

## Test Utilities

```java
// Base package: dk.trustworks.essentials.components.queue.springdata.mongodb
import dk.trustworks.essentials.components.queue.springdata.mongodb.MongoDurableQueues;
import org.testcontainers.mongodb.MongoDBContainer;

@Container
static MongoDBContainer mongo = new MongoDBContainer("mongo:6.0").withReplicaSet();

@Bean
public DurableQueues testDurableQueues(MongoTemplate mongoTemplate) {
    var queues = MongoDurableQueues.builder()
                                   .setMongoTemplate(mongoTemplate)
                                   .setMessageHandlingTimeout(Duration.ofSeconds(10))
                                   .setSharedQueueCollectionName("test_queue")
                                   .build();
    queues.start();
    return queues;
}
```

## Performance Tuning

See [README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/springdata-mongo-queue/README.md) for:
- Connection pool configuration
- Parallel consumer tuning
- Polling optimization strategies
