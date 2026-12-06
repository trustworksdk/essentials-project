# Essentials Components - Spring Boot Starter: PostgreSQL

> **NOTE:** **The library is WORK-IN-PROGRESS**

Spring Boot auto-configuration for all PostgreSQL-focused Essentials components.

**LLM Context:** [LLM-spring-boot-starter-modules.md](../../LLM/LLM-spring-boot-starter-modules.md)

## Table of Contents

- [Maven Dependency](#maven-dependency)
- ⚠️ [Security](#security)
- [Auto-Configured Beans](#auto-configured-beans)
- [Configuration Properties](#configuration-properties)
  - [FencedLock Configuration](#fencedlock-configuration)
  - [DurableQueues Configuration](#durablequeues-configuration)
  - [MultiTableChangeListener Configuration](#multitablechangelistener-configuration)
  - [EventBus Configuration](#eventbus-configuration)
  - [Scheduler Configuration](#scheduler-configuration)
  - [Metrics Configuration](#metrics-configuration)
  - [Lifecycle Configuration](#lifecycle-configuration)
  - [Database Schema Configuration](#database-schema-configuration)
- [DurableLocalCommandBus Customization](#durablelocalcommandbus-customization)
- [JdbiConfigurationCallback](#jdbiconfigurationcallback)
- [Typical Dependencies](#typical-dependencies)

## Maven Dependency

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-postgresql</artifactId>
    <version>${essentials.version}</version>
</dependency>
```

## Security

### ⚠️ Critical: SQL Injection Risk

Components allow customization of table/column/index/function names that are used with **String concatenation** → SQL injection risk.
While Essentials applies naming convention validation as an initial defense layer, **this is NOT exhaustive protection** against SQL injection.

⚠️ **Table Name Security:** All table name properties are validated using `PostgresqlUtil.checkIsValidTableOrColumnName()` as a first-line defense, but this does NOT provide exhaustive protection.

> **Developer Responsibility:**
> - Only derive table/column/index names from controlled, trusted sources
> - NEVER allow external/untrusted input to provide table names
> - Implement additional sanitization for all configuration values
>
> Failure to sanitize values could compromise database security and integrity.

### Module-Specific Security Guidance

See individual module documentation for detailed security considerations:
- [foundation](../foundation/README.md#security)
- [foundation-types](../foundation-types/README.md#security)
- [postgresql-event-store](../postgresql-event-store/README.md#security)
- [postgresql-distributed-fenced-lock](../postgresql-distributed-fenced-lock/README.md#security)
- [postgresql-queue](../postgresql-queue/README.md#security)
- [eventsourced-aggregates](../eventsourced-aggregates/README.md#security)
- [kotlin-eventsourcing](../kotlin-eventsourcing/README.md#security)

### What Validation Does NOT Protect Against

- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

---

## Auto-Configured Beans

All beans use `@ConditionalOnMissingBean` for easy overriding.

### Database & Transactions

| Bean | Description |
|------|-------------|
| `Jdbi` | JDBI instance with PostgreSQL plugin and `TransactionAwareDataSourceProxy` |
| `SpringTransactionAwareJdbiUnitOfWorkFactory` | Joins `UnitOfWork`s with Spring-managed transactions. See [UnitOfWork documentation](../foundation/README.md#unitofwork-transactions) |

> **Why `TransactionAwareDataSourceProxy`?**  
> JDBI normally manages its own connections independently from Spring. By wrapping the spring provided `DataSource` with `TransactionAwareDataSourceProxy`, JDBI operations automatically participate in Spring-managed transactions (e.g., `@Transactional` methods). This ensures that JDBI and Spring share the same database connection and transaction context, enabling consistent transactional behavior across your application.

> **Note:** The `UnitOfWorkFactory` bean is only auto-registered if `SpringTransactionAwareEventStoreUnitOfWorkFactory` is NOT on the classpath.  
> If you're using `spring-boot-starter-postgresql-event-store`, it provides its own specialized `UnitOfWorkFactory`.

### Distributed Locking

| Bean | Description |
|------|-------------|
| `PostgresqlFencedLockManager` | Distributed fenced locks via PostgreSQL. See [FencedLock documentation](../foundation/README.md#fencedlock-distributed-locking) |

### Messaging & Queues

| Bean | Description |
|------|-------------|
| `QueueStatisticsRegistry` | Per-JVM queue delivery statistics, fed by `StatisticsCollectingDurableQueueMessageObserver` |
| `PostgresqlDurableQueues` | Durable message queuing via PostgreSQL. See [DurableQueues documentation](../foundation/README.md#durablequeues-messaging) |
| `Inboxes` | Store-and-forward for incoming messages. See [Inbox Pattern](../foundation/README.md#inbox-pattern) |
| `Outboxes` | Store-and-forward for outgoing messages. See [Outbox Pattern](../foundation/README.md#outbox-pattern) |
| `DurableLocalCommandBus` | Command bus with durable message delivery. See [DurableLocalCommandBus](../foundation/README.md#durablelocalcommandbus) |
| `MultiTableChangeListener` | PostgreSQL NOTIFY/LISTEN for optimized queue polling |

### Reactive & Event Processing

| Bean | Description |
|------|-------------|
| `LocalEventBus` | Named "default", supports async event handling. See [LocalEventBus](../../reactive/README.md#localeventbus) |
| `ReactiveHandlersBeanPostProcessor` | Auto-registers `EventHandler` and `CommandHandler` beans with their respective buses. See [Spring Integration](../../reactive/README.md#spring-integration) |

> **Note:** The `LocalEventBus` bean is only auto-registered if `EventStoreEventBus` is NOT on the classpath.  
> If you're using `spring-boot-starter-postgresql-event-store`, it provides its own `EventStoreEventBus`.

### Serialization

| Bean | Condition | Description |
|------|-----------|-------------|
| `EssentialTypesJacksonModule` | Always | Jackson support for Essentials semantic types |
| `EssentialsImmutableJacksonModule` | Objenesis on classpath + `essentials.immutable-jackson-module-enabled=true` set explicitly (puts it on Spring Boot's web `JsonMapper`; the persistence `JSONSerializer` has it by default) | Jackson support for immutable objects without default constructor |
| `JSONSerializer` (`Jackson3JSONSerializer`) | `JSONEventSerializer` NOT on classpath | `EssentialsObjectMappers.createJSONSerializer()` — the canonical persistence mapper. Define your own `JSONSerializer` bean to add modules; the starter does not pick up `JacksonModule` beans for persistence |

> **Note:** The `JSONSerializer` bean is only auto-registered if `JSONEventSerializer` is NOT on the classpath.  
> If you're using `spring-boot-starter-postgresql-event-store`, it provides its own serializer.

### Scheduler & TTL

| Bean | Condition | Description |
|------|-----------|-------------|
| `EssentialsScheduler` | `essentials.scheduler.enabled=true` (default) | Distributed task scheduler. See [EssentialsScheduler](../foundation/README.md#essentialsscheduler) |
| `PostgresqlTTLManager` | `EssentialsScheduler` available | Time-to-live management for database records. See [TTLManager](../foundation/README.md#ttlmanager) |
| `TTLJobBeanPostProcessor` | `PostgresqlTTLManager` available | Auto-registers `@TTLJob` annotated beans |

### Observability

| Bean | Condition | Description |
|------|-----------|-------------|
| `DurableQueuesMicrometerTracingInterceptor` | Micrometer `Tracer`, `Propagator` and `ObservationRegistry` beans present and `essentials.durable-queues.tracing-enabled=true` (default). Before 0.61.0: only with `management.tracing.enabled=true` | Distributed tracing |
| `DurableQueuesMicrometerInterceptor` | A `MeterRegistry` is present and `essentials.durable-queues.queue-metrics-enabled=true` (default). Before 0.61.0: only with `management.tracing.enabled=true` | Micrometer metrics |
| `RecordExecutionTimeMessageHandlerInterceptor` | Always | Performance logging |
| `RecordExecutionTimeCommandBusInterceptor` | Always | Performance logging |
| `RecordExecutionTimeDurableQueueInterceptor` | Always | Performance logging |

### Admin APIs

Service-layer APIs designed to support Admin REST endpoints or Admin UI integrations:

| Bean | Description |
|------|-------------|
| `DBFencedLockApi` | Fenced lock management (list locks, release locks, etc.) |
| `DurableQueuesApi` | Queue management (inspect queues, retry/delete messages, etc.) |
| `PostgresqlQueryStatisticsApi` | PostgreSQL query statistics and diagnostics, ranked by total, mean or max time, calls or blocks read |
| `PostgresqlTableStatisticsApi` | Size, activity and cache statistics for every table reported by a `PostgresqlStatisticsTableProvider` bean |
| `SchedulerApi` | Scheduler management (list jobs and their runs, run a job on demand) |

### Lifecycle

| Bean | Description |
|------|-------------|
| `DefaultLifecycleManager` | Manages `Lifecycle.start()`/`stop()` for components |

---

## Configuration Properties

### FencedLock Configuration

```properties
essentials.fenced-lock-manager.fenced-locks-table-name=fenced_locks
essentials.fenced-lock-manager.lock-time-out=15s
essentials.fenced-lock-manager.lock-confirmation-interval=4s
essentials.fenced-lock-manager.release-acquired-locks-in-case-of-i-o-exceptions-during-lock-confirmation=false
```

| Property | Default | Description |
|----------|---------|-------------|
| `fenced-locks-table-name` | `fenced_locks` | PostgreSQL table for locks. **See [Security](#security)** |
| `lock-time-out` | `15s` | Duration before unconfirmed lock expires |
| `lock-confirmation-interval` | `4s` | Heartbeat interval (must be < timeout) |
| `release-acquired-locks-in-case-of-i-o-exceptions-during-lock-confirmation` | `false` | Release locks locally on IO exceptions during confirmation |

### DurableQueues Configuration

```properties
essentials.durable-queues.shared-queue-table-name=durable_queues
essentials.durable-queues.message-handling-timeout=30s
essentials.durable-queues.use-centralized-message-fetcher=true
essentials.durable-queues.centralized-message-fetcher-polling-interval=20ms
essentials.durable-queues.centralized-polling-delay-back-off-factor=1.5
essentials.durable-queues.polling-delay-interval-increment-factor=0.5
essentials.durable-queues.max-polling-interval=2s
essentials.durable-queues.ordered-claim-skip-recheck-interval=1s
essentials.durable-queues.verbose-tracing=false
essentials.durable-queues.tracing-enabled=true
essentials.durable-queues.queue-metrics-enabled=true
```

| Property | Default | Description                                                                 |
|----------|---------|-----------------------------------------------------------------------------|
| `shared-queue-table-name` | `durable_queues` | PostgreSQL table for messages. **See [Security](#security)** |
| `message-handling-timeout` | `30s` | Timeout before an unacknowledged message is redelivered                     |
| `max-claim-refresh-duration` | unset | Claim heartbeat, opt-in: how long a running handler's claim is kept alive, so a handler slower than `message-handling-timeout` is not delivered a second time beside itself. Unset or `0` = off; e.g. `5m` (10 × the default timeout) to enable. When set, the heartbeat holds one pool connection of its own: size the pool for running handlers + the change listener + the heartbeat. |
| `change-notification` | `table-trigger` | How other instances' consumers are woken. `after-commit` (opt-in): no queue-table trigger; one coalesced `NOTIFY` per queue after the enqueuing transaction commits. Enable only once every instance sharing the table is upgraded - see [LLM-postgresql-queue.md § After-commit notification](../../LLM/LLM-postgresql-queue.md#after-commit-notification) |
| `use-centralized-message-fetcher` | `true` | Use optimized centralized message fetching                                  |
| `centralized-message-fetcher-polling-interval` | `20ms` | Base polling interval for centralized fetcher                               |
| `centralized-polling-delay-back-off-factor` | `1.5` | Backoff factor when no messages found                                       |
| `polling-delay-interval-increment-factor` | `0.5` | Legacy backoff factor (when not using centralized fetcher)                  |
| `max-polling-interval` | `2s` | Maximum polling delay                                                       |
| `ordered-claim-skip-recheck-interval` | `1s` | How often a queue that holds no ordered message checks the table for one again. Until then its polls leave out the ordered claim, saving one database round trip per poll. An ordered message queued, retried or resurrected by this node ends the skip at once; one queued or resurrected by another node (or by plain SQL) can wait up to this interval longer before delivery. `0` turns the skip off |
| `verbose-tracing` | `false` | Include all operations in traces (not just top-level)                       |
| `tracing-enabled` | `true` | Register `DurableQueuesMicrometerTracingInterceptor` when Micrometer tracing beans are present |
| `queue-metrics-enabled` | `true` | Register `DurableQueuesMicrometerInterceptor` when a `MeterRegistry` is present (not the execution-time switch `essentials.metrics.durable-queues.enabled`) |

**Removed in 0.60.0:** `transactional-mode`, `use-ordered-unordered-query`, `enable-queue-statistics`, `shared-queue-statistics-table-name`, `enable-queue-statistics-ttl`, `queue-statistics-ttl-duration`. Every queue operation runs in its own transaction (what `single-operation-transaction` did); there is no mode to choose. Since 0.60.1 the starter logs an ERROR at startup for each removed `essentials.*` property still set, and the configuration metadata marks them as errors for the IDE. See [MIGRATION-0.60](../../docs/releases/MIGRATION-0.60.md) (`TransactionalMode` is retired, `useOrderedUnorderedQuery` is removed, the queue statistics feature is removed).

### UnitOfWork Configuration

```properties
essentials.unit-of-work.transaction-isolation=read-committed
```

| Property | Default | Description |
|----------|---------|-------------|
| `transaction-isolation` | `read-committed` | Isolation level every `UnitOfWork` transaction asks for, for the `UnitOfWorkFactory` this starter and the event store starter define. `database-default` asks for none and runs at the database's own default |

`read-committed` makes Spring read the connection's isolation level before every transaction (on PostgreSQL a
`SHOW TRANSACTION ISOLATION LEVEL` round trip), so it can set it and restore it afterwards. `database-default` saves
that round trip and gives the same guarantee **where the database's default is READ COMMITTED**, as PostgreSQL's is
unless `default_transaction_isolation` was changed for the server, the database or the role. Nothing checks it - choose
`database-default` only if you know the default.

### MultiTableChangeListener Configuration

```properties
essentials.multi-table-change-listener.polling-interval=50ms
essentials.multi-table-change-listener.filter-duplicate-notifications=true
essentials.multi-table-change-listener.dedicated-connection=false
```

| Property | Default | Description |
|----------|---------|-------------|
| `polling-interval` | `50ms` | Interval for polling PostgreSQL NOTIFY channel |
| `filter-duplicate-notifications` | `true` | Filter duplicate notifications (per channel) using registered filters |
| `dedicated-connection` | `false` | A LISTEN lasts as long as its session, so the listener holds its connection for as long as it polls. By default it is borrowed from the application's pool; `true` opens it outside the pool, from the same `spring.datasource.*` URL, user name and password (since 0.60.1) |

The listener probes its connection every 10 seconds with `Connection.isValid()`, logs a lost connection at WARN (at most once a minute) and re-establishes the LISTEN for every table on a new connection. Notifications sent while it reconnects are lost - they are wake-up hints, and the queues and the event store fall back to polling.

### EventBus Configuration

```properties
essentials.reactive.event-bus-backpressure-buffer-size=1024
essentials.reactive.event-bus-parallel-threads=4
essentials.reactive.overflow-max-retries=20
essentials.reactive.queued-task-cap-factor=1.5
essentials.reactive.command-bus-parallel-send-and-dont-wait-consumers=4
```

| Property | Default | Description |
|----------|---------|-------------|
| `event-bus-backpressure-buffer-size` | `1024` | Reactor backpressure buffer size |
| `event-bus-parallel-threads` | min(available processors, 4) | Threads for async event processing |
| `overflow-max-retries` | `20` | Max retries when buffer overflows |
| `queued-task-cap-factor` | `1.5` | Factor for calculating queued task capacity |
| `command-bus-parallel-send-and-dont-wait-consumers` | min(available processors, 4) | Parallel consumers for `sendAndDontWait` |

### Scheduler Configuration

```properties
essentials.scheduler.enabled=true
essentials.scheduler.number-of-threads=4
```

| Property | Default | Description |
|----------|---------|-------------|
| `enabled` | `true` | Enable the distributed scheduler |
| `number-of-threads` | min(available processors, 4) | Thread pool size |

### Metrics Configuration

Threshold-based logging for performance monitoring:

```yaml
essentials:
  metrics:
    durable-queues:
      enabled: true
      thresholds:
        debug: 25ms    # Log at DEBUG if duration >= 25ms
        info: 200ms    # Log at INFO if duration >= 200ms
        warn: 500ms    # Log at WARN if duration >= 500ms
        error: 5000ms  # Log at ERROR if duration >= 5000ms
    command-bus:
      enabled: true
      thresholds:
        debug: 25ms
        info: 200ms
        warn: 500ms
        error: 5000ms
    message-handler:
      enabled: true
      thresholds:
        debug: 25ms
        info: 200ms
        warn: 500ms
        error: 5000ms
    sql:
      enabled: false
      thresholds:
        debug: 25ms
        info: 200ms
        warn: 500ms
        error: 5000ms
```

**Logger Classes** (for log level configuration):
- Durable Queues: `dk.trustworks.essentials.components.foundation.interceptor.micrometer.RecordExecutionTimeDurableQueueInterceptor`
- Command Bus: `dk.trustworks.essentials.components.foundation.interceptor.micrometer.RecordExecutionTimeCommandBusInterceptor`
- Message Handler: `dk.trustworks.essentials.components.foundation.interceptor.micrometer.RecordExecutionTimeMessageHandlerInterceptor`
- SQL: `dk.trustworks.essentials.components.foundation.postgresql.micrometer.RecordSqlExecutionTimeLogger`

### Micrometer Tagging

```properties
essentials.tracing-properties.module-tag=my-module
```

| Property | Default | Description |
|----------|---------|-------------|
| `module-tag` | `null` | Tag value for 'module' in all Micrometer metrics (helps differentiate metrics across modules) |

### Lifecycle Configuration

```properties
essentials.life-cycles.start-life-cycles=true
essentials.life-cycles.shutdown-timeout=10s
essentials.reactive-bean-post-processor-enabled=true
essentials.immutable-jackson-module-enabled=true
```

| Property | Default | Description |
|----------|---------|-------------|
| `life-cycles.start-life-cycles` | `true` | **true**: Automatically call `start()` on all `Lifecycle` beans (FencedLockManager, DurableQueues, etc.) when ApplicationContext starts, and `stop()` on shutdown.  <br/>**false**: You must manually start/stop Lifecycle beans. |
| `life-cycles.shutdown-timeout` | `10s` | Time budget for stopping every `Lifecycle` bean on shutdown. Database cleanup during shutdown (releasing fenced locks, saving resume points, unscheduling jobs) gets one short attempt and is skipped once the database proves unreachable; a bean still stopping when the budget is spent is abandoned so the application can exit. Locks and leases left behind expire on their own. |
| `reactive-bean-post-processor-enabled` | `true` | **true**: Auto-register `EventHandler` beans with `EventBus` and `CommandHandler` beans with `CommandBus`.  <br/>**false**: You must manually register handlers with their buses. |
| `immutable-jackson-module-enabled` | `true` | **true** (default): register `EssentialsImmutableJacksonModule` for deserializing immutable objects (requires Objenesis) in the persistence `JSONSerializer`. Spring Boot's web `JsonMapper` gets it only when the property is set to `true` explicitly, because there a request body Jackson cannot construct would bind with `null` fields instead of failing with a 400. <br/>**false**: leave it out of both, even if Objenesis is available; only reading changes, the JSON written is identical. Before 0.60.1 the persistence mapper ignored the property. |

### Database Schema Configuration

Every Essentials component describes the tables, indexes, functions and triggers it needs; `essentials.schema.mode`
decides what happens to them. Design: [docs/design/database-schema-harness.md](../../docs/design/database-schema-harness.md).

```properties
essentials.schema.mode=create
essentials.schema.history-table-name=essentials_schema_history
essentials.schema.emit.script-file=essentials-schema.sql
essentials.schema.emit.exit=true
```

| Property | Default | Description |
|----------|---------|-------------|
| `schema.mode` | `create` | **create**: each component creates its own schema as it is constructed - the behaviour of every earlier release - and records it in the history table.  <br/>**validate**: execute nothing; refuse to start with a `SchemaValidationException` unless the history table records every change - for a database user without DDL rights.  <br/>**emit**: write the whole schema as one SQL script, start none of the Essentials lifecycles, and exit with code 0 - to hand the script to whoever holds DDL rights. The database must be reachable, but may be empty.  <br/>**external**: execute and verify nothing - the schema is managed elsewhere. |
| `schema.history-table-name` | `essentials_schema_history` | The schema history ledger. |
| `schema.emit.script-file` | `essentials-schema.sql` | Where `emit` writes the script. |
| `schema.emit.exit` | `true` | Whether `emit` stops the application once the script is written. |

For a locked-down database: run once with `emit`, have the script run by a user with DDL rights, and deploy with
`validate`. The script covers what is registered by the time the application has started - its `-- Contents:` header
and the emit log line list each module's objects, every event-stream table with its `AggregateType` - so register
every `AggregateType` at startup: one registered from an `ApplicationRunner`, a `@Lazy` bean or on demand is missing
from the script and is refused by `validate` with an error naming it. Outside `create`, a `ClosingBooksSetup` bean you build needs
`.setSchemaOwnership(essentialsComponentsProperties.getSchema().getMode().schemaOwnership())`, and the shard-owned
queue engine still needs the right to create sequences at runtime. Your own `EssentialsSchemaContributor` beans are
applied together with the Essentials ones.

---

## DurableLocalCommandBus Customization

Override default error handling and redelivery behavior by providing custom beans:

```java
@Bean
RedeliveryPolicy durableLocalCommandBusRedeliveryPolicy() {
    return RedeliveryPolicy.exponentialBackoff()
            .setInitialRedeliveryDelay(Duration.ofMillis(200))
            .setFollowupRedeliveryDelay(Duration.ofMillis(200))
            .setFollowupRedeliveryDelayMultiplier(1.1d)
            .setMaximumFollowupRedeliveryDelayThreshold(Duration.ofSeconds(3))
            .setMaximumNumberOfRedeliveries(20)
            .setDeliveryErrorHandler(MessageDeliveryErrorHandler.stopRedeliveryOn(
                    ConstraintViolationException.class,
                    HttpClientErrorException.BadRequest.class))
            .build();
}

@Bean
SendAndDontWaitErrorHandler sendAndDontWaitErrorHandler() {
    return (exception, commandMessage, commandHandler) -> {
        if (exception instanceof HttpClientErrorException.Unauthorized) {
            log.error("Unauthorized - not retrying", exception);
            // Don't rethrow = no retry, no dead letter
        } else {
            Exceptions.sneakyThrow(exception);  // Rethrow = retry/dead letter
        }
    };
}
```

---

## JdbiConfigurationCallback

The starter automatically invokes `JdbiConfigurationCallback.configure(Jdbi)` on all beans implementing this interface during context initialization.  
This allows you to customize the Jdbi instance (e.g., register argument types, row mappers):

```java
@Component
public class MyJdbiCustomizer implements JdbiConfigurationCallback {
    @Override
    public void configure(Jdbi jdbi) {
        jdbi.registerArgument(new MyCustomArgumentFactory());
        jdbi.registerRowMapper(new MyCustomRowMapper());
    }
}
```

> **Note:** `JdbiConfigurationCallback.configure()` is called BEFORE any `Lifecycle` beans are started.

---

## Typical Dependencies

```xml
<dependencies>
    <dependency>
        <groupId>dk.trustworks.essentials.components</groupId>
        <artifactId>spring-boot-starter-postgresql</artifactId>
        <version>${essentials.version}</version>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-jdbc</artifactId>
    </dependency>
    <dependency>
        <groupId>org.jdbi</groupId>
        <artifactId>jdbi3-core</artifactId>
    </dependency>
    <dependency>
        <groupId>org.jdbi</groupId>
        <artifactId>jdbi3-postgres</artifactId>
    </dependency>
    <dependency>
        <groupId>org.postgresql</groupId>
        <artifactId>postgresql</artifactId>
    </dependency>
    <dependency>
        <groupId>tools.jackson.core</groupId>
        <artifactId>jackson-databind</artifactId>
    </dependency>
    <dependency>
        <groupId>io.projectreactor</groupId>
        <artifactId>reactor-core</artifactId>
    </dependency>

    <!-- Test -->
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-test</artifactId>
        <scope>test</scope>
    </dependency>
    <dependency>
        <groupId>org.testcontainers</groupId>
        <artifactId>testcontainers-junit-jupiter</artifactId>
        <scope>test</scope>
    </dependency>
    <dependency>
        <groupId>org.testcontainers</groupId>
        <artifactId>testcontainers-postgresql</artifactId>
        <scope>test</scope>
    </dependency>
</dependencies>
```
