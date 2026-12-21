# postgresql-queue

PostgreSQL-backed durable queue — `FOR UPDATE SKIP LOCKED` polling, ordered/unordered delivery, dead-letter, competing consumers. Maven: `postgresql-queue`.

## Package Structure

- `dk.trustworks.essentials.components.queue.postgresql` — all main sources (flat, no sub-packages for domain logic)
- `dk.trustworks.essentials.components.queue.postgresql.jdbi` — JDBI argument/column mappers for `QueueName` and `QueueEntryId`

## Key Classes

| Class | Internal role |
|-------|---------------|
| `PostgresqlDurableQueues` | Main impl of `BatchMessageFetchingCapableDurableQueues`; owns table init, consumer registries, interceptor chain, LISTEN/NOTIFY wiring |
| `PostgresqlDurableQueuesBuilder` | Builder (prefer over constructors); default: centralized fetcher, 20ms poll interval |
| `DurableQueuesSql` | All SQL strings; parameterized via `{:tableName}` binding → avoids injection after `PostgresqlUtil.checkIsValidTableOrColumnName` guard |
| `DurableQueuesSerialization` | Wraps `JSONSerializer`; deserializes payload + metadata; throws `DurableQueueDeserializationException` on failure (not runtime crash) |
| `QueuedMessageRowMapper` | JDBI `RowMapper<QueuedMessage>`; shared by single + batch fetch paths; injected with payload/metadata deserializer lambdas |
| `MessageMappingResult` | Record holding successful + failed mappings per batch poll; failed entries don't abort successful ones |
| `PostgresqlDurableQueueConsumer` | Traditional per-queue polling consumer; extends `DefaultDurableQueueConsumer` from foundation |
| `SingleOperationTransactionDurableQueuesInterceptor` | Wraps each `DurableQueues` operation in its own UoW; wired unconditionally since 0.60 |
| `QueueTableNotification` | Deserialization target for PG LISTEN/NOTIFY payloads from the `durable_queues` trigger |
| `QueueChangeNotification` | Public enum: `TABLE_TRIGGER` (default, per-row trigger) / `AFTER_COMMIT` (no trigger; coalesced NOTIFY after commit). Builder `setChangeNotification`, Spring `essentials.durable-queues.change-notification` |
| `AfterCommitQueueNotifier` | `AFTER_COMMIT` sender: concurrent set of queue names + one daemon thread; fed from `LocalEnqueueSignal.afterCommit` (due-now messages only); `stop()` flushes; failures WARN once then DEBUG, never re-queued; one `Worker` (own stop flag) per `start()`, so a thread a timed-out `stop()` abandoned exits after its send; runs the trigger-reinstalled check (`warnIfChangeNotificationTriggerInstalled`) at start + every 5 min |
| `QueueNameDuplicationFilter` | Collapses N notifications for same `queue_name` in a single poll batch into 1 → reduces redundant wakeups |

Foundation classes used but not owned here (in `foundation` module):
- `CentralizedMessageFetcher` — single poll thread across all queues, dispatches to worker threads
- `CentralizedMessageFetcherDurableQueueConsumer` — consumer registered with centralized fetcher
- `DefaultDurableQueueConsumer` — per-queue poll-thread base (traditional mode)

## Test Structure

- All ITs under `src/test/java/.../queue/postgresql/`
- Require real Postgres via **Testcontainers** (`@Testcontainers` + `PostgreSQLContainer`)
- Base class pattern: `PostgresqlDurableQueuesIT` extends `DurableQueuesIT` (from foundation test module); concrete subclasses flip `useCentralizedMessageFetcher()` → `true`/`false`
- Naming convention: `Centralized*IT` = centralized fetcher, `Traditional*IT` = legacy per-consumer, `SingleOperationTransaction*IT` = explicit-ack mode
- `*PerformanceIT` / `*LoadIT` / `*LatencyIT` — throughput/latency benchmarks, not part of normal CI
- `PostgresqlDurableQueuesTest` — unit tests using Mockito mocks (no DB), covers table name validation, init behaviour

## Extension Points

- `DurableQueueMessageObserver` — implement to observe how deliveries *end* (handled / retried / dead-lettered / redelivery-requested); registered via `builder().setMessageObserver(...)`, or `PostgresqlDurableQueues.setMessageObserver(...)` after construction. Use `DurableQueueMessageObserver.composite(List)` for more than one. Always wrapped in `safe(...)` — it runs on delivery threads
- `DurableQueuesInterceptor` — implement to intercept any queue operation; registered via `builder().addInterceptor(...)` or `durableQueues.addInterceptor(...)`; order controlled by `InterceptorOrder`
- `QueuePollingOptimizer` — pluggable per-queue backoff strategy for traditional consumers (`setQueuePollingOptimizerFactory`)
- `CentralizedQueuePollingOptimizer` (or custom `QueuePollingOptimizer`) — per-queue backoff for centralized fetcher (`setCentralizedQueuePollingOptimizerFactory`)
- `JSONSerializer` — swap Jackson serializer; affects payload + metadata columns
- `NotificationDuplicationFilter` — pluggable dedup for LISTEN/NOTIFY (module ships `QueueNameDuplicationFilter`)

## Gotchas

