# eventsourced-aggregates

Aggregate patterns (stateful, flex, decider, event-stream) layered on top of the PostgreSQL event store. Maven: `eventsourced-aggregates`.

## Package Structure

| Package | Contents |
|---|---|
| `aggregates` (root) | Core interfaces: `Aggregate`, `StatefulAggregate`, `EventsToPersist`, `EventHandler`, exceptions |
| `aggregates.stateful` | `StatefulAggregateRepository` + `DefaultStatefulAggregateRepository`, `StatefulAggregateInstanceFactory`, `StatefulAggregateInMemoryProjector` |
| `aggregates.stateful.classic` | OO-style `AggregateRoot<ID,EVENT_TYPE,SELF>` (events extend `Event`), `AggregateRootWithState` variant |
| `aggregates.stateful.modern` | `AggregateRoot` (events = records/POJOs, no `Event` base class), `AggregateState`, `WithState` |
| `aggregates.flex` | `FlexAggregate` + `FlexAggregateRepository` — command methods return `EventsToPersist` explicitly |
| `aggregates.decider` | Functional decider: `Decider`, `Handler`, `StateEvolver`, `HandlerResult` (sealed), `CommandHandler`, `AggregateIdResolver` |
| `aggregates.eventstream` | Experimental `EventStreamDecider` + `EventStreamEvolver`; adapters for wiring into `EventProcessor` |
| `aggregates.snapshot` | Two generations side by side: the original `AggregateSnapshotRepository` / `PostgresqlAggregateSnapshotRepository` + strategies, and the policy-driven stack — `@AggregateSnapshotPolicy`, `AggregateSnapshotStore`, `AsyncAggregateSnapshotRepository`, `DurableAsyncAggregateSnapshotRepository` and its job table |
| `aggregates.closingbooks` | Generation lifecycle: `@AggregateClosingBooksPolicy`, `LogicalAggregateId`, `AggregateGeneration`, `ClosingBooksCoordinator`, the two closing-books repositories, decision policies, scheduled scan |
| `aggregates.archive` | Export of `CLOSED` generations out of the hot event tables — `AggregateGenerationArchiver`, exporter/destination/registry |
| `aggregates.api` | Admin-API SPI implementations for the three subsystems above (`AggregateArchiveApi`, `ApiAggregate*` DTOs) |
| `aggregates.projection` | `AnnotationBasedInMemoryProjector` — projects event streams onto plain POJOs |

## Key Classes

