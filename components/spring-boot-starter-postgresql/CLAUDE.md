## spring-boot-starter-postgresql

Spring Boot auto-configuration for all Essentials PostgreSQL components. Maven: `spring-boot-starter-postgresql`.

## Package Structure

Single package: `dk.trustworks.essentials.components.boot.autoconfigure.postgresql`
- All production code lives here — no sub-packages
- Auto-config registered via `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`

## Key Classes

| Class | Role |
|---|---|
| `EssentialsComponentsConfiguration` | `@AutoConfiguration` — wires every bean; all beans conditional on `@ConditionalOnMissingBean` → fully overridable |
| `EssentialsComponentsProperties` | `@ConfigurationProperties(prefix="essentials")` — single root for all tunable settings |
| `JdbiConfigurationCallback` | SPI: beans implementing this are called after context refresh to post-configure the shared `Jdbi` instance |
| `EssentialsSchemaConfiguration` | `@AutoConfiguration` — the `SchemaApplier` `essentials.schema.mode` selects, and `EssentialsSchemaHarnessRunner` |
| `EssentialsSchemaHarnessRunner` | `SmartInitializingSingleton` — applies every `EssentialsSchemaContributor` bean after all singletons exist, before lifecycles start; in `emit` stops the app with exit 0 on `ApplicationStartedEvent` |