- **Every queue operation runs in its own transaction.** `SingleOperationTransactionDurableQueuesInterceptor` is wired unconditionally. Exception: `purgeQueue` - the interceptor opens no unit of work for `PurgeQueue`; outside a caller's unit of work it deletes in chunks of `DEFAULT_PURGE_QUEUE_CHUNK_SIZE`, one transaction each, inside one it is a single atomic `DELETE`. The stuck-message reset takes back at most `DEFAULT_STUCK_MESSAGE_RESET_CHUNK_SIZE` rows per run (`FOR UPDATE SKIP LOCKED`) and leaves the throttle untouched after a full chunk. The `TransactionalMode` enum was removed in 0.60: `FullyTransactional` was broken for retries and dead-lettering — rollback reverted the attempt count, so the redelivery policy never advanced — and with one constant left the type expressed a choice that no longer existed.
- **Table name → SQL injection risk**: `sharedQueueTableName` is interpolated directly into SQL via `{:tableName}`. `PostgresqlUtil.checkIsValidTableOrColumnName` is first-line defense only; caller must sanitize.
- **Schema auto-migrates on startup**: superseded indexes (`idx_*_queue_name`, `idx_*_next_delivery_ts`, and since 0.60 `idx_*_next_msg` and `idx_*_ready`, which served the removed unified claim query) are **dropped** and the current set recreated on every start. Not zero-downtime safe across versions if index names change. The drops are unconditional and re-run every boot — there is no schema-version ledger yet; see `docs/design/database-schema-harness.md`.
- **One claim path**: the ordered/unordered CTE pair (`buildOrderedSqlStatement` / `buildUnorderedSqlStatement`). The `useOrderedUnorderedQuery` flag and the unified `buildGetNextMessageReadyForDeliverySqlStatement` it selected were removed in 0.60; the two remaining paths must stay in sync in `DurableQueuesSql`. `buildBatchedSqlStatement` is a third shape but a different axis — the centralized fetcher's multi-queue claim, opt-in behind `useBatchedFetch`.
- **Centralized fetcher is default** (`useCentralizedMessageFetcher=true`).
- **`QueueNameDuplicationFilter` deduplicates within one poll batch only** — not across polls. 100 queued messages for same queue → 1 notification per poll cycle, not permanently collapsed.
- **`DurableQueueDeserializationException` keeps message in queue**: deserialization failure does not auto-DLQ the message; consumer must handle/re-throw to trigger redelivery policy.
- **`AFTER_COMMIT` payload must stay parseable by older releases' `QueueTableNotification` handler** (rolling upgrades): `table_name` routes it, `added_ts` must be non-null (`DefaultQueuedMessage` requires it), `id` may be absent. The `change-notification-trigger-removal` change looks the trigger up before `DROP TRIGGER`, which locks the table `ACCESS EXCLUSIVE` even when nothing is there. Pinned by `AfterCommitChangeNotificationIT`
- **Bootstrap lock**: `initializeQueueTables()` acquires `PostgresqlUtil.acquireBootstrapLock` → serializes DDL on multi-node startup; do not hold external locks that could deadlock this.
- **`dropLegacyQueueStatistics` must stay one-shot.** Removes the 0.5x statistics trigger, function and table. Gated on the trigger existing, and drops the trigger first, so later startups issue nothing. Do not "simplify" it to an unconditional `DROP TABLE`: the statistics table name was configurable, so a drop re-issued every boot would destroy a table a later deployment created under that name. The configured name is recovered from the trigger function body (`pg_proc.prosrc`), and the table is dropped only when its columns match `LEGACY_QUEUE_STATISTICS_COLUMNS`. Covered by `LegacyQueueStatisticsRemovalIT`. Delete the whole method once no supported upgrade path starts below 0.60 — or fold it into a one-shot change when the schema harness lands (`docs/design/database-schema-harness.md`).
- **Enqueue outside a UoW: guard runs before the interceptor chain.** `queueMessage`/`queueMessages` call `EnqueueOutsideUnitOfWorkGuard.checkEnqueue` first - inside the chain `SingleOperationTransactionDurableQueuesInterceptor` has already opened a UoW, so every enqueue would look transactional. `setRequireActiveUnitOfWorkForEnqueue` (builder + instance). Pinned by `EnqueueTransactionBoundaryIT` (Essentials UoW + Spring `TransactionTemplate` rollback, guard on/off)
- **Claim heartbeat is opt-in + holds its own connection.** Off unless `setMaxClaimRefreshDuration` > 0 (Spring `essentials.durable-queues.max-claim-refresh-duration`); off → `messageHandlingTimeout()` = plain timeout. On: `start()` takes one pool connection (`claimHeartbeatHandle`, autocommit) before consumers start, held until `stop()`; refresh failure closes it, next tick re-takes. Never refresh via `unitOfWorkFactory` per tick: slow handlers hold every pool connection, heartbeat starves, claims age out, double delivery (F-010, `PostgresqlDurableQueuesClaimHeartbeatPoolExhaustionIT`). Pool = handlers + listener + heartbeat
- **Consumer stop timeout is capped by the shutdown budget.** `PostgresqlDurableQueues` is `ShutdownAware`: `consumerStopTimeout()` returns `min(setConsumerStopTimeout, ShutdownContext.remaining())` once `DefaultLifecycleManager` signals shutdown (reset by `start()`). Without the cap the manager gives up on the bean after its budget and Spring destroys the `EventLog` / Hikari pool under handlers still draining. Spring `essentials.durable-queues.consumer-stop-timeout`