| Class | Internal role |
|---|---|
| `CausesCapturedAtRegistration<R>` | Internal. Cause bound when a resource joined the UoW, per (UoW, resource identity); stateful + flex repositories append under it in `beforeCommit`. Decider carries it on its `EventsToAppendToStream` record instead |
| `Aggregate<ID,SELF>` | Root marker interface; mandates `aggregateId()` and `rehydrate()` |
| `StatefulAggregate<ID,E,SELF>` | Adds `getUncommittedChanges()` + `markChangesAsCommitted()` to `Aggregate` |
| `EventsToPersist<ID,E>` | Carries `aggregateId`, `eventOrderOfLastRehydratedEvent`, and the list of new events — the unit of work between command and repo |
| `StatefulAggregateRepository.DefaultStatefulAggregateRepository` | Wires UoW lifecycle callback; on `beforeCommit` flushes uncommitted events to event store and notifies snapshot repo |
| `StatefulAggregateInstanceFactory` | SPI with two built-ins: `ReflectionBasedAggregateInstanceFactory` (no-arg or ID constructor) and `ObjenesisAggregateInstanceFactory` (no constructor called) |
| `StatefulAggregateInMemoryProjector` | Rehydrates aggregates in-memory (used by `EventStore.inMemoryProjector`) |
| `classic.AggregateRoot` | Mutable stateful aggregate; auto-sets `eventOrder` and `aggregateId` on events; uses `PatternMatchingMethodInvoker` for `@EventHandler` dispatch |
| `modern.AggregateRoot` | Same pattern but events are free-form (records OK); requires ID passed to constructor — use `reflectionBasedAggregateRootFactory()` |
| `FlexAggregate` | Immutable-style: command methods return `EventsToPersist`; `rehydrate()` folds events; unmatched events silently ignored |
| `Decider<CMD,E,ERR,STATE>` | Functional ES: composes `Handler`, `StateEvolver`, `InitialStateProvider`, `IsStateFinalResolver`; factory via `Decider.decider(...)` |
| `HandlerResult<ERR,E>` | Sealed: `Success(List<EVENT>)` or `Error(ERR)` |
| `EventStreamDecider<CMD,E>` | EXPERIMENTAL — stateless decider operating on raw event list; designed for Event Modeling slices |
| `EventStreamEvolver<E,STATE>` | Companion to `EventStreamDecider`; folds events into STATE when needed |
| `AggregateSnapshotRepository` | SPI: `loadSnapshot`, `aggregateUpdated`, `deleteSnapshots` |
| `PostgresqlAggregateSnapshotRepository` | JSONB-backed snapshot table; uses `DelayedAddAndDeleteAggregateSnapshotDelegate` to defer writes |
| `AddNewAggregateSnapshotStrategy` | Decides when to snapshot (e.g. every N events) |
| `AggregateSnapshotDeletionStrategy` | Decides how many historic snapshots to keep |
| `BrokenSnapshot` | Sentinel stored when deserialization fails; triggers auto-cleanup on next load |
| `LoadedSnapshotOrders` | Newest snapshot order found by `loadSnapshot(…, MAX_EVENT_ORDER, …)`, used once by the following `aggregateUpdated` instead of `findMostRecentLastIncludedEventOrder` — one query + round trip per aggregate update saved, in all three repositories. Stale only toward older (snapshot early) or deleted (≤ policy interval late); repo deletes forget; bounded LRU 10k; no entry → query. `…_newestSnapshotFromLoadIT` counts the query |
| `AggregateSnapshotStore` | Storage abstraction under the policy-driven repositories; `PostgresqlAggregateSnapshotStore` is the impl. `saveSnapshot` is version-guarded (`WHERE NOT EXISTS (newer)`), deletion is bounded via `deleteSnapshotsOlderThan` |
| `AsyncAggregateSnapshotRepository` | `Lifecycle`; serves `SYNC` (caller thread, no executor) and `ASYNC_IN_MEMORY` (fixed daemon-thread pool) |
| `DurableAsyncAggregateSnapshotRepository` | `ASYNC_DURABLE`; enqueues an `AggregateSnapshotJob` from a `UnitOfWorkLifecycleCallback` so the job is only registered after the user UoW commits |
| `PostgresqlAggregateSnapshotJobProcessor` / `DurableAsyncSnapshotManager` | Batch processor + polling `Lifecycle`. delete + save + markCompleted run in ONE UoW; `PROCESSING` rows past `processingTimeout` are reclaimed |
| `AggregateSnapshotStateAdapter` | Aggregate ↔ serialized state. `DefaultAggregateSnapshotStateAdapter` uses Objenesis directly, with a Jackson empty-JSON fallback |
| `LogicalAggregateId<ID>` / `AggregateGeneration<ID>` | Stable business id vs. one `(generation, streamAggregateId, state)` row per generation |
| `AggregateDeclaration` / `EssentialsAggregateDeclarations` | The `(AggregateType, impl class)` pair an application declares; the only thing that makes the policy annotations on an aggregate root reach a registry. Spring-free by design so non-Spring users get the same path |
| `ClosingBooksIdSerializer<ID>` | One `ID ↔ String` mapping serving both closing-books id roles — logical aggregate id and generation stream id. `serializeLogicalAggregateId` / `deserializeLogicalAggregateId` are `default` methods derived from the raw pair, so implementers write only `serialize`/`deserialize`. `forType(...)` derives both from the id type via `ClosingBooksIdSerializers` |
| `ClosingBooksSetup` / `ClosingBooksSetupBuilder` | Assembles generation repository + coordinator + derived `generationAccess()` for one aggregate type. `logicalAggregateRepository(delegate)` stays a caller-supplied step because only the app has the delegate. The setup is an `EssentialsSchemaContributor` for its repository's table (the setup is the bean, the repository is not); `setSchemaOwnership(...)` must be passed by the app outside `essentials.schema.mode=create` |
| `StatefulAggregateRepositoryBuilder` | Named alternative to the twelve `from(...)` overloads; `Optional`-aware snapshot provider |
| `ClosingBooksCoordinator<ID>` | Generation lifecycle for one `AggregateType`; `closeAndOpenNextGeneration` runs close+open in a single UoW. Guarded overloads (`closeAndOpenNextGeneration(AggregateGeneration)`, `evaluatePolicy(AggregateGeneration loadedFrom, …)`, the repository's `closeAndOpenNextGenerationGuarded`) compare the open generation's stream id with the expected one under the lock and throw `ClosingBooksGenerationMovedException` before closing anything (`ClosingBooksCoordinatorTest`, `ClosingBooksLogicalAggregateRepositoryTest`) |
| `ClosingBooksLogicalAggregateRepository` | The consumer-facing seam — 4 type params `<LOGICAL_ID, STREAM_ID, EVENT_TYPE, AGGREGATE_IMPL_TYPE>`; keeps callers on logical ids |
| `ClosingBooksStatefulAggregateRepository` | Thinner variant: resolves the open generation's stream id and delegates |
| `BuiltInClosingBooksPolicyEvaluator` | Implements the `ClosingBooksDefaultPolicyType` rules. Constructed by **application** code, never by the framework |
| `ClosingBooksDecisionPolicies` | Composable factories producing `ClosingBooksDecisionPolicy` → `KEEP_OPEN` / `CLOSE_ONLY` / `CLOSE_AND_OPEN_NEXT` |
| `ClosingBooksManager` | `Lifecycle` scheduled scanner; holds a `FencedLockManager` lock so only one node scans |
| `ClosingBooksScanRollover<ID,AGGREGATE>` | EF-1b: the app's own rollover (closing event + `closeAndOpenNextGeneration` with its next-generation factory and period hint) for a scan's `CLOSE_AND_OPEN_NEXT`. `DefaultClosingBooksScheduledScanProcessor.Builder.setScanRollover`; run by the coordinator's package-private `evaluateScannedGeneration` inside the generation lock + a UoW, which also wrap the aggregate load, so `context.aggregate()` belongs to `context.currentGeneration()` and joins the rollover's UoW, and a generation rolled after the scan read it is skipped (`generation_moved`; `DefaultClosingBooksScheduledScanProcessorTest`, `PostgresqlClosingBooksGenerationRepositoryIT#a_scan_rollover_persists_the_closing_event_it_records_on_the_scanned_aggregate`). Lock and UoW are re-entered by the app's repository call (`PostgresqlClosingBooksGenerationRepositoryIT#a_scan_rollover_re_enters_the_generation_lock_and_its_failure_rolls_back`). Absent → row-only rollover, empty next stream, WARN once. `BuiltInClosingBooksPolicyEvaluator.asDecisionPolicyRollingOn(modes…)` rolls on scans; `asDecisionPolicy()` still never does |
| `TypedClosingBooksNextGenerationFactory` | Domain hook deciding what state carries forward into the newly opened generation |
| `ClosingBooksDeciderCommandHandler` | Closing books for a typed `Decider`. Folds the open generation's stream into `ClosingBooksDeciderState`, opens generation 1 only when a command emits events, appends **eagerly at the folded event order** (that order is what makes a command racing a rollover conflict - drop it and `ClosingBooksDeciderCommandHandlerIT#a_command_racing_a_rollover_…` fails), rolls over via `ClosingBooksDeciderRollover` (≥1 closing event enforced for the same reason) inside `coordinator.evaluatePolicy(loadedFrom, …)` so lock + guard are the coordinator's. Implements `ClosingBooksRolloverProvider`, which the starter validator accepts in place of a next-generation factory. No snapshots. Replaces the deprecated `ClosingBooksCommandHandlers.deciderBasedCommandHandler`, which never opened a generation |
| `ClosingBooksGenerationStreams` | Shared core of all decider closing-books handlers (typed, `ClosingBooksEventStreamDeciderCommandHandler`, Kotlin adapter): `current(id)` → fold + on-access policy, `append(current, events, idFromEvent)` → expected order / open gen 1, rollover + scan hooks. Shape-specific only in initial state + evolver (typed: decider state; event-stream/Kotlin: `List` of events). Fix generation bugs here, once |
| `ClosingBooksEventStreamDeciderCommandHandler` | Reactive `CommandHandler` for an aggregate type's `EventStreamDecider`s with closing books. Registered on `CommandBus` directly - not via `EventStreamDeciderAndAggregateTypeConfigurator`, which registers the event store config with the logical id type. `handledCommandTypes` duplicates the package-private `EventStreamDeciderCommandTypes` logic |
| `AggregateGenerationArchiver` | Archives one `(aggregateType, logicalAggregateId, generation)`; `IN_PROGRESS` status reserves the export across nodes |
| `AnnotationBasedInMemoryProjector` | Builds POJO projections from `@EventHandler` methods; registered as specific in-memory projector on `EventStore` |

## Test Structure

- `*Test` — pure unit tests, no infrastructure
- `*IT` — integration tests; all require Docker (Testcontainers `@Testcontainers` + `PostgreSQLContainer`)
- Test sub-packages mirror design flavors: `classic/`, `modern/`, `flex/`, `stateful/`, `decider/`, `eventstream/`, `snapshot/`, `closingbooks/`, `projection/`
- `closingbooks/InlineUnitOfWorkFactories.java` — inline UoW factory doubles so coordinator/repository logic is unit-testable without Docker
- `classic/Order.java`, `modern/Order.java`, `flex/Order.java` — representative aggregate impls; reused across IT suites
- `GivenWhenThenScenario` (in `main`) — fluent scenario builder for testing `EventStreamDecider`s without a DB

## Extension Points

- `EssentialsAggregateDeclarations` — declare `(AggregateType, impl class)` pairs; **required** for `@AggregateSnapshotPolicy` / `@AggregateClosingBooksPolicy` to take effect
- `StatefulAggregateInstanceFactory` — plug in custom aggregate construction (e.g. CDI/Spring injection at instantiation time)
- `AggregateSnapshotRepository` — implement alternative snapshot backends
- `AggregateSnapshotStore` — alternative storage under the policy-driven repositories
- `AggregateSnapshotStateAdapter` — custom aggregate ↔ snapshot-state conversion
- `AggregateSnapshotJobRepository` — alternative durable job backend
- `AddNewAggregateSnapshotStrategy` — custom snapshot frequency logic
- `AggregateSnapshotDeletionStrategy` — custom retention policy
- `ClosingBooksDecisionPolicy<ID,AGGREGATE>` — custom rollover rule; compose via `ClosingBooksDecisionPolicies`
- `ClosingBooksGenerationResolver` / `ClosingBooksOpenGenerationRepository` — alternative generation storage
- `ClosingBooksStreamIdGenerator` / `ClosingBooksIdSerializer` — how a generation names its event stream
- `TypedClosingBooksNextGenerationFactory` — carry-forward state into the newly opened generation
- `HasClosingBooksPeriodId` — aggregate contract for time-boundary policies
- `ClosingBooksBusinessCalendar` — SPI for `periodSource = BUSINESS_CALENDAR`: an `END_OF_DAY` boundary rolls on the application's recorded business-day closes, not at midnight. `InMemoryClosingBooksBusinessCalendar` is the only implementation the library ships; persisting closes is the application's job. Evaluation runs on every mutating command, so an implementation must answer from memory. An empty `currentBusinessDate()` means "unknown" and never rolls
- `AggregateArchiveExporter` / `AggregateArchiveDestination` / `AggregateArchiveRegistry` — archive format, sink and bookkeeping
- `EventStreamDecider<CMD,E>` — implement per-command slice (experimental)
- `EventStreamEvolver<E,STATE>` — implement state folding for `EventStreamDecider`
- `Decider<CMD,E,ERR,STATE>` — fully functional aggregate pattern; compose via `Decider.decider(handler, initialState, evolver, isFinal)`
- `StatefulAggregate<ID,E,SELF>` — implement from scratch (bypass `AggregateRoot` entirely)

## Gotchas

- **`beforeCommit` callbacks must be idempotent across commit passes** — the UoW calls every callback again on each pass (any callback returning `REQUIRED`, or resources registered during a pass). Stateful/Flex check committed state; the decider `CommandHandler` callback keeps an identity set of what it appended. Before 0.60 it appended again on every pass, so a decider command + a `StatefulAggregateRepository` change in one UoW failed the transaction. Pinned by `InTransactionHandlerLazyAppendIT`
- **Lazy appends run under the cause captured at registration, not the one bound at commit.** An in-transaction handler runs inside the appender's commit, so its aggregate is appended in a later commit pass — outside the handler's binding, under the appender's cause. Every lazily appending repository must capture `CausationContext.current()` when the resource joins the UoW and re-bind it around `appendToStream`. New lazily appending repository → same, or causes are silently one step too far back. "No cause" captured is re-bound as "no cause". Pinned by `CausationCapturedAtRegistrationIT` (fails 9/9 without it)
- **A policy annotation on an aggregate root does nothing until the aggregate is declared** — `AggregateSnapshotPolicyBeanPostProcessor` / `AggregateClosingBooksPolicyBeanPostProcessor` only observe **Spring beans**, and an aggregate root is not one (a singleton `Order` is meaningless). The fix is an `EssentialsAggregateDeclarations` bean; the starter's `AggregateDeclarationPolicyRegistrar` then copies the annotations into the registries. Undeclared → no registry entry, no admin-API lifecycle data, **no error**. Registering the aggregate as a bean also works but is the older workaround
- **Registration must precede validation** — the registrar is an `InitializingBean` precisely because `DefaultAggregateLifecycleConfigurationValidator` validates from `afterSingletonsInstantiated()`; every `InitializingBean` has run by then. Moving registration into a `SmartInitializingSingleton` would put both in the same phase, ordered only by bean-registration order, and a registrar running second would let validation pass over empty registries. `AggregateDeclarationPolicyRegistrarTest` asserts the *failure* of an invalid declared policy for exactly this reason — asserting success would go green-on-broken
- **`ClosingBooksSetupBuilder`'s default stream-id generator is `id#generation`** — framework-owned since Phase 3 of the aggregate-configuration-ergonomics work. An application with persisted stream ids in another format must keep calling `setStreamIdGenerator(...)`; the default is documented, not silent
- **UoW required for load/save** — `DefaultStatefulAggregateRepository` calls `eventStore.getUnitOfWorkFactory().getRequiredUnitOfWork()`; no UoW → exception. Load inside UoW scope always.
- **Second load of same ID in same UoW returns cached instance** — repository checks `unitOfWorkCallback` resources first. Mutations on the first-loaded instance are reflected; don't expect two independent copies.
- **Objenesis factory skips constructors/field init** — `ObjenesisAggregateInstanceFactory` calls no constructors. Classic `AggregateRoot` lazy-initialises its invoker in `applyRehydratedEventToTheAggregate`; custom aggregates must do same. Modern `AggregateRoot` requires ID constructor → use `reflectionBasedAggregateRootFactory()` instead.
- **`eventOrderOfLastRehydratedEvent` starts at `NO_EVENTS_PREVIOUSLY_PERSISTED`** — value is passed to `appendToStream` as optimistic-locking sentinel. Mismatch throws `OptimisticAggregateLoadException`. Don't mutate this field externally.
- **Snapshot deserialization failure → `BrokenSnapshot`** — on next `tryLoad`, broken snapshot is deleted then full event replay happens. Ensure aggregate class is backwards-compatible or handle snapshot migrations.
- **`markChangesAsCommitted()` called before `appendToStream`** — in `beforeCommit` the repo calls `markChangesAsCommitted()` first, then persists. If persist fails the events are already cleared from the aggregate; the UoW will roll back the DB transaction but the aggregate in-memory is "clean". Never reuse an aggregate object across UoW boundaries.
- **`EventStreamDecider` is experimental** — API annotated as subject to change; not covered by the no-breaking-central-API guarantee until stabilised.
- **`@EventHandler` dispatch uses `PatternMatchingMethodInvoker`** — unmatched events are silently ignored (by design). Missing handler → no state update, no exception.
- **Snapshot written after `appendToStream` in `beforeCommit`** — `aggregateSnapshotRepository.aggregateUpdated(...)` called post-persist, same UoW. If snapshot write fails, DB rolls back entirely.
- **`persist(aggregate)` is deprecated** — use `save(aggregate)`.
- **The framework never constructs `BuiltInClosingBooksPolicyEvaluator`** — no `@Bean` does; application code builds it and hands it a `currentPeriodIdProvider` (or relies on the `HasClosingBooksPeriodId` overload). Consequence: `defaultPolicy` / `timeBoundary` in `@AggregateClosingBooksPolicy` and in `essentials.eventstore.closing-books.*` are *configuration the app reads*, not something the container acts on by itself. Anything that must hold before that config is used has to be checked in `DefaultAggregateLifecycleConfigurationValidator`, which is why the period-id check lives there and needs the `period-id-provided-externally` opt-out
- **Closing-books policy validation is order-sensitive** — the validator checks, in order: `SCHEDULED_SCAN` without `FencedLockManager` → missing `TypedClosingBooksNextGenerationFactory` → `timeBoundary = NONE` → missing `HasClosingBooksPeriodId` → `periodSource = BUSINESS_CALENDAR` with a boundary other than `END_OF_DAY` (except `NONE` under a non-time-boundary policy, as in `BuiltInClosingBooksPolicyEvaluator`'s constructor) → invalid `zoneId` (skipped for `BUSINESS_CALENDAR`). A test asserting a later failure must satisfy every earlier condition, or it trips the wrong check
- **`defaultPolicy = TIME_BOUNDARY` with `timeBoundary = NONE` would silently never roll over** — `BuiltInClosingBooksPolicyEvaluator.timeBoundaryEvaluation` short-circuits to `advancedPeriods = 0`, and `boundaryAdvanced()` is `advancedPeriods > 0`. `DefaultAggregateClosingBooksConfigurationResolver` does not substitute a boundary, so `NONE` propagates intact — hence the startup check. Same trap for `EVENT_COUNT_OR_TIME_BOUNDARY`, where only the event-count half would survive
- **Period-id format is coupled to the boundary** — `END_OF_DAY`/`EVERY_N_DAYS` → `yyyy-MM-dd`, `END_OF_WEEK` → `yyyy-Www`, `END_OF_MONTH` → `yyyy-MM`, `END_OF_YEAR` → `yyyy`. A mismatch is a runtime parse failure in `ClosingBooksTimeBoundaryCalculator`, not a startup error
- **Micrometer is optional - never create a `MeterRegistry`-typed lambda unguarded.** `Optional.ifPresent(meterRegistry -> …)` links the lambda (and loads `io.micrometer` classes) before `ifPresent` checks emptiness → `NoClassDefFoundError` on a class path without Micrometer even with no registry configured. `ClosingBooksManagementMeasurementSupport` returns early when the optional is empty; regression test is `kotlin-eventsourcing`'s `ClosingBooksDeciderCommandHandlerAdapterIT` (that module has no Micrometer)
- **Closing the books does not carry state forward** — the new generation starts as an empty stream. Emit an opening/carry-forward event via `TypedClosingBooksNextGenerationFactory`, or balances are lost
- **Only one generation is `OPEN` at a time** — `openNextGeneration` throws if one already is. `ClosingBooksGenerationResolver.withExclusiveAccess` exists because rollover is read-then-write; the default impl gives *no* isolation, so a resolver serving concurrent callers must override it
- **Durable snapshot jobs enqueue after commit, not during** — `DurableAsyncAggregateSnapshotRepository` defers `jobRepository.enqueue` to a `UnitOfWorkLifecycleCallback`. Moving it inline would leave orphan jobs pointing at rolled-back events
- **Re-enqueue only replaces `PARKED` rows** — `ON CONFLICT DO UPDATE WHERE status = 'PARKED'`. `PENDING`/`PROCESSING`/`FAILED` rows are deliberately left alone, so re-enqueueing is not a way to bump a live job