**Schema mode.** Every bean that owns schema is built with `properties.getSchema().getMode().schemaOwnership()`: `COMPONENT` in `create` (the default, today's behaviour), `HARNESS` otherwise. A new bean that creates tables must do the same, or it silently creates schema in `validate` mode. Outside `create` the fenced lock manager is `build()`, not `buildAndStart()` — its confirmation thread reads the lock table at once. In `emit` the lifecycle manager starts nothing. Design: `docs/design/database-schema-harness.md` §8.

**Beans wired by `EssentialsComponentsConfiguration` (in dependency order):**
1. `EssentialTypesJacksonModule` / `EssentialsImmutableJacksonModule` — Jackson modules
2. `JSONSerializer` (`Jackson3JSONSerializer` via `EssentialsObjectMappers.createJSONSerializer()`) — field-visibility mapper, no getters/setters; does not collect context `JacksonModule` beans
3. `Jdbi` — wraps datasource in `TransactionAwareDataSourceProxy` + installs `PostgresPlugin`; optionally attaches `RecordSqlExecutionTimeLogger`
4. `HandleAwareUnitOfWorkFactory` (`SpringTransactionAwareJdbiUnitOfWorkFactory`) — skipped if EventStore variant on classpath
5. `FencedLockManager` (`PostgresqlFencedLockManager`) — distributed lock coordination
6. `MultiTableChangeListener` — LISTEN/NOTIFY bridge for queue wake-ups; built with `MultiTableChangeListener.builder()`. `essentials.multi-table-change-listener.dedicated-connection=true` → `setListenerDataSource(DriverManagerDataSource)` from `JdbcConnectionDetails` (outside the pool); no `JdbcConnectionDetails` bean → startup fails naming the property
7. `QueueStatisticsRegistry` + `StatisticsCollectingDurableQueueMessageObserver` — per-JVM delivery statistics; created *before* `DurableQueues` so the queue receives the observer, reversing the pre-0.60 direction where statistics received the queue and ran `CREATE TRIGGER` on its table
8. `DurableQueues` (`PostgresqlDurableQueues`) — message storage; centralized fetcher enabled by default; collects every `DurableQueueMessageObserver` bean via `composite(...)`
9. `Inboxes` / `Outboxes` — EIP patterns backed by `DurableQueues` + `FencedLockManager`
10. `DurableLocalCommandBus` — named `essentialsCommandBus`; auto-adds `UnitOfWorkControllingCommandBusInterceptor` unless already present
11. `LocalEventBus` — named `essentialsEventBus`; skipped if `EventStoreEventBus` on classpath
12. `LifecycleManager` (`DefaultLifecycleManager`) — triggers `JdbiConfigurationCallback` on `ContextRefreshedEvent`
13. `EssentialsScheduler` (`DefaultEssentialsScheduler`) — optional; gated on `essentials.scheduler.enabled=true`
14. `PostgresqlTTLManager` + `TTLJobBeanPostProcessor` — only when scheduler present
15. API beans: `DBFencedLockApi`, `DurableQueuesApi`, `PostgresqlQueryStatisticsApi`, `PostgresqlTableStatisticsApi`, `SchedulerApi`. `PostgresqlTableStatisticsApi` collects every `PostgresqlStatisticsTableProvider` bean; this starter contributes durable-queues (only while `DurableQueues` is `PostgresqlDurableQueues`), fenced-locks and infrastructure providers
16. Security defaults: `NoAccessSecurityProvider` + `NoAccessAuthenticatedUser` — override in app to grant real access
17. Micrometer interceptors: `RecordExecutionTimeMessageHandlerInterceptor`, `RecordExecutionTimeCommandBusInterceptor`, `RecordExecutionTimeDurableQueueInterceptor`
18. Tracing: `DurableQueuesMicrometerTracingInterceptor` + `DurableQueuesMicrometerInterceptor` — conditional on `management.tracing.enabled=true`
19. `DurableQueuesHealthIndicator` — dead-letter counts on `/actuator/health` under `durableQueues`; on by default, `UP` until an opt-in threshold is set

**Shared startup checks.** `AutoConfiguration.imports` also lists foundation's `EssentialsStartupChecksAutoConfiguration` (package `foundation.boot`) = one implementation for all starters; Boot imports it once however many list it. Holds `WireFormatCheckBeanPostProcessor`: probes each `Jackson3JSONSerializer`-backed bean via `EssentialsObjectMappers.findWireFormatDeviations` (`essentials.json.wire-format-check=warn|fail|off`), and `RemovedEssentialsPropertiesCheck` (`BeanFactoryPostProcessor`, runs before any bean): ERROR per removed `essentials.*` key still set, relaxed-name match. Removed key = entry in its `REMOVED_PROPERTIES` AND an `error`-level deprecation in this starter's `additional-spring-configuration-metadata.json` (`RemovedPropertiesCheckTest` pins the metadata half). New cross-starter check goes there, not into one starter. Startup report (0.60.1): `EssentialsRunReportPublisher` there too; a check adds a finding with `EssentialsRunReport.addToCurrent(...)` beside its log line (reaches the context's report on the refreshing thread; after start-up only while that context is the sole one open in the JVM; new findings logged every `essentials.run-report.new-findings-interval`, complete run report on close). `META-INF/spring.factories` registers foundation's `MissingDependencyFailureAnalyzer` (FailureAnalyzers are only read from there).

## Test Structure

- Integration tests: `StarterAutoConfigurationIT`; `MultiTableChangeListenerAutoConfigurationIT` (tells pooled from dedicated LISTEN connection by Hikari `ApplicationName` in `pg_stat_activity`)
- Uses `@Testcontainers` + `PostgreSQLContainer` (postgres:latest)
- Tests use `ApplicationContextRunner` (no full Spring Boot app) — fast wiring validation
- Verifies: API beans present and functional, `EssentialsComponentsProperties` bindings

## Extension Points

| SPI | How to use |
|---|---|
| `JdbiConfigurationCallback` | `@Bean` → called post-context-refresh to install JDBI plugins/mappers |
| Any bean in `EssentialsComponentsConfiguration` | Declare own `@Bean` of same type → auto-config backs off via `@ConditionalOnMissingBean` |
| `CommandBusInterceptor` | Collected as `List<CommandBusInterceptor>` → injected into command bus |
| `DurableQueuesInterceptor` | Collected as `List<DurableQueuesInterceptor>` → added to queue |
| Extra persistence Jackson modules | Own `JSONSerializer` bean (starter backs off). `JacksonModule` beans NOT collected into persistence mapper — they reach Boot's web `JsonMapper` only |
| `EssentialsSecurityProvider` | Replace `NoAccessSecurityProvider` default to enable API access |

## Gotchas

- **No optional type in a bean signature.** micrometer-core, micrometer-tracing and spring-boot-health are optional, and Spring reflects on every method of each auto-configuration and bean class: a `MeterRegistry`/`Tracer`/`HealthIndicator` parameter or return type, or an `Optional<MeterRegistry>` parameter, stops an application without that jar from starting. Put such beans in a nested `@ConditionalOnClass(name = …)` configuration; take `BeanFactory` + `OptionalMeterRegistry.from(beanFactory)` where the meter registry is optional. Guarded by `StarterAutoConfigurationIT` (`OptionalLibrariesScenario`, foundation-test `WithoutJarsClassLoader`)
- **EventStore classpath detection**: `unitOfWorkFactory` and `eventBus` skip themselves if EventStore variants detected via `@ConditionalOnMissingClass`. Mixing starters without the event-store starter → different UoW factory in play.
- **Security defaults are deny-all**: `NoAccessSecurityProvider` blocks all API calls out of the box. App must supply its own bean.
- **Table names are SQL-injected via string concat**: `fencedLocksTableName` and `sharedQueueTableName` go directly into SQL. `PostgresqlUtil.checkIsValidTableOrColumnName()` is first-line defense only — caller must sanitize.
- **`lockConfirmationInterval` MUST be < `lockTimeOut`**: no validation enforced; misconfiguring causes flapping lock acquisition.
- **Spring Boot DevTools classloader**: `SpringBootDevToolsClassLoaderChangeContextRefreshedListener` updates the Jackson `TypeFactory` classloader on hot reload — present only when DevTools on classpath. Without it, hot reload breaks deserialization.
- **Centralized message fetcher on by default** (`useCentralizedMessageFetcher=true`): `pollingDelayIntervalIncrementFactor` / `maxPollingInterval` only apply when fetcher disabled.
- **`immutable-jackson-module-enabled` (default `true`) is the persistence mapper's default, not the web mapper's** (N-11, 0.60.1): `jsonSerializer(properties)` passes it to `EssentialsObjectMappers.createJSONSerializer(boolean)`, event-store starter's `jsonSerializer` likewise. The module *bean* (→ Boot's web `JsonMapper`) keeps 0.60.0's condition, `havingValue="true"` with NO `matchIfMissing` - deliberate: on the web mapper the Objenesis fallback turns a 400 for an unconstructable request body into an object with `null` fields. Don't "fix" it with `matchIfMissing`. `false` removes it from both. Reading only - written bytes identical. Pinned: `StarterAutoConfigurationIT` (default / explicit true / explicit false).
- **The health indicator's enable key is `management.health.durable-queues.enabled`, and that only works because the annotation name is lowercase.** `@ConditionalOnEnabledHealthIndicator` looks the key up with the *literal* name it is given, and a camelCase lookup does not resolve a hyphenated source key even with `ConfigurationPropertySources` attached — only a lowercase lookup does. Hence `@ConditionalOnEnabledHealthIndicator("durablequeues")`, matching Boot's own `("diskspace")`. The bean method name is separately load-bearing: `HealthContributorNameGenerator` strips the `HealthIndicator` suffix, so `durableQueuesHealthIndicator` is what puts the entry under `durableQueues` in the payload. Rename either and the two silently stop agreeing.
- **Shutdown order already drains queues before the event store and pool close; keep it that way.** `DefaultLifecycleManager` (phase `MAX_VALUE - 1`) stops every foundation `Lifecycle` bean, `DurableQueues` included, and a consumer `stop()` waits for its running handlers (`essentials.durable-queues.consumer-stop-timeout`, capped by `essentials.life-cycles.shutdown-timeout`). Only after `onClose` does Spring destroy beans: the event-log starter's `EventLog` (`destroyMethod = "stop"`) and then the `DataSource`. Do not move `DurableQueues` (or a component whose `stop()` cancels consumers) to a `destroyMethod`: it would then stop after the beans its handlers use
- **`EssentialsScheduler` is enabled by default** (`SchedulerProperties.enabled=true`), but bean creation requires `essentials.scheduler.enabled=true` property — property default in Spring context is absent, so scheduler does NOT auto-start without explicit config.
