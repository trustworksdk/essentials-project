# Spring Boot Starters - LLM Reference

> Quick reference for LLMs. For detailed explanations, see module README files.

## Quick Facts
- Package: `dk.trustworks.essentials.components.boot.autoconfigure.*`
- Purpose: Auto-configure Essentials components for Spring Boot
- All beans: `@ConditionalOnMissingBean` (override by defining same type)

**Dependencies from other modules**:
- `FencedLockManager`, `DurableQueues`, `UnitOfWorkFactory` from [foundation](./LLM-foundation.md)
- `PostgresqlFencedLockManager` from [postgresql-distributed-fenced-lock](./LLM-postgresql-distributed-fenced-lock.md)
- `PostgresqlDurableQueues` from [postgresql-queue](./LLM-postgresql-queue.md)
- `EventStore`, `ConfigurableEventStore` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `MongoFencedLockManager` from [springdata-mongo-distributed-fenced-lock](./LLM-springdata-mongo-distributed-fenced-lock.md)
- `MongoDurableQueues` from [springdata-mongo-queue](./LLM-springdata-mongo-queue.md)

## TOC
- [Starter Selection](#starter-selection)
- [Auto-Configured Beans](#auto-configured-beans)
- [Configuration Properties](#configuration-properties)
- [Common Patterns](#common-patterns)
- ⚠️ [Security](#security)
- [Dependencies](#dependencies)
- [Gotchas](#gotchas)
- [See Also](#see-also)

## Starter Selection

| Starter | Artifact | Use Case |
|---------|----------|----------|
| PostgreSQL | `spring-boot-starter-postgresql` | Microservices + PostgreSQL, not event-sourced |
| MongoDB | `spring-boot-starter-mongodb` | Microservices + MongoDB, not event-sourced |
| Event Store | `spring-boot-starter-postgresql-event-store` | Event-sourced apps + PostgreSQL |
| Event Log (preview) | `spring-boot-starter-postgresql-event-log` | The new event store engine instead of the classic one; off by default |
| Admin API | `spring-boot-starter-admin-api` | HTTP monitoring/management API (requires Spring WebMVC) |

**Starter Relationships:**
- Event Store includes PostgreSQL starter transitively
- Admin UI includes Event Store starter transitively

### Web stack: WebMvc, not WebFlux

The PostgreSQL and MongoDB starters are **blocking**: their components use JDBC (through `Jdbi`) and a blocking `MongoTemplate`. A `UnitOfWork` and a Spring transaction are bound to the thread that started them (`ThreadLocal`/`TransactionSynchronizationManager`), so they do not follow a reactive chain from one thread to the next.

**Default: Spring WebMvc with virtual threads** (`spring.threads.virtual.enabled=true`). Request handling is then plain blocking code, and `@Transactional`/`usingUnitOfWork(...)` work as everywhere else in these docs.

**Under WebFlux**, run the whole UnitOfWork as one blocking call on `boundedElastic`, never split it across operators:

```java
@PostMapping("/orders/{id}/confirm")
Mono<OrderConfirmation> confirm(@PathVariable OrderId id) {
    return Mono.fromCallable(() -> unitOfWorkFactory.withUnitOfWork(() ->
                   orders.confirm(id)))                         // repository, event store, queue: one thread, one transaction
               .subscribeOn(Schedulers.boundedElastic());
}
```

A UnitOfWork opened in one operator and used in another (`flatMap`, `publishOn`, a second `fromCallable`) runs on another thread, where the UnitOfWork is not active: work there opens its own transaction or fails with `NoActiveUnitOfWorkException`. The Admin API starter requires WebMvc.

---

## Auto-Configured Beans

### PostgreSQL Starter

Package: `dk.trustworks.essentials.components.boot.autoconfigure.postgresql`

See [spring-boot-starter-postgresql README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql/README.md#auto-configured-beans) for full list.

**Core Infrastructure:**
- `Jdbi` - JDBI with PostgresPlugin + TransactionAwareDataSourceProxy
- `SpringTransactionAwareJdbiUnitOfWorkFactory` - Spring transaction integration
- `SchemaApplier` + `EssentialsSchemaHarnessRunner` - the schema harness, driven by `essentials.schema.mode` ([Database Schema](#database-schema))

**Components:**
- `PostgresqlFencedLockManager` - Distributed locks
- `PostgresqlDurableQueues` - Durable message queuing
- `QueueStatisticsRegistry` + `StatisticsCollectingDurableQueueMessageObserver` - per-JVM delivery statistics
- `Inboxes`, `Outboxes` - Store-and-forward patterns
- `DurableLocalCommandBus` - Command bus with durable delivery
- `MultiTableChangeListener` - PostgreSQL NOTIFY/LISTEN optimization

**Reactive & Events:**
- `LocalEventBus` - Event bus (when EventStoreEventBus not on classpath)
- `ReactiveHandlersBeanPostProcessor` - Auto-register handlers

**Serialization:**
- `EssentialTypesJacksonModule` - Jackson 3 support for types (bean, so Spring Boot also registers it on its **web** `JsonMapper`)
- `EssentialsImmutableJacksonModule` - Immutable support. On the persistence mapper by default (`essentials.immutable-jackson-module-enabled=false` removes it); a bean - and so on Boot's web mapper - only with an explicit `essentials.immutable-jackson-module-enabled=true`, because on the web mapper it changes HTTP request binding (0.60.1)
- `JSONSerializer` - `EssentialsObjectMappers.createJSONSerializer()` (Jackson 3; when JSONEventSerializer not on classpath). Deliberately does **not** collect `JacksonModule` beans from the context — those are usually web-layer modules and would silently change the persisted format. Need extra persistence modules? Define your own `JSONSerializer` bean; the starter backs off
- Wire-format check (0.60.1): every `JSONSerializer`/`JSONEventSerializer` bean backed by a `Jackson3JSONSerializer`, yours included, is probed at creation with `EssentialsObjectMappers.findWireFormatDeviations(mapper)`; a mapper that does not reproduce the persisted format logs one ERROR banner per bean naming each deviation. `essentials.json.wire-format-check=warn|fail|off` (default `warn`) - see [JSON Wire-Format Check](#json-wire-format-check). Build your mapper with `EssentialsObjectMappers.createJackson3ObjectMapper(extraModules...)` and it passes

**Scheduler:**
- `EssentialsScheduler` - Distributed scheduler (when enabled)
- `PostgresqlTTLManager` - Time-to-live management
- `TTLJobBeanPostProcessor` - Auto-register @TTLJob beans

**Observability:**
- `DurableQueuesMicrometerTracingInterceptor` - carries the trace context from enqueue to consumer; registered when a Micrometer `Tracer`, `Propagator` and `ObservationRegistry` are all present (opt out: `essentials.durable-queues.tracing-enabled=false`). Since 0.61.0; before, only with `management.tracing.enabled=true`, which Spring Boot 4 no longer reads
- `DurableQueuesMicrometerInterceptor` - processed/handled/retry/dead-letter counters and queued/dead-letter gauges per queue; registered whenever a `MeterRegistry` is present, independent of tracing (opt out: `essentials.durable-queues.queue-metrics-enabled=false`). Same 0.61.0 change
- With OpenTelemetry and `management.tracing.export.enabled=false`, Spring Boot itself installs a no-op propagator, so trace context is not carried across a queue (as for HTTP/Kafka)
- Performance logging interceptors

**Admin APIs:**
- `DBFencedLockApi`, `DurableQueuesApi`, `PostgresqlQueryStatisticsApi`, `PostgresqlTableStatisticsApi`, `SchedulerApi`
- `PostgresqlStatisticsTableProvider` beans for the durable queues, fenced lock and infrastructure tables. The event
  store and shard-owned queue starters add their own; declare one to report application tables too

**Lifecycle:**
- `DefaultLifecycleManager` - Manages Lifecycle beans

### MongoDB Starter

Package: `dk.trustworks.essentials.components.boot.autoconfigure.mongodb`

See [spring-boot-starter-mongodb README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-mongodb/README.md#auto-configured-beans) for full list.

**Core Infrastructure:**
- `MongoTransactionManager` - Transaction manager (ReadConcern.SNAPSHOT, WriteConcern.ACKNOWLEDGED)
- `SpringMongoTransactionAwareUnitOfWorkFactory` - Spring transaction integration

**Components:**
- `MongoFencedLockManager` - Distributed locks
- `MongoDurableQueues` - Durable message queuing

**MongoDB Integration:**
- `SingleValueTypeRandomIdGenerator` - ID generation for SingleValueType @Id fields
- `MongoCustomConversions` - Converters for LockName, QueueEntryId, QueueName

**Other:** Same reactive, serialization, observability as PostgreSQL starter

### Event Store Starter

Package: `dk.trustworks.essentials.components.boot.autoconfigure.postgresql.eventstore`

See [spring-boot-starter-postgresql-event-store README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql-event-store/README.md#auto-configured-beans) for full list.

**Includes:** All PostgreSQL starter beans

**Event Store Core:**
- `PostgresqlEventStore` - Event persistence and loading
- `SeparateTablePerAggregateTypePersistenceStrategy` - One table per AggregateType
- `SpringTransactionAwareEventStoreUnitOfWorkFactory` - Spring transaction integration
- `JSONEventSerializer` - `EssentialsJSONEventSerializers.create()` (Jackson 3 `Jackson3JSONEventSerializer`); define your own bean to add persistence modules

**Subscriptions & Processing:**
- `EventStoreSubscriptionManager` - Coordinate subscriptions
- `PostgresqlDurableSubscriptionRepository` - Resume point persistence
- `EventProcessorDependencies` - Dependencies bundle for EventProcessor/InTransactionEventProcessor
- `ViewEventProcessorDependencies` - Dependencies bundle for ViewEventProcessor
- `AnnotationBasedInMemoryProjector` - @EventHandler projection support

**Event Publishing:**
- `EventStoreEventBus` - Local event publishing
- `PersistableEventMapper` - Event metadata mapping (sets no correlation id, tenant or cause)

**Event Causation** (unless `essentials.eventstore.causation.enabled=false`):
- `CausationPersistableEventEnricher` - Writes each event's `causedByEventId`
- `CausationDurableQueuesInterceptor` - Carries the cause across Inbox/Outbox/durable command bus
- `CausationCommandContextPropagator` - Added to every command-bus bean, for `sendAsync`/`sendAndDontWait`

**Observability:**
- `MicrometerTracingEventStoreInterceptor` - trace context in event meta-data; registered when a Micrometer `Tracer`, `Propagator` and `ObservationRegistry` are all present (opt out: `essentials.eventstore.tracing-enabled=false`). Since 0.61.0; before, only with `management.tracing.enabled=true`
- `RecordExecutionTimeEventStoreInterceptor` - Performance logging
- `MeasurementEventStoreSubscriptionObserver` - Subscription metrics
- `EventStoreSubscriptionMonitorManager` - Subscription health monitoring (runs every 1m by default)
- `SubscriberGlobalOrderMicrometerMonitor` - gauge `DurableSubscriptions_EventOrder_Diff`: events each subscriber has yet to read (`head - resumePoint + 1`, `0` when caught up). Recorded whenever a `MeterRegistry` is present (0.60.1; before only with `management.tracing.enabled=true`). A resume point ahead of the head (reset/restored DB - the subscriber skips events) reads `0` and logs a WARN
- `SubscriptionStoppedMicrometerMonitor` - gauge `essentials.eventstore.subscription.stopped` (`1` while a subscription is stopped by its `SubscriptionErrorPolicy`, and through its automatic resumes until the failed event is handled) - the alerting signal for a halted projection; wired whenever a `MeterRegistry` is present

**Admin APIs:**
- `EventStoreApi` - Query events, manage subscriptions
- `PostgresqlEventStoreStatisticsApi` - Event store statistics

### Event Log Starter (preview)

Package: `dk.trustworks.essentials.components.boot.autoconfigure.eventlog`. Off by default; everything below exists only with `essentials.event-log.enabled=true`. Full reference: [LLM-postgresql-event-log.md](LLM-postgresql-event-log.md#enabling-it-with-the-starter).

- `EventLog` - the engine, started in its bean method; schema ownership follows `essentials.schema.mode` (`EventLogSchemaContributor` unless `essentials.event-log.initialize-schema=false`)
- `EventLogEventStore` (`essentialsEventStore`) - the `EventStore` aggregates and repositories use; snapshots and closing books run on it
- Unit-of-work factory, `EventStoreEventBus`, `JSONEventSerializer`, `PersistableEventMapper`, causation beans - built as the Event Store starter builds them
- `PageTransactionSource` - `SpringPageTransactions` with a `PlatformTransactionManager`, else `UnitOfWorkPageTransactions`
- `EventLogProcessorDependencies` - for `EventLogViewProcessor` / `EventLogReactor` / `EventLogInboxProcessor` / `EventLogPartitionedViewProcessor` subclasses; aggregate ids and tenants typed per the event store's configuration
- `AnnotationBasedInMemoryProjector` (with `eventsourced-aggregates`) and the auto-flush interceptor - as the Event Store starter declares them, under its properties
- `EventLogProcessorLifecycle` - starts `ViewProjection` / `EventReactor` beans after refresh, stops them before the engine (not in schema mode `emit`)
- `EventLogSubscriptionsApi` - with the Admin API starter and an `EssentialsSecurityProvider`
- `EventLogParkedHealthIndicator` (`eventLogParked`) - with Spring Boot's health support: terminal parked heads report `essentials.event-log.health.terminal-parked-status` (default `DOWN`), retrying heads alone `UP`; one summary read per `essentials.event-log.health.cache-ttl` (10 s); off with `management.health.eventLogParked.enabled=false`. Keep it out of the liveness and readiness groups

With the Event Store starter also on the class path, an `AutoConfigurationImportFilter` drops its `EventStoreConfiguration` while enabled: no `EventStoreSubscriptionManager`, gap handler, CDC, `EventProcessorDependencies` or `ViewEventProcessorDependencies`. Classic `EventProcessor`/`ViewEventProcessor`/`PartitionedViewEventProcessor`/`InTransactionEventProcessor` beans then fail start-up with a message naming each bean and the event-log base class to port it to.

**Properties:** every `EventLogSettings` value under `essentials.event-log.*` (for example `page-size`, `backstop-interval`, `lease-duration`, `node-name`, `hole-probe-wait-max`, `parked-retry-initial` / `parked-retry-max`), plus `essentials.event-log.health.*` for the health indicator - see [Settings](LLM-postgresql-event-log.md#settings).

### Admin API Starter

Package: `dk.trustworks.essentials.components.boot.autoconfigure.admin.api`

**Includes:** All Event Store starter beans

**Auto-Configuration:**
```java
@AutoConfiguration
@ConditionalOnClass(RestController.class)
@ConditionalOnWebApplication
@ConditionalOnProperty(prefix = "essentials.admin-api", name = "enabled", matchIfMissing = true)
public class EssentialsAdminApiAutoConfiguration
```

**Endpoints:** 69 operations under `/api/essentials/admin/v1` — see [LLM-admin-api.md](LLM-admin-api.md)

**Required:** Implement `EssentialsAuthenticatedUser` and `EssentialsSecurityProvider` beans. Both default to no-access, so an application that implements neither exposes nothing.

---

## Configuration Properties

### PostgreSQL Starter

See [spring-boot-starter-postgresql README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql/README.md#configuration-properties) for complete documentation.

#### FencedLock

Prefix: `essentials.fenced-lock-manager`

| Property | Default | Notes |
|----------|---------|-------|
| `fenced-locks-table-name` | `fenced_locks` | Table name - see [Security](#security) |
| `instance-id` | `<hostname>:<pid>` | Lock holder id shown in the lock table, admin API and logs; must be unique per instance. Since 0.60.1 (before: bare hostname, so two JVMs on one host looked like one holder) |
| `lock-time-out` | `15s` | Must be > `lock-confirmation-interval` |
| `lock-confirmation-interval` | `4s` | Heartbeat frequency |
| `release-acquired-locks-in-case-of-i-o-exceptions-during-lock-confirmation` | `false` | Local release on I/O error |

#### DurableQueues

Prefix: `essentials.durable-queues`

| Property | Default | Notes |
|----------|---------|-------|
| `shared-queue-table-name` | `durable_queues` | Table name - see [Security](#security) |
| `message-handling-timeout` | `30s` | Unacknowledged delivery becomes deliverable again after this |
| `max-claim-refresh-duration` | unset = off | Claim heartbeat, opt-in: a positive duration (e.g. `5m`, 10 × the default timeout) keeps a running handler's claim alive that long, so a handler slower than `message-handling-timeout` on a live instance is not delivered a second time beside itself. Past it a WARN names the message and it can be taken back. Unset/`0` = off. The queue's `messageHandlingTimeout()` reports max(timeout, this). When on, the heartbeat holds one pool connection of its own: size the pool for running handlers + the change listener + the heartbeat |
| `consumer-stop-timeout` | `10s` | How long a stopping consumer (shutdown, `cancel()`) waits for its running handlers to finish before interrupting them; it takes no new message meanwhile. Capped by what is left of `essentials.life-cycles.shutdown-timeout` (raise both for long handlers); `0` = interrupt at once |
| `use-centralized-message-fetcher` | `true` | Recommended |
| `centralized-message-fetcher-polling-interval` | `20ms` | Base interval |
| `centralized-polling-delay-back-off-factor` | `1.5` | Backoff multiplier |
| `polling-delay-interval-increment-factor` | `0.5` | Legacy (centralized=false) |
| `max-polling-interval` | `2s` | Max backoff |
| `ordered-claim-skip-recheck-interval` | `1s` | Classic engine. A queue that holds no ordered message skips the ordered claim on its polls and re-checks the table once per interval. An ordered message queued, retried or resurrected by this node ends the skip at once; one queued or resurrected by another node (or plain SQL) can wait up to one interval longer. `0` disables the skip. Builder: `PostgresqlDurableQueuesBuilder.setOrderedClaimSkipRecheckInterval(Duration)` |
| `verbose-tracing` | `false` | Include all ops in traces |
| `tracing-enabled` | `true` | Register `DurableQueuesMicrometerTracingInterceptor` when tracing beans are present |
| `queue-metrics-enabled` | `true` | Register `DurableQueuesMicrometerInterceptor` when a `MeterRegistry` is present. Not `essentials.metrics.durable-queues.enabled` (execution timing) |
| `require-active-unit-of-work-for-enqueue` | `false` | `true`: an enqueue (`queueMessage`/`queueMessages`, so `Outbox.sendMessage`, `sendAndDontWait`) outside a `UnitOfWork`/Spring transaction throws `NoActiveUnitOfWorkException`. `false`: it commits on its own and WARNs once per call site, within a budget of 32 innermost application frames with up to 4 callers each. Shard-owned engine reads it too |
| `change-notification` | `table-trigger` | `after-commit`: no queue-table trigger; one coalesced NOTIFY per queue name after the enqueuing transaction commits, so enqueue commits skip PostgreSQL's notify lock. Enable once every instance is upgraded; loses per-row `QueueTableNotification`s and wake-ups for hand-inserted rows; dropping the trigger is DDL (`validate` needs the emitted script). See [LLM-postgresql-queue.md § After-commit notification](./LLM-postgresql-queue.md#after-commit-notification) |

Removed in 0.60.0, ignored if set (since 0.60.1 an ERROR is logged at startup per key, and the metadata marks them `error`): `transactional-mode` (every queue operation is its own transaction - a `fully-transactional` setup changed semantics, trap `ESS-103`), `use-ordered-unordered-query`, `enable-queue-statistics`, `shared-queue-statistics-table-name`, `enable-queue-statistics-ttl`, `queue-statistics-ttl-duration`. MongoDB starter: `transactional-mode`.

#### UnitOfWork

Prefix: `essentials.unit-of-work` - applies to the `UnitOfWorkFactory` the PostgreSQL starter and the event store starter define

| Property | Default | Notes |
|----------|---------|-------|
| `transaction-isolation` | `read-committed` | Isolation level every `UnitOfWork` transaction asks for. `database-default` asks for none: same guarantee where the database's default is READ COMMITTED (PostgreSQL's, unless `default_transaction_isolation` was changed for server, database or role), and saves a round trip per transaction - Spring reads the connection's isolation level (`SHOW TRANSACTION ISOLATION LEVEL`) before every transaction that names one. Nothing checks the database default; choose `database-default` only if you know it |

#### MultiTableChangeListener

Prefix: `essentials.multi-table-change-listener`

| Property | Default |
|----------|---------|
| `polling-interval` | `50ms` |
| `filter-duplicate-notifications` | `true` |
| `dedicated-connection` | `false` - `true` opens the LISTEN connection outside the pool, from the same `spring.datasource.*` URL/credentials (since 0.60.1) |

#### EventBus

Prefix: `essentials.reactive`

| Property | Default |
|----------|---------|
| `event-bus-backpressure-buffer-size` | `1024` |
| `event-bus-parallel-threads` | min(processors, 4) |
| `overflow-max-retries` | `20` |
| `queued-task-cap-factor` | `1.5` |
| `command-bus-parallel-send-and-dont-wait-consumers` | min(processors, 4) |

#### Scheduler

Prefix: `essentials.scheduler`

| Property | Default |
|----------|---------|
| `enabled` | `true` |
| `number-of-threads` | min(processors, 4) |

#### Metrics

Prefix: `essentials.metrics`

```yaml
essentials:
  metrics:
    durable-queues:
      enabled: true
      thresholds:
        debug: 25ms
        info: 200ms
        warn: 500ms
        error: 5000ms
    command-bus:
      enabled: true
      thresholds: [same as above]
    message-handler:
      enabled: true
      thresholds: [same as above]
    sql:
      enabled: false
      thresholds: [same as above]
```

**Logger Classes:**
- `dk.trustworks.essentials.components.foundation.interceptor.micrometer.RecordExecutionTimeDurableQueueInterceptor`
- `dk.trustworks.essentials.components.foundation.interceptor.micrometer.RecordExecutionTimeCommandBusInterceptor`
- `dk.trustworks.essentials.components.foundation.interceptor.micrometer.RecordExecutionTimeMessageHandlerInterceptor`
- `dk.trustworks.essentials.components.foundation.postgresql.micrometer.RecordSqlExecutionTimeLogger`

#### Micrometer Tagging

Prefix: `essentials.tracing-properties`

| Property | Default | Notes |
|----------|---------|-------|
| `module-tag` | `null` | Tag value for 'module' in metrics |

#### Lifecycle

Prefix: `essentials`

| Property | Default | Effect |
|----------|---------|--------|
| `life-cycles.start-life-cycles` | `true` | Auto-start Lifecycle beans |
| `life-cycles.shutdown-timeout` | `10s` | Shutdown budget for stopping Lifecycle beans; bounded, best-effort DB cleanup during shutdown |
| `reactive-bean-post-processor-enabled` | `true` | Auto-register handlers |
| `immutable-jackson-module-enabled` | `true` | `EssentialsImmutableJacksonModule` (Objenesis fallback for types Jackson cannot construct; reading only - the JSON written is identical). The default `true` applies to the persistence `JSONSerializer`/`JSONEventSerializer` only. Boot's web `JsonMapper` gets the module (as a bean, when Objenesis is present) only when the property is set to `true` explicitly - there it makes a request body Jackson cannot construct bind with `null` fields instead of failing with a 400. `false` leaves it out of both. Before 0.60.1 the persistence mapper ignored the property |

#### JSON Wire-Format Check

| Property | Default | Effect |
|----------|---------|--------|
| `essentials.json.wire-format-check` | `warn` | Probes every `JSONSerializer` bean backed by a `Jackson3JSONSerializer` (incl. the event store's `JSONEventSerializer`, and your replacement bean) as it is created. `warn`: one ERROR banner per bean whose mapper deviates from the persisted format, listing each deviation; `fail`: the bean's creation fails, and the context with it; `off`: no check. Boot's web `JsonMapper` is never checked |

What it probes (behaviour, not configuration): field access, getter and `is`-getter visibility, ISO-8601 dates,
numeric `Duration` (`30.000000000`), a missing primitive reading as its default (`FAIL_ON_NULL_FOR_PRIMITIVES` off),
unknown properties ignored, untyped floats as `BigDecimal`, and with `types-jackson3` present, value types as JSON
primitives. Shared by every starter: `EssentialsStartupChecksAutoConfiguration` (foundation).

#### Run Report

Since 0.60.1, every starter (shared `EssentialsStartupChecksAutoConfiguration`, foundation) gives each application
context an `EssentialsRunReport` bean and logs it as **one block on `ApplicationReadyEvent`**: at ERROR if any
finding is an error, at WARN if any is a warning, otherwise one INFO line `Essentials startup report: no findings`.
The block lists the findings grouped by severity, each with its fix. Every check still logs where it runs, so nothing
is lost without the block. Logger `dk.trustworks.essentials.components.foundation.startup.EssentialsRunReport`.

The report keeps collecting while the application runs, and logs twice more:

- **New findings, periodically** - every `essentials.run-report.new-findings-interval` (`Duration`, default `5m`;
  `0` or negative turns it off), one block `Essentials report, N new findings since the last report` with only the
  findings not logged before, at the highest severity among them, each with how often and when it was seen. Nothing is
  logged when nothing is new.
- **The run report, on shutdown** - when the context closes, once: `Essentials run report` with every finding of the
  run, each with its count and first/last-seen time. A shutdown log can be lost (SIGTERM then kill, a log shipper
  already stopped), which is why the periodic one exists.

Identical findings are kept once with a count; at most 500 distinct findings are kept, further ones are only counted.

| Finding | Severity | Fix it points at |
|---|---|---|
| A removed `essentials.*` property is still set (also logged as an ERROR at once) | ERROR | Remove the property; the guidance names its replacement |
| A `JSONSerializer`/`JSONEventSerializer` bean does not reproduce the persisted JSON format (`essentials.json.wire-format-check=warn`) | ERROR | Build the mapper with `EssentialsObjectMappers.createJackson3ObjectMapper(...)` |
| A `ViewEventProcessor` handles part of a sealed event type and neither handles nor ignores the rest | WARN | `@MessageHandler`, or `@IgnoresEventTypes` on the view |
| A sealed command type permits commands no `EventStreamDecider` handles | WARN | Add a decider |
| A command type would be handled by more than one handler or decider | WARN | Register it with exactly one decider |
| `ShardOwnedDurableQueues` built without a `UnitOfWorkFactory` | WARN | `setUnitOfWorkFactory(...)` |
| An incomplete `RedeliveryPolicy` was built | WARN | The builder setters named |
| A message was enqueued outside a `UnitOfWork` - at start-up or at runtime | WARN | Enqueue in a `UnitOfWork`/transaction |
| `essentials.schema.mode=emit` / `validate`: what the script or the validation covers | INFO | Register every `AggregateType` at start-up |

- **What reaches it:** findings raised on the thread that refreshes the context (bean creation, the start of the
  `Lifecycle` beans) always. A finding raised after the refresh or on another thread (an `ApplicationRunner`, a
  runtime enqueue, a processor started later) reaches it only while its context is the **only** one open in the JVM -
  true in production; in a test JVM with several contexts open it is only logged by its check.
- **What does not:** a check that stops the application - a missing provided library such as Objenesis,
  `wire-format-check=fail`, a failed schema `validate`. The failure is the report.
- **When it prints:** on `ApplicationReadyEvent`; an application stopped after `ApplicationStartedEvent` without
  becoming ready (`essentials.schema.mode=emit`) prints it as the context closes. A context not started by
  `SpringApplication` (`ApplicationContextRunner`) prints nothing - read the `EssentialsRunReport` bean
  (`getFindings()`).
- One report per context, never shared: two contexts in one JVM never see each other's findings - and neither gets
  the runtime findings while both are open. Not exposed over the admin API or actuator.

#### Database Schema

Prefix: `essentials.schema` - what happens to the schema every Essentials component describes. SPI and rules:
[LLM-foundation.md](./LLM-foundation.md#database-schema-harness).

| Property | Default | Effect |
|----------|---------|--------|
| `mode` | `create` | `create`: each component creates its own schema on construction (0.50 behaviour). `validate`: execute nothing, fail startup with `SchemaValidationException` unless `essentials_schema_history` records every change. `emit`: write the schema as one SQL script, start no Essentials lifecycle, exit 0. `external`: execute and verify nothing |
| `history-table-name` | `essentials_schema_history` | The ledger table |
| `emit.script-file` | `essentials-schema.sql` | Where `emit` writes the script |
| `emit.exit` | `true` | Whether `emit` stops the application once the script is written |

- Beans: `SchemaApplier` (selected by `mode`, `@ConditionalOnMissingBean`) and `EssentialsSchemaHarnessRunner`, which
  applies every `EssentialsSchemaContributor` bean after all singletons exist and before lifecycles start. Your own
  contributor beans are applied with them.
- Outside `create`: registering an `AggregateType` whose table is not in the ledger throws in `validate` (the
  `SchemaValidationException` names the `AggregateType` and its table, and the type stays unregistered, so a retry
  validates again); a
  `ClosingBooksSetup` bean needs `.setSchemaOwnership(essentialsComponentsProperties.getSchema().getMode().schemaOwnership())`;
  the shard-owned engine creates each queue's sequences itself and so needs `CREATE` rights at runtime.
- DBA flow: run once with `emit`, have the script run by a user with DDL rights, deploy with `validate`.
- `emit` covers what is registered by the time the application has started: register every `AggregateType` at
  startup (event-store configuration or a singleton bean). One registered from an `ApplicationRunner`, a `@Lazy` bean
  or on demand is missing from the script (with `emit.exit=true` it never runs) and fails `validate` later. The
  script header (`-- Contents:`) and the emit log line list every module's objects, event-stream tables with their
  `AggregateType`; a registration after the exit was triggered is logged at WARN.

### MongoDB Starter

See [spring-boot-starter-mongodb README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-mongodb/README.md#configuration-properties) for complete documentation.

#### FencedLock

Prefix: `essentials.fenced-lock-manager`

| Property | Default | Notes |
|----------|---------|-------|
| `fenced-locks-collection-name` | `fenced_locks` | Collection name - see [Security](#security) |
| `instance-id` | `<hostname>:<pid>` | Lock holder id shown in the lock table, admin API and logs; must be unique per instance. Since 0.60.1 (before: bare hostname, so two JVMs on one host looked like one holder) |
| `lock-time-out` | `15s` | Must be > `lock-confirmation-interval` |
| `lock-confirmation-interval` | `4s` | Heartbeat frequency |
| `release-acquired-locks-in-case-of-i-o-exceptions-during-lock-confirmation` | `false` | Local release on I/O error |

#### DurableQueues

Prefix: `essentials.durable-queues`

| Property | Default | Notes |
|----------|---------|-------|
| `shared-queue-collection-name` | `durable_queues` | Collection name - see [Security](#security) |
| `message-handling-timeout` | `30s` | Unacknowledged delivery becomes deliverable again after this |
| `max-claim-refresh-duration` | unset = off | Claim heartbeat, opt-in: a positive duration (e.g. `5m`, 10 × the default timeout) keeps a running handler's claim alive that long, so a handler slower than `message-handling-timeout` on a live instance is not delivered a second time beside itself. Past it a WARN names the message and it can be taken back. Unset/`0` = off. The queue's `messageHandlingTimeout()` reports max(timeout, this) |
| `polling-delay-interval-increment-factor` | `0.5` | Backoff factor |
| `max-polling-interval` | `2s` | Max backoff |
| `verbose-tracing` | `false` | Include all ops in traces |
| `tracing-enabled` | `true` | Register `DurableQueuesMicrometerTracingInterceptor` when tracing beans are present |
| `queue-metrics-enabled` | `true` | Register `DurableQueuesMicrometerInterceptor` when a `MeterRegistry` is present. Not `essentials.metrics.durable-queues.enabled` (execution timing) |
| `require-active-unit-of-work-for-enqueue` | `false` | `true`: an enqueue (`queueMessage`/`queueMessages`, so `Outbox.sendMessage`, `sendAndDontWait`) outside a `UnitOfWork`/Spring transaction throws `NoActiveUnitOfWorkException`. `false`: it commits on its own and WARNs once per call site, within a budget of 32 innermost application frames with up to 4 callers each. |

**Note:** No centralized message fetcher (PostgreSQL-only feature)

**Other config:** Same EventBus, Metrics, Lifecycle as PostgreSQL

### Event Store Starter

See [spring-boot-starter-postgresql-event-store README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql-event-store/README.md#configuration-properties) for complete documentation.

**Includes:** All PostgreSQL starter config

#### Event Store

Prefix: `essentials.eventstore`

| Property | Default | Notes |
|----------|---------|-------|
| `identifier-column-type` | `text` | `text` or `uuid` |
| `json-column-type` | `jsonb` | `jsonb` (queryable) or `json` (faster writes) |
| `use-event-stream-gap-handler` | `true` | Detect sequence gaps |
| `verbose-tracing` | `false` | Low-level ops in traces |
| `tracing-enabled` | `true` | Register `MicrometerTracingEventStoreInterceptor` when tracing beans are present |
| `add-annotation-based-in-memory-projector` | `true` | Enable @EventHandler projections |
| `auto-flush-and-publish-after-append-to-stream` | `false` | Flush Publishing: Immediate publish (for processors/views) |

**Flush Publishing:**
- `false`: Events published at BeforeCommit/AfterCommit (batch)
- `true`: Also published immediately after `appendToStream()` (individual)

See [postgresql-event-store: Flush Publishing](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/postgresql-event-store/README.md#flush-publishing)

#### Gap Handling

Full section: [starter README: Gap Handling](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql-event-store/README.md#gap-handling). Mechanics, gap types: [postgresql-event-store README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/postgresql-event-store/README.md#gap-handling), [LLM-postgresql-event-store.md](LLM-postgresql-event-store.md#gap-handling). `spring-postgresql-event-store` wires no gap handling.

- `use-event-stream-gap-handler=true` (default): `PostgresqlEventStore` is built on the `EventStreamGapHandler` bean; `false`: on `NoEventStreamGapHandler` (bean still created, CDC beans take it)
- Default bean `EventStreamGapHandler<SeparateTablePerAggregateEventStreamConfiguration>` is `@ConditionalOnMissingBean`: `PostgresqlEventStreamGapHandler(unitOfWorkFactory, schemaOwnership)` = 60 s transient-gap cache refresh, 120 s permanent-gap threshold, default per-poll selection
- Per poll (default selection): every open transient gap up to 50; beyond that the 20 highest + 10 lowest + rotating window of 20. Transient gaps are per subscriber, permanent gaps per `AggregateType`. Tenant-filtered subscriptions filter in memory, so other tenants' orders are never gaps
- A gap is resolved only once its filling event was handled: `EventStoreSubscriptionManager` subscriptions acknowledge via `SubscriberAcknowledgement` inside the handler's unit of work, so a stop or crash redelivers the fill. **Handlers must tolerate redelivery**
- `GlobalEventOrder` is not delivered in strict sequence. Never dedupe by "highest seen" (trap `ESS-116` in [LLM-traps.md](LLM-traps.md))
- Gap statistics: `SubscriptionStatistics.gaps()` (`newTransientGaps`, `resolvedTransientGaps`, `promotedToPermanentGaps`) while `subscription-manager.statistics.enabled=true` (default)
- Reset permanent gaps: `eventStreamGapHandler.resetPermanentGapsFor(AggregateType)` (overloads: `LongRange`, `List<GlobalEventOrder>`)

Override (consumer bean replaces the default; the event store, `CdcDispatcher` and `CdcEventStore` all use it). `ResolveTransientGapsToIncludeInQueryStrategy` and `ResolveTransientGapsToPermanentGapsPromotionStrategy` are nested in `PostgresqlEventStreamGapHandler`:

```java
@Bean
EventStreamGapHandler<SeparateTablePerAggregateEventStreamConfiguration> eventStreamGapHandler(
        EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory,
        EssentialsComponentsProperties properties) {
    return new PostgresqlEventStreamGapHandler<>(
            unitOfWorkFactory,
            Duration.ofSeconds(60),   // transient-gap cache refresh
            PostgresqlEventStreamGapHandler.ResolveTransientGapsToIncludeInQueryStrategy.defaultSelection(),   // or compose it in your own
            PostgresqlEventStreamGapHandler.ResolveTransientGapsToPermanentGapsPromotionStrategy.thresholdBased(300),
            properties.getSchema().getMode().schemaOwnership());   // never omit: shorter constructors run DDL even in schema.mode=validate
}
```

- `defaultSelection()` keeps a rotation per subscription and instance whenever the gap handler asks (as is, wrapped or composed in a custom strategy; call each instance once per ask); called directly outside the gap handler or from another thread (executor, `CompletableFuture`), an instance rotates with its own, shared by every subscription reaching it that way. A poll always also asks for gaps old enough to promote; a gap is promoted only when a poll asked for it and its event was missing
- CDC gives up a gap at `thresholdBased(n)`'s threshold; a lambda promotion strategy states none (override `permanentGapThreshold()`), so CDC uses 120 s; the give-up becomes a permanent gap of the whole aggregate type
- Use the event store's `EventStoreUnitOfWorkFactory`: a foreign one WARNs once and resolves gaps in its own transaction (commits before the handler's)

#### CDC

Prefix: `essentials.eventstore.cdc`. **Disabled by default** (`enabled=false`; every CDC bean is gated on `enabled=true`, no `matchIfMissing`): no slot, no publication changes, no tailer, polling as before. Opt in with `essentials.eventstore.cdc.enabled=true`; then `mode=auto` (falls back to polling if CDC cannot start), `delivery-mode=inbox`, `plugin=pgoutput`. All properties carry descriptions and defaults in the starter's `spring-configuration-metadata.json`. Details: [starter README: CDC Configuration](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql-event-store/README.md#cdc-configuration-hybrid-logical-replication), [LLM-postgresql-event-store.md](LLM-postgresql-event-store.md).

#### Event Causation

Prefix: `essentials.eventstore.causation` - see [event causation](./LLM-postgresql-event-store.md#event-causation)

| Property | Default | Notes |
|----------|---------|-------|
| `enabled` | `true` | Record which event caused each event; `false` turns off every part that writes it |
| `index-enabled` | `false` | Partial index on `caused_by_event_id` in every event-stream table; required by `EventStore.loadEventsCausedBy` and the admin `caused-events` operation. A schema change - pre-build concurrently on large tables |

#### Subscription Manager

Prefix: `essentials.eventstore.subscription-manager`

| Property | Default | Notes |
|----------|---------|-------|
| `event-store-polling-batch-size` | `10` | Events per poll |
| `event-store-polling-interval` | `100ms` | When processing events |
| `max-event-store-polling-interval` | `2000ms` | Max backoff when idle |
| `snapshot-resume-points-every` | `1s` | Save position frequency (only changed positions are written) |
| `snapshot-resume-points-after-events` | `0` (off) | Opt-in: also save a position once it advanced this many global orders since its last save |
| `error-policy.mode` | `retry-n-then-stop` | `retry-n-then-stop` \| `stop` \| `skip` \| `retry-n-then-skip` - the manager's policy, for every subscription whose handler has none of its own (`subscriptionErrorPolicy()` / a processor's `getSubscriptionErrorPolicy()`) - what an async subscription does with an event whose handler throws a non-I/O exception. The default retries, then stops at the event and auto-resumes - nothing is skipped. 0.50 skipped such an event: set `skip` to keep that. See [SubscriptionErrorPolicy](LLM-postgresql-event-store.md#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event) |
| `error-policy.max-retries` | `3` | `retry-n-then-skip` and `retry-n-then-stop` only (`stop` never retries); must be ≥ 1 |
| `error-policy.initial-backoff` | `100ms` | Wait before the first retry, doubled per retry |
| `error-policy.max-backoff` | `1s` | Cap on the wait between retries |
| `error-policy.auto-resume.enabled` | `true` | A subscription stopped by `stop` / `retry-n-then-stop` resumes by itself at the failed event; `false` = stays stopped until resumed by hand (admin API) or restarted. Ignored by the skipping modes |
| `error-policy.auto-resume.initial-delay` | `10s` | Wait before the first resume at an event, doubled per resume at the same event |
| `error-policy.auto-resume.max-delay` | `5m` | Cap on the wait between resumes |
| `error-policy.auto-resume.max-attempts` | `0` (unlimited) | Resumes at the same event before the next failure **skips** it instead of stopping (counter `essentials.eventstore.subscription.skipped_after_auto_resumes`). Opt-in: for an `EventProcessor` the skipped event never reaches the `Inbox` or its dead-letter queue. Counted in memory per instance: a restart, redeploy or lock hand-over starts it over |

#### Subscription Monitor

Prefix: `essentials.eventstore.subscription-monitor`

| Property | Default |
|----------|---------|
| `enabled` | `true` |
| `interval` | `1m` |

#### Event Store Metrics

Prefix: `essentials.eventstore`

```yaml
essentials:
  eventstore:
    metrics:
      enabled: true
      thresholds:
        debug: 25ms
        info: 200ms
        warn: 500ms
        error: 5000ms
    subscription-manager:
      metrics:
        enabled: true
        thresholds: [same as above]
```

**Logger Classes:**
- `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.micrometer.RecordExecutionTimeEventStoreInterceptor`
- `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.micrometer.MeasurementEventStoreSubscriptionObserver`

### Admin API Starter

| Property | Default | Purpose |
|----------|---------|---------|
| `essentials.admin-api.enabled` | `true` | Set `false` to expose nothing |
| `essentials.admin-api.base-path` | `/api/essentials/admin/v1` | Relocate the mount point |

**Required Setup:**
1. Implement `dk.trustworks.essentials.shared.security.EssentialsAuthenticatedUser` bean
2. Implement `dk.trustworks.essentials.shared.security.EssentialsSecurityProvider` bean
3. Authenticate requests however the host application prefers — the API prescribes no scheme

---

## Common Patterns

### DurableLocalCommandBus Customization

```java
// Package: dk.trustworks.essentials.components.foundation.messaging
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
            // Don't rethrow = no retry, no DLQ
        } else {
            Exceptions.sneakyThrow(exception);  // Rethrow = retry/DLQ
        }
    };
}
```

Classes:
- `dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy`
- `dk.trustworks.essentials.components.foundation.messaging.queue.MessageDeliveryErrorHandler`
- `dk.trustworks.essentials.components.foundation.messaging.queue.SendAndDontWaitErrorHandler`

### JdbiConfigurationCallback (PostgreSQL/Event Store)

```java
// Package: dk.trustworks.essentials.components.foundation.postgresql
@Component
public class MyJdbiCustomizer implements JdbiConfigurationCallback {
    @Override
    public void configure(Jdbi jdbi) {
        jdbi.registerArgument(new MyCustomArgumentFactory());
        jdbi.registerRowMapper(new MyCustomRowMapper());
    }
}
```

Interface: `dk.trustworks.essentials.components.foundation.postgresql.JdbiConfigurationCallback`

Called **before** `Lifecycle.start()`

### MongoDB Custom Converters

```java
// Package: dk.trustworks.essentials.components.boot.autoconfigure.mongodb

// For CharSequenceTypes using ObjectId values / Map keys using ObjectId values
@Bean
AdditionalCharSequenceTypesSupported additionalCharSequenceTypesSupported() {
    return new AdditionalCharSequenceTypesSupported(ProductId.class, OrderId.class);
}

// For other custom types
@Bean
AdditionalConverters additionalConverters() {
    return new AdditionalConverters(
            Jsr310Converters.StringToDurationConverter.INSTANCE,
            Jsr310Converters.DurationToStringConverter.INSTANCE
    );
}
```

Classes:
- `dk.trustworks.essentials.components.boot.autoconfigure.mongodb.AdditionalCharSequenceTypesSupported`
- `dk.trustworks.essentials.components.boot.autoconfigure.mongodb.AdditionalConverters`

**When to register `CharSequenceType`:**
1. Uses `ObjectId` values (e.g., `random()` uses `ObjectId.get().toString()`)
2. Used as Map keys (MongoDB stores as `ObjectId` internally)

See [types-springdata-mongo](https://github.com/trustworksdk/essentials-project/blob/0.61.1/types-springdata-mongo/README.md)

### Event Store PersistableEventMapper

```java
// Package: dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence
@Bean
public PersistableEventMapper persistableEventMapper() {
    return (aggregateId, aggregateTypeConfig, event, eventOrder) ->
            PersistableEvent.builder()
                            .setEvent(event)
                            .setAggregateType(aggregateTypeConfig.aggregateType)
                            .setAggregateId(aggregateId)
                            .setEventTypeOrName(EventTypeOrName.with(event.getClass()))
                            .setEventOrder(eventOrder)
                            .setEventId(EventId.random())
                            .setTimestamp(OffsetDateTime.now())
                            .setCorrelationId(getCurrentCorrelationId())  // Custom
                            .setTenant(getCurrentTenantId())              // Custom
                            .build();
}
```

Interface: `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEventMapper`

Override to add correlation IDs, tenant IDs, etc.

### Admin UI Authentication

```java
// Package: dk.trustworks.essentials.shared.security
@Component
public class SpringSecurityAuthenticatedUser implements EssentialsAuthenticatedUser {
    private final AuthenticationContext authContext;

    @Override
    public boolean hasAdminRole() {
        return authContext.hasRole(EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName());
    }

    @Override
    public boolean hasLockReaderRole() {
        return authContext.hasRole(EssentialsSecurityRoles.LOCK_READER.getRoleName());
    }

    // Implement other role checks...

    @Override
    public void logout() {
        authContext.logout();
    }
}

// Authentication is entirely the host's choice — the admin API prescribes no scheme.
// This example requires an authenticated caller for the admin paths; role checks are
// then applied per operation by your EssentialsSecurityProvider implementation.
@Configuration
@EnableWebSecurity
public class SecurityConfig {
    @Bean
    SecurityFilterChain adminApi(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/essentials/admin/**")
                   .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                   .build();
    }
}
```

Interface: `dk.trustworks.essentials.shared.security.EssentialsAuthenticatedUser`
Enum: `dk.trustworks.essentials.shared.security.EssentialsSecurityRoles`

**Security Roles:**
- `ESSENTIALS_ADMIN` - Full access
- `LOCK_READER` / `LOCK_WRITER`
- `QUEUE_READER` / `QUEUE_PAYLOAD_READER` / `QUEUE_WRITER`
- `SUBSCRIPTION_READER` / `SUBSCRIPTION_WRITER`
- `POSTGRESQL_STATS_READER`
- `SCHEDULER_READER` / `SCHEDULER_WRITER`

---

## Security

### ⚠️ Critical: SQL/NoSQL Injection Risk

Components allow customization of table/column/index/function/collection-names that are used with **String concatenation** → SQL/NoSQL injection risk.
While Essentials applies naming convention validation as an initial defense layer, **this is NOT exhaustive protection** against SQL/NoSQL injection.

### Table/Collection Name Validation

⚠️ **Warning:** Names validated but NOT fully injection-proof

**PostgreSQL:** `dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil.checkIsValidTableOrColumnName()`
**MongoDB:** `dk.trustworks.essentials.components.foundation.mongodb.MongoUtil.checkIsValidCollectionName()`

**Developer Responsibilities:**
- Only use trusted, controlled sources
- NEVER accept external/untrusted input
- Implement additional validation
- Regular security audits

**Affected Properties:**
- `fenced-locks-table-name` / `fenced-locks-collection-name`
- `shared-queue-table-name` / `shared-queue-collection-name`
- All custom table/column/function/index and collection names
- All custom `AggregateType` values

### What Validation Does NOT Protect Against

#### PostgreSQL
- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

#### MongoDB
- NoSQL injection via **values** (use Spring Data MongoDB's type-safe query methods)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- Query operator injection (e.g., `$where`, `$regex`, `$ne`)

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

### Bean Override

All beans use `@ConditionalOnMissingBean`. Override by defining same type:

```java
@Bean
public PostgresqlDurableQueues postgresqlDurableQueues(...) {
    // Your implementation
}
```

---

## Dependencies

### PostgreSQL Starter
```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-postgresql</artifactId>
</dependency>
<!-- Required: spring-boot-starter-jdbc, jdbi3-core, jdbi3-postgres, postgresql, tools.jackson.core:jackson-databind (Jackson 3), reactor-core, org.objenesis:objenesis -->
```

### MongoDB Starter
```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-mongodb</artifactId>
</dependency>
<!-- Required: spring-boot-starter-data-mongodb, tools.jackson.core:jackson-databind (Jackson 3), reactor-core, org.objenesis:objenesis -->
```

### Event Store Starter
```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-postgresql-event-store</artifactId>
</dependency>
<!-- Includes spring-boot-starter-postgresql transitively -->
```

Every third-party library above is `provided` upstream, by design - declare each in compile scope. A missing one fails startup; since 0.60.1 the starters' `MissingDependencyFailureAnalyzer` (foundation, registered in their `META-INF/spring.factories`) turns the `NoClassDefFoundError`/`ClassNotFoundException` into a report naming the Maven coordinates to add. Objenesis used to fail only at the first read of a persisted object; since 0.60.1 the persistence mapper refuses to be created without it (`IllegalStateException` naming `org.objenesis:objenesis`). Spring Boot does not manage the objenesis version.

### Event Log Starter (preview) dependencies

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-postgresql-event-log</artifactId>
</dependency>
<!-- Same provided dependencies as spring-boot-starter-postgresql; brings in postgresql-event-log and postgresql-event-log-processor -->
```

### Admin UI Starter
```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-admin-ui</artifactId>
</dependency>
<!-- Brings in spring-boot-starter-admin-api. Required: spring-boot-starter-webmvc, spring-boot-starter-thymeleaf (the UI does not register without it); authentication is the host's choice -->
```

---

## Gotchas

- ⚠️ **Bean Conditionals**: Event Store provides own `UnitOfWorkFactory`, `EventBus`, `JSONSerializer` (PostgreSQL starter skips these when EventStore on classpath)
- ⚠️ **Lifecycle Start**: Set `start-life-cycles=false` to manually control lifecycle
- ⚠️ **Shutdown with the database gone**: cleanup on stop (fenced-lock release, resume-point save, job unscheduling) is one bounded attempt and skipped once the DB proves unreachable; `life-cycles.shutdown-timeout` (10s) caps the whole stop. Implement `ShutdownAware` (foundation `lifecycle`) on your own `Lifecycle` beans whose `stop()` touches the DB, and run that work through `ShutdownContext.attemptCleanup(...)`
- ⚠️ **MongoDB CharSequenceTypes**: Must register types using ObjectId values or used as Map keys
- ⚠️ **Flush Publishing**: Enable only if sagas need per-event coordination (impacts transaction semantics)
- ⚠️ **Admin UI**: Requires both `EssentialsAuthenticatedUser` implementation AND Spring Security config (not auto-configured)
- ⚠️ **`essentials.reactive-bean-post-processor-enabled=false` silently unwires every `CommandHandler` and `EventHandler` bean.** `ReactiveHandlersBeanPostProcessor` is what registers them with the `CommandBus` and the `EventBus`es; nothing fails at compile time or in a unit test that calls the handler directly — `send(...)` fails only at runtime with no handler found. Leave it at its default `true`, and have each command's integration test send through the bus
- ⚠️ **MongoDB connection properties are `spring.mongodb.*`**, not `spring.data.mongodb.*` (Spring Boot 4). The old connection names (`uri`, `host`, `port`, `database`, `username`, `password`, `authentication-database`, `replica-set-name`, `additional-hosts`, `protocol`, `ssl.*`) are no longer bound — no warning, no failure: Spring Boot falls back to its default `mongodb://localhost/test`, and every Mongo operation (queues, fenced locks) blocks until server selection times out with `MongoTimeoutException`. A Mongo timeout at startup is this until proven otherwise — grep the configuration for `spring.data.mongodb`. `spring.data.mongodb.uuid-representation` moved too, to `spring.mongodb.representation.uuid`. Only the Spring Data keys stay under `spring.data.mongodb.*` and are still bound: `auto-index-creation`, `field-naming-strategy`, `gridfs.bucket`, `gridfs.database`, `repositories.type`, `representation.big-decimal`

---

## See Also

- [foundation](./LLM-foundation.md) - Core patterns (UnitOfWork, FencedLock, DurableQueues, Inbox/Outbox)
- [postgresql-event-store](./LLM-postgresql-event-store.md) - Event store internals
- [postgresql-distributed-fenced-lock](./LLM-postgresql-distributed-fenced-lock.md) - Lock implementation
- [postgresql-queue](./LLM-postgresql-queue.md) - Queue implementation
- [springdata-mongo-distributed-fenced-lock](./LLM-springdata-mongo-distributed-fenced-lock.md) - Mongo locks
- [springdata-mongo-queue](./LLM-springdata-mongo-queue.md) - Mongo queues
- [eventsourced-aggregates](./LLM-eventsourced-aggregates.md) - Event-sourced aggregates
- [postgresql-event-log](./LLM-postgresql-event-log.md) - The new event store engine (preview)
- [reactive](./LLM-reactive.md) - LocalEventBus, CommandBus

**README Links:**

- [PostgreSQL Starter](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql/README.md)
- [MongoDB Starter](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-mongodb/README.md)
- [Event Store Starter](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/spring-boot-starter-postgresql-event-store/README.md)
- [Admin API](LLM-admin-api.md)
