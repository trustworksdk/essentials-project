# Traps index

A symptom-first index of the **footguns** in Trustworks Essentials: the things that compile, look right, and then
bite at runtime, in production, or during a replay. Each line names the symptom and links to the section of the
module doc that owns the full explanation and the fix — the module doc is the single source, next to the API it
concerns; this file only points at it.

**Before editing code that touches a module, scan its heading here.** The [Universal](#universal) entries apply to
every component module.

**Before you type code against a class named in any doc, check its source root.** A class shown in a snippet may
live under `src/test`, which means it is not on a consumer's classpath and is not API, however finished the snippet
looks. The same discipline applies one level up: a *dependency* is not a *registration*. Adding a module to your
`pom.xml` does nothing until something registers its converter or module — `types-spring-web`, for one, ships no
auto-configuration at all. Confirm the registration; don't infer it from the artifact being present.

**Every line has an id.** `ESS-NNN`, with an anchor of the same name in lower case (`LLM-traps.md#ess-017`), is the
stable name anything citing a trap uses — a review finding, a migration note, a startup check's message. Ids are
handed out in sequence and never reused: a new trap takes the next unused number wherever its line sits, and a trap
that goes away keeps its id as a tombstone under [Retired ids](#retired-ids), so an old citation still lands on a
line that says what replaced it. `scripts/check-ess-ids.py` in the Essentials repository enforces this and checks
that every `ESS-NNN` cited there exists. Two more namespaces belong to the Essentials Claude Code plugin and keep
the number they have where they are defined, never renumbered: `ESS-S<n>` for a stack-contract requirement
(`ESS-S2.1`) and `ESS-G<gate><clause>` for a slice-check gate (`ESS-G4b`).

---

## Universal

- <a id="ess-001"></a>`ESS-001` Table/column/collection names are string-concatenated into SQL/NoSQL; the name check is a first pass, not sanitising → [LLM-components.md § Security](LLM-components.md#security)
- <a id="ess-002"></a>`ESS-002` A handler missing `@MessageHandler`/`@EventHandler` is never called — silently in aggregates, at DEBUG in an `EventProcessor`, with a WARN in a `ViewEventProcessor` (0.60.1), dead-lettered on a pattern-matching queue handler → [LLM-postgresql-event-store.md § Handlers without their annotation](LLM-postgresql-event-store.md#handlers-without-their-annotation)
- <a id="ess-003"></a>`ESS-003` Projection not current when the API responds, or an Inbox `EventProcessor` used for a plain projection → [LLM-postgresql-event-store.md § Gotchas](LLM-postgresql-event-store.md#gotchas)
- <a id="ess-004"></a>`ESS-004` Durable queues, fenced locks or Inbox/Outbox used between services — they are intra-service only → [LLM.md § Intra-Service Scope](LLM.md#intra-service-scope)

---

## Core modules

### shared ([LLM-shared.md](LLM-shared.md))

- <a id="ess-005"></a>`ESS-005` Null check throws `IllegalArgumentException`, not `NullPointerException` (`FailFast`) → [LLM-shared.md § Gotchas](LLM-shared.md#gotchas)
- <a id="ess-006"></a>`ESS-006` `Either` built with both or neither side set throws → [LLM-shared.md § Gotchas](LLM-shared.md#gotchas)
- <a id="ess-007"></a>`ESS-007` `StopWatch` shared across threads gives wrong timings → [LLM-shared.md § Gotchas](LLM-shared.md#gotchas)
- <a id="ess-008"></a>`ESS-008` `.safe()` wrapper throws `CheckedExceptionRethrownException`, so catching the original checked type misses it → [LLM-shared.md § Gotchas](LLM-shared.md#gotchas)
- <a id="ess-009"></a>`ESS-009` `Reflector` re-created in a hot path wastes its reflection cache → [LLM-shared.md § Gotchas](LLM-shared.md#gotchas)

### types ([LLM-types.md](LLM-types.md))

- <a id="ess-010"></a>`ESS-010` `null` passed to any value-type constructor fails at construction → [LLM-types.md § Gotchas](LLM-types.md#gotchas)
- <a id="ess-011"></a>`ESS-011` Map-key/path-variable conversion fails on a type declaring both `of(String)` and `of(CharSequence)` → [LLM-types.md § Gotchas](LLM-types.md#gotchas)
- <a id="ess-012"></a>`ESS-012` `Money` arithmetic across currencies throws; `Percentage` keeps scale ≥ 2 → [LLM-types.md § Gotchas](LLM-types.md#gotchas)

### immutable ([LLM-immutable.md](LLM-immutable.md))

- <a id="ess-013"></a>`ESS-013` Stale cached `hashCode()`/`toString()` from non-`final` or mutable-typed fields → [LLM-immutable.md § Common Pitfalls](LLM-immutable.md#common-pitfalls)
- <a id="ess-014"></a>`ESS-014` Equality ignores identity after `@Exclude.EqualsAndHashCode` on an id field → [LLM-immutable.md § Common Pitfalls](LLM-immutable.md#common-pitfalls)
- <a id="ess-015"></a>`ESS-015` Invalid/null values accepted because `@Immutable` validates nothing → [LLM-immutable.md § Common Pitfalls](LLM-immutable.md#common-pitfalls)

### reactive ([LLM-reactive.md](LLM-reactive.md))

- <a id="ess-016"></a>`ESS-016` Commands lost on restart after `LocalCommandBus.sendAndDontWait()` → [LLM-reactive.md § Gotchas](LLM-reactive.md#gotchas)
- <a id="ess-017"></a>`ESS-017` `NoCommandHandlerFoundException` / `MultipleCommandHandlersFoundException` on send → [LLM-reactive.md § Gotchas](LLM-reactive.md#gotchas)
- <a id="ess-018"></a>`ESS-018` Sync handler exception rolls back the publisher; async one is never retried → [LLM-reactive.md § Gotchas](LLM-reactive.md#gotchas)
- <a id="ess-019"></a>`ESS-019` `@AsyncEventHandler` inert outside Spring, or firing on every `EventBus` bean → [LLM-reactive.md § Gotchas](LLM-reactive.md#gotchas)
- <a id="ess-126"></a>`ESS-126` A command handler's writes are kept although it threw — inside a Spring `@Transactional`, a caller that catches the exception from `commandBus.send` commits them: `SpringTransactionAwareUnitOfWork` ignores the rollback-only mark on a transaction Spring manages; let the exception propagate, or call `TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()` before catching → [LLM-reactive.md § When a handler throws (rejections)](LLM-reactive.md#when-a-handler-throws-rejections)

---

## Type integrations

### types-jackson ([LLM-types-jackson.md](LLM-types-jackson.md))

- <a id="ess-020"></a>`ESS-020` `JSR310SingleValueType` subclass fails to deserialize without `@JsonCreator` → [LLM-types-jackson.md § JSR310SingleValueType](LLM-types-jackson.md#jsr310singlevaluetype)
- <a id="ess-021"></a>`ESS-021` Old `@JsonDeserialize(keyUsing=…)` silently ignored on value-type map keys → [LLM-types-jackson.md § Map Keys](LLM-types-jackson.md#map-keys)
- <a id="ess-022"></a>`ESS-022` `Money` is a JSON object, not a scalar → [LLM-types-jackson.md § Gotchas](LLM-types-jackson.md#gotchas)
- <a id="ess-023"></a>`ESS-023` `createObjectMapper()` ignores getters, `is`-getters and setters (fields only) → [LLM-types-jackson.md § Gotchas](LLM-types-jackson.md#gotchas)
- <a id="ess-024"></a>`ESS-024` Kotlin value-class id written as `{"value":…}` without `KotlinModule`, no error → [LLM-types-jackson.md § Kotlin semantic types](LLM-types-jackson.md#kotlin-semantic-types)
- <a id="ess-112"></a>`ESS-112` Kotlin web body writes `"vOB4Bnc"` for `isExpedited`, and reading it back fails — a value-class property named `is…` loses its name on Boot's web mapper → [LLM-types-jackson.md § A value-class property named `is…` loses its name on the web mapper](LLM-types-jackson.md#a-value-class-property-named-is-loses-its-name-on-the-web-mapper)
- <a id="ess-025"></a>`ESS-025` Value type serialized unexpectedly in a `@RequestBody`, or a module "registered" but not applied — web and persistence mappers are registered independently → [LLM-types-jackson.md § Quick Facts](LLM-types-jackson.md#quick-facts)

### types-jdbi ([LLM-types-jdbi.md](LLM-types-jdbi.md))

- <a id="ess-026"></a>`ESS-026` Queries fail with only `ArgumentFactory` or only `ColumnMapper` registered → [LLM-types-jdbi.md § Gotchas](LLM-types-jdbi.md#gotchas)
- <a id="ess-027"></a>`ESS-027` `ColumnMapper` returns `null` for SQL NULL → [LLM-types-jdbi.md § Gotchas](LLM-types-jdbi.md#gotchas)

### types-avro ([LLM-types-avro.md](LLM-types-avro.md))

- <a id="ess-028"></a>`ESS-028` Codegen/runtime failure from an incomplete LogicalType/Factory/Conversion set or a missing plugin registration → [LLM-types-avro.md § Gotchas](LLM-types-avro.md#gotchas)
- <a id="ess-029"></a>`ESS-029` Temporal values come back in UTC with nanoseconds truncated → [LLM-types-avro.md § Gotchas](LLM-types-avro.md#gotchas)

### types-spring-web ([LLM-types-spring-web.md](LLM-types-spring-web.md))

- <a id="ess-030"></a>`ESS-030` Typed `@RequestBody`/`@ResponseBody` not converted — the converter covers path variables and request params only → [LLM-types-spring-web.md § Gotchas](LLM-types-spring-web.md#gotchas)
- <a id="ess-031"></a>`ESS-031` Typed `@PathVariable` answers 500 after adding the dependency — nothing is registered until a configurer is `@Import`ed; an id with a `String` constructor or `valueOf`/`of`/`from(String)` binds without one, but import it for every id → [LLM-types-spring-web.md § Configuration](LLM-types-spring-web.md#configuration)
- <a id="ess-032"></a>`ESS-032` Registering `KotlinValueTypeConverter` by hand — the configurers already do it when `kotlin-reflect` is present → [LLM-types-spring-web.md § Configuration](LLM-types-spring-web.md#configuration)
- <a id="ess-033"></a>`ESS-033` `ZonedDateTimeType` path variable fails to parse — the client must URL-encode it; region zone ids cannot be path variables → [LLM-types-spring-web.md § Gotchas](LLM-types-spring-web.md#gotchas)
- <a id="ess-034"></a>`ESS-034` Assuming a Kotlin value-class id needs this module — a `@JvmInline value class` binds with nothing from Essentials → [LLM-types-spring-web.md § Kotlin semantic types](LLM-types-spring-web.md#kotlin-semantic-types)
- <a id="ess-035"></a>`ESS-035` Invalid Kotlin value-class id answers 500 instead of 400 — its `init` guard fires at handler invocation → [LLM-types-spring-web.md § Validation runs — but watch the status code](LLM-types-spring-web.md#validation-runs--but-watch-the-status-code)
- <a id="ess-036"></a>`ESS-036` Expecting `StringValueType` to validate — it is a bare interface; validation lives in the concrete type → [LLM-types-spring-web.md § Validation runs — but watch the status code](LLM-types-spring-web.md#validation-runs--but-watch-the-status-code)
- <a id="ess-111"></a>`ESS-111` Generated OpenAPI clients type every id as an object (`bytes`/`empty`/`value`), or name Kotlin value-class properties `orderId-nb-kci0` — springdoc needs `SingleValueTypeModelConverter` registered as a bean → [LLM-types-spring-web.md § OpenAPI with springdoc](LLM-types-spring-web.md#openapi-with-springdoc)
- <a id="ess-113"></a>`ESS-113` Generated client hooks named like `useEcho40lU5Lw` — Kotlin mangles the JVM name of a handler that takes or returns a value class, and springdoc takes the operationId from it; set `@Operation(operationId = "…")` → [LLM-types-spring-web.md § Kotlin handler methods: set the operationId](LLM-types-spring-web.md#kotlin-handler-methods-set-the-operationid)

### types-springdata-mongo ([LLM-types-springdata-mongo.md](LLM-types-springdata-mongo.md))

- <a id="ess-037"></a>`ESS-037` `OffsetDateTimeType`/`ZonedDateTimeType` unsupported; temporals UTC without nanoseconds → [LLM-types-springdata-mongo.md § Gotchas](LLM-types-springdata-mongo.md#gotchas)
- <a id="ess-038"></a>`ESS-038` `ObjectId`-backed `CharSequenceType` map key fails without explicit converter → [LLM-types-springdata-mongo.md § Gotchas](LLM-types-springdata-mongo.md#gotchas)

### types-springdata-jpa ([LLM-types-springdata-jpa.md](LLM-types-springdata-jpa.md))

- <a id="ess-039"></a>`ESS-039` Module is experimental and may be discontinued → [LLM-types-springdata-jpa.md § Gotchas](LLM-types-springdata-jpa.md#gotchas)
- <a id="ess-040"></a>`ESS-040` `@Id` on a value type, missing ids, or out-of-sync duplicate id field → [LLM-types-springdata-jpa.md § Gotchas](LLM-types-springdata-jpa.md#gotchas)
- <a id="ess-041"></a>`ESS-041` `Amount`/`Percentage` read back with lost scale (`double precision` column) → [LLM-types-springdata-jpa.md § Gotchas](LLM-types-springdata-jpa.md#gotchas)

### immutable-jackson ([LLM-immutable-jackson.md](LLM-immutable-jackson.md))

- <a id="ess-042"></a>`ESS-042` Deserialized object skipped constructor validation and field defaults (Objenesis) → [LLM-immutable-jackson.md § Gotchas](LLM-immutable-jackson.md#gotchas)
- <a id="ess-043"></a>`ESS-043` Collections absent from JSON come back `null` → [LLM-immutable-jackson.md § Gotchas](LLM-immutable-jackson.md#gotchas)

---

## Component modules

### foundation-types ([LLM-foundation-types.md](LLM-foundation-types.md))

- <a id="ess-044"></a>`ESS-044` Off-by-one or wrong-scope ordering — `EventOrder` is 0-based per aggregate, `GlobalEventOrder` 1-based per type → [LLM-foundation-types.md § Gotchas](LLM-foundation-types.md#gotchas)
- <a id="ess-045"></a>`ESS-045` Events lost between consumers — a `SubscriberId` reused across consumers shares one resume point → [LLM-foundation-types.md § Gotchas](LLM-foundation-types.md#gotchas)
- <a id="ess-046"></a>`ESS-046` `EventTypeOrName` extraction throws — check `hasEventType()`/`hasEventName()` first → [LLM-foundation-types.md § Gotchas](LLM-foundation-types.md#gotchas)

### foundation ([LLM-foundation.md](LLM-foundation.md))

- <a id="ess-047"></a>`ESS-047` Inner exception rolls back the outer work — nested `UnitOfWork`s share one transaction → [LLM-foundation.md § Nested Transaction Behavior](LLM-foundation.md#nested-transaction-behavior)
- <a id="ess-048"></a>`ESS-048` Duplicate side effects from a queue handler — delivery is at-least-once, handlers must be idempotent → [LLM-foundation.md § Key Features](LLM-foundation.md#key-features)
- <a id="ess-049"></a>`ESS-049` Two instances both act as lock holder after a GC pause — validate the fence token downstream → [LLM-foundation.md § The Solution: Fence Tokens](LLM-foundation.md#the-solution-fence-tokens)
- <a id="ess-050"></a>`ESS-050` Lock expires before renewal — keep `lockConfirmationInterval` 2–3× smaller than `lockTimeOut` → [LLM-foundation.md § FencedLock (Distributed Locking)](LLM-foundation.md#fencedlock-distributed-locking)
- <a id="ess-051"></a>`ESS-051` Deserialized object has `null` fields or fails its own `requireNonNull` — constructor parameter name differs from the JSON property; shows on replay → [LLM-foundation.md § JSONSerializer](LLM-foundation.md#jsonserializer)
- <a id="ess-052"></a>`ESS-052` Replay fails or reads wrong values after persisting with a hand-built `ObjectMapper` — use `EssentialsObjectMappers` → [LLM-foundation.md § JSONSerializer](LLM-foundation.md#jsonserializer)
- <a id="ess-053"></a>`ESS-053` Queued `sendAndDontWait` commands fail after a deploy — the command is persisted JSON, a serialized contract → [LLM-foundation.md § Commands are persisted](LLM-foundation.md#commands-are-persisted)
- <a id="ess-124"></a>`ESS-124` Two callers in one JVM both "hold" the same fenced lock, and one `release()` frees it under the other — ownership is per lock-manager instance, not per caller or thread → [LLM-foundation.md § Ownership is per lock-manager instance, not per caller or thread](LLM-foundation.md#ownership-is-per-lock-manager-instance-not-per-caller-or-thread)
- <a id="ess-128"></a>`ESS-128` Starting another instance stalls writes to your table, or fails with "deadlock detected" in your own schema contributor — a repeatable `CREATE INDEX IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS` locks the table even when the index or column exists; wrap it with `PostgresqlSchemaStatements` → [LLM-foundation.md § Database schema harness](LLM-foundation.md#database-schema-harness)
- <a id="ess-129"></a>`ESS-129` After a lock manager `stop()` and `start()`, a component that was stopped or discarded is given its fenced lock again, and other instances cannot take that lock — the database-backed lock managers keep each async acquiring across a `stop()`, and `start()` resumes it with the old `LockCallback` (logged at WARN); call `cancelAsyncLockAcquiring(lockName)` in your component's own stop → [LLM-foundation.md § FencedLock (Distributed Locking)](LLM-foundation.md#fencedlock-distributed-locking)
- <a id="ess-130"></a>`ESS-130` A lock manager whose `isStarted()` is `true` holds no lock and acquires none — after a critical error ends the lock confirmation, `isStarted()` stays `true`; check `isLockConfirmationEnded()`, and stop and start the lock manager to acquire again → [LLM-foundation.md § FencedLock (Distributed Locking)](LLM-foundation.md#fencedlock-distributed-locking)
- <a id="ess-139"></a>`ESS-139` A `MessageHandlerInterceptor` or `CommandBusInterceptor` that decrypts or converts the payload into another type fails with `ClassCastException`, and a queued delivery dead-letters on its first attempt — the handler was chosen from the payload before the chain ran and is not re-resolved, so what reaches it must be the type it was dispatched for (replacing an `OrderedMessage` with `Message.of(...)` also fails a handler taking `OrderedMessage`); change the type below dispatch, in a `DurableQueuesInterceptor` on `HandleQueuedMessage` → [LLM-foundation.md § Replacing what an interceptor passes on](LLM-foundation.md#replacing-what-an-interceptor-passes-on)

### foundation-test ([LLM-foundation-test.md](LLM-foundation-test.md))

- <a id="ess-054"></a>`ESS-054` Queue/lock tests fail — the component was never `start()`ed → [LLM-foundation-test.md § Common Pitfalls](LLM-foundation-test.md#common-pitfalls)
- <a id="ess-055"></a>`ESS-055` Unrelated ITs fail at random — a disruption test pauses a container other tests share → [LLM-foundation-test.md § Common Pitfalls](LLM-foundation-test.md#common-pitfalls)

### postgresql-event-store ([LLM-postgresql-event-store.md](LLM-postgresql-event-store.md))

- <a id="ess-137"></a>`ESS-137` `IllegalStateException: ... Reset refused` from a `PartitionedEventProcessor`/`PartitionedViewEventProcessor` reset — they reset only while stopped on every instance, and a departed instance (crashed, or stopping with a handler still running) still holding part of the queue counts too; stop everywhere, wait for the handler, or after a crash use `resetAllSubscriptionsIgnoringDepartedInstances()` → [LLM-postgresql-event-store.md § Resetting a partitioned processor](LLM-postgresql-event-store.md#resetting-a-partitioned-processor)
- <a id="ess-056"></a>`ESS-056` Concurrent writers silently interleave — `appendToStream` without an expected `EventOrder` skips optimistic concurrency → [LLM-postgresql-event-store.md § Gotchas](LLM-postgresql-event-store.md#gotchas)
- <a id="ess-057"></a>`ESS-057` Every instance handles the same events — a non-exclusive async subscription runs on each node → [LLM-postgresql-event-store.md § Gotchas](LLM-postgresql-event-store.md#gotchas)
- <a id="ess-058"></a>`ESS-058` An event a projection never saw, one ERROR line and no retry — the async subscription's `SubscriptionErrorPolicy` skips a failing event: `skip()` (0.50's only behaviour, no longer the default), `retryThenSkip(...)`, or `AutoResume.skippingAfter(...)` once its resumes are used up; for an `EventProcessor` the skipped event never reaches the `Inbox` or its dead-letter queue → [LLM-postgresql-event-store.md § Direct async subscribers retry, stop and resume at a failing event](LLM-postgresql-event-store.md#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event)
- <a id="ess-115"></a>`ESS-115` Local `EventBus` subscribers see events that were rolled back, and see them again on a retry — `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream` publishes at `Flush`, before commit, and a rollback cannot recall it → [LLM-postgresql-event-store.md § Flush-published events cannot be recalled](LLM-postgresql-event-store.md#flush-published-events-cannot-be-recalled)
- <a id="ess-116"></a>`ESS-116` A late-committed event never reaches a projection — a handler that skips anything at or below the highest `GlobalEventOrder` it has seen drops events delivered after a higher order (gap fills, late commits under CDC) → [LLM-postgresql-event-store.md § Ordering Guarantees](LLM-postgresql-event-store.md#ordering-guarantees)
- <a id="ess-117"></a>`ESS-117` A projection halted by one deadlock or serialization failure, `stoppedByErrorPolicy` and nothing handled until it is resumed — `SubscriptionErrorPolicy.stop()` stops on the first non-I/O failure, transient ones included; use `retryThenStop(...)` (the default), and let auto-resume (on by default; `withoutAutoResume()` leaves it stopped) or `resumeIfStoppedByErrorPolicy()` / the admin API resume it instead of a restart → [LLM-postgresql-event-store.md § Direct async subscribers retry, stop and resume at a failing event](LLM-postgresql-event-store.md#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event)
- <a id="ess-118"></a>`ESS-118` A subscription stopped at the same event over and over — `essentials.eventstore.subscription.stopped` stuck at `1` across repeated "Resuming the subscription stopped at #N automatically" WARNs, nothing after the event handled, often right after upgrading from 0.50 — the default policy (`retryThenStop(3)` with auto-resume) never skips, so a poison event holds the subscription; fix the handler or data, `resetFrom` past it, opt in to `AutoResume.skippingAfter(...)`, or set `skip()` (`error-policy.mode=skip`) where 0.50's skipping was relied on → [LLM-postgresql-event-store.md § Direct async subscribers retry, stop and resume at a failing event](LLM-postgresql-event-store.md#direct-async-subscribers-retry-stop-and-resume-at-a-failing-event)
- <a id="ess-125"></a>`ESS-125` A `ViewEventProcessor` WARNs "Ignored N '…' event(s)" or, at start, that a sealed event type permits types none of its `@MessageHandler`s accepts — the view skips that aggregate's `EventOrder`s; add the handler, or list the type in `@IgnoresEventTypes` if the view ignores it on purpose → [LLM-postgresql-event-store.md § Unhandled event types](LLM-postgresql-event-store.md#unhandled-event-types)
- <a id="ess-127"></a>`ESS-127` A view row or side effect is missing, with no ERROR and no dead letter — a processor's `@MessageHandler` caught and logged the exception, which acknowledges the event; throw it instead, so the event is redelivered and then dead-lettered → [LLM-postgresql-event-store.md § Handler failures](LLM-postgresql-event-store.md#handler-failures)
- <a id="ess-138"></a>`ESS-138` `LoadingClassFailedException: Failed to load class '…OrderEvent$OrderPlaced'` loading an aggregate or in a subscription, after an event class was renamed, moved to another package, or moved out of its sealed parent into its own file — a typed event is stored under its binary class name and loaded by it, with no rename mapping; keep the name, or rewrite the stored `event_type` values in the same release → [LLM-postgresql-event-store.md § Renaming or moving an event class](LLM-postgresql-event-store.md#renaming-or-moving-an-event-class)

### eventsourced-aggregates ([LLM-eventsourced-aggregates.md](LLM-eventsourced-aggregates.md))

- <a id="ess-059"></a>`ESS-059` Emails/calls repeat on every load — `@EventHandler`s are replayed on rehydration; keep them pure → [LLM-eventsourced-aggregates.md § Event Handlers](LLM-eventsourced-aggregates.md#event-handlers)
- <a id="ess-060"></a>`ESS-060` Event-sourcing semantics break — events with setters are mutable → [LLM-eventsourced-aggregates.md § Event Design](LLM-eventsourced-aggregates.md#event-design)
- <a id="ess-061"></a>`ESS-061` An `EventStreamDecider` cannot emit two events — model the intent as one event → [LLM-eventsourced-aggregates.md § EventStreamDecider (Functional)](LLM-eventsourced-aggregates.md#eventstreamdecider-functional)
- <a id="ess-062"></a>`ESS-062` `NoActiveUnitOfWorkException` on save — no `UnitOfWork` or Spring transaction around it → [LLM-eventsourced-aggregates.md § Aggregate Creation](LLM-eventsourced-aggregates.md#aggregate-creation)
- <a id="ess-063"></a>`ESS-063` `@AggregateSnapshotPolicy`/`@AggregateClosingBooksPolicy` do nothing and admin lifecycle endpoints report nothing — aggregate not declared → [LLM-eventsourced-aggregates.md § Declaring Aggregates](LLM-eventsourced-aggregates.md#declaring-aggregates)

### spring-postgresql-event-store ([LLM-spring-postgresql-event-store.md](LLM-spring-postgresql-event-store.md))

- <a id="ess-064"></a>`ESS-064` JDBI writes ignore the Spring transaction — wrap the `DataSource` in `TransactionAwareDataSourceProxy` → [LLM-spring-postgresql-event-store.md § Gotchas](LLM-spring-postgresql-event-store.md#gotchas)
- <a id="ess-065"></a>`ESS-065` Unexpected nested transaction — `usingUnitOfWork()` inside `@Transactional` → [LLM-spring-postgresql-event-store.md § Gotchas](LLM-spring-postgresql-event-store.md#gotchas)
- <a id="ess-066"></a>`ESS-066` Failure in `afterCommit()` only logged, nothing rolled back — the transaction already committed → [LLM-spring-postgresql-event-store.md § Gotchas](LLM-spring-postgresql-event-store.md#gotchas)

### kotlin-eventsourcing ([LLM-kotlin-eventsourcing.md](LLM-kotlin-eventsourcing.md))

- <a id="ess-067"></a>`ESS-067` `NullPointerException` from `Evolver.applyEvents` for an aggregate with no events yet → [LLM-kotlin-eventsourcing.md § Gotchas](LLM-kotlin-eventsourcing.md#gotchas)
- <a id="ess-068"></a>`ESS-068` Kotlin `commandBus.send(cmd) as OrderEvent?` fails to compile ("cannot infer type for type parameter 'R'") — give `send` an expected type or explicit type arguments → [LLM-kotlin-eventsourcing.md § `CommandBus.send()` needs an expected type in Kotlin](LLM-kotlin-eventsourcing.md#commandbussend-needs-an-expected-type-in-kotlin--a-cast-is-not-enough)
- <a id="ess-069"></a>`ESS-069` Event with a sealed-interface field fails to deserialize; the processor cannot get past it → [LLM-kotlin-eventsourcing.md § Gotchas](LLM-kotlin-eventsourcing.md#gotchas)
- <a id="ess-070"></a>`ESS-070` Subtype of a `sealed` command/event interface in another package fails to compile (Kotlin rule, not Essentials) — make the command root a plain `interface` → [LLM-kotlin-eventsourcing.md § Sealed command/event interfaces must live in one package](LLM-kotlin-eventsourcing.md#sealed-commandevent-interfaces-must-live-in-one-package)

### postgresql-queue ([LLM-postgresql-queue.md](LLM-postgresql-queue.md))

- <a id="ess-071"></a>`ESS-071` Idle queues keep hammering the database — optimizer without `MultiTableChangeListener`, or a 1 ms interval → [LLM-postgresql-queue.md § Gotchas](LLM-postgresql-queue.md#gotchas)

### postgresql-distributed-fenced-lock ([LLM-postgresql-distributed-fenced-lock.md](LLM-postgresql-distributed-fenced-lock.md))

- <a id="ess-072"></a>`ESS-072` Nodes fight over locks — same lock-manager instance ID on every node → [LLM-postgresql-distributed-fenced-lock.md § Gotchas](LLM-postgresql-distributed-fenced-lock.md#gotchas)
- <a id="ess-073"></a>`ESS-073` Lock never released after an exception → [LLM-postgresql-distributed-fenced-lock.md § Gotchas](LLM-postgresql-distributed-fenced-lock.md#gotchas)
- <a id="ess-074"></a>`ESS-074` Lock expires before it is confirmed — confirmation interval too close to the timeout → [LLM-postgresql-distributed-fenced-lock.md § Gotchas](LLM-postgresql-distributed-fenced-lock.md#gotchas)

### postgresql-document-db ([LLM-postgresql-document-db.md](LLM-postgresql-document-db.md))

- <a id="ess-075"></a>`ESS-075` Projection applies a redelivered event twice — handler lacks `OrderedMessage` or the version skip check → [LLM-postgresql-document-db.md § Event Projection Pattern](LLM-postgresql-document-db.md#event-projection-pattern)
- <a id="ess-076"></a>`ESS-076` Save/load fails at runtime for a semantic-type property — JDBI argument factory/column mapper missing → [LLM-postgresql-document-db.md § Gotchas](LLM-postgresql-document-db.md#gotchas)
- <a id="ess-077"></a>`ESS-077` `Order::address.city` does not work in a query — use `then` → [LLM-postgresql-document-db.md § Gotchas](LLM-postgresql-document-db.md#gotchas)
- <a id="ess-078"></a>`ESS-078` Optimistic locking breaks after setting `version` by hand → [LLM-postgresql-document-db.md § Gotchas](LLM-postgresql-document-db.md#gotchas)
- <a id="ess-079"></a>`ESS-079` `create(...)` rejects a Java `CharSequenceType` id; `Version.of(...)` does not exist → [LLM-postgresql-document-db.md § Gotchas](LLM-postgresql-document-db.md#gotchas)
- <a id="ess-080"></a>`ESS-080` Java entity's first `save`/`update`/`delete` throws `IllegalCallableAccessException` (projection never populates) — `@Id` field is not `public` (0.60.0 and earlier; 0.60.1 makes it accessible) → [LLM-postgresql-document-db.md § Java gotchas](LLM-postgresql-document-db.md#java-gotchas)
- <a id="ess-081"></a>`ESS-081` Numeric or date range query returns wrong rows — path string compared as text without `DbType` → [LLM-postgresql-document-db.md § Gotchas](LLM-postgresql-document-db.md#gotchas)

### springdata-mongo-queue ([LLM-springdata-mongo-queue.md](LLM-springdata-mongo-queue.md))

- <a id="ess-082"></a>`ESS-082` No transactions or Change Streams — MongoDB is standalone, not a replica set → [LLM-springdata-mongo-queue.md § Common Pitfalls](LLM-springdata-mongo-queue.md#common-pitfalls)
- <a id="ess-083"></a>`ESS-083` Queue only polls and `QueueEntryId`/`QueueName` fail to map — `start()` or converters missing → [LLM-springdata-mongo-queue.md § Common Pitfalls](LLM-springdata-mongo-queue.md#common-pitfalls)

### springdata-mongo-distributed-fenced-lock ([LLM-springdata-mongo-distributed-fenced-lock.md](LLM-springdata-mongo-distributed-fenced-lock.md))

- <a id="ess-084"></a>`ESS-084` `MongoTransactionException` on lock acquisition — standalone MongoDB → [LLM-springdata-mongo-distributed-fenced-lock.md § Gotchas](LLM-springdata-mongo-distributed-fenced-lock.md#gotchas)
- <a id="ess-085"></a>`ESS-085` Lock contention or leaked locks — shared instance IDs, no try-with-resources, confirmation near timeout → [LLM-springdata-mongo-distributed-fenced-lock.md § Gotchas](LLM-springdata-mongo-distributed-fenced-lock.md#gotchas)

### postgresql-event-log ([LLM-postgresql-event-log.md](LLM-postgresql-event-log.md))

- <a id="ess-148"></a>`ESS-148` Start-up fails with "Bean '…' (…) is an old-engine EventProcessor/ViewEventProcessor/PartitionedViewEventProcessor/InTransactionEventProcessor" after `essentials.event-log.enabled=true` — classic processors do not run on the new engine and there is no adapter; the message names every such bean and its port target: port it to `EventLogViewProcessor`/`EventLogReactor`/`EventLogInboxProcessor`/`EventLogPartitionedViewProcessor` → [LLM-postgresql-event-log.md § Porting from the EventProcessor family](LLM-postgresql-event-log.md#porting-from-the-eventprocessor-family)
- <a id="ess-152"></a>`ESS-152` A view fed by several aggregate types shows a stale column (e.g. a status back at its default) although the event that set it was handled — one subscription per aggregate type, run concurrently; a handler that reads and saves the whole row overwrites another's change: add a JPA `@Version`, or update only the handler's own columns → [LLM-postgresql-event-log.md § Gotchas](LLM-postgresql-event-log.md#gotchas)

---

## Spring Boot starters

### spring-boot-starter-modules ([LLM-spring-boot-starter-modules.md](LLM-spring-boot-starter-modules.md))

- <a id="ess-086"></a>`ESS-086` Customisation ignored — auto-configured beans back off only when you declare your own `@Bean` → [LLM-spring-boot-starter-modules.md § Bean Override](LLM-spring-boot-starter-modules.md#bean-override)
- <a id="ess-087"></a>`ESS-087` MongoDB `CharSequenceType` backed by `ObjectId` or used as a map key misbehaves → [LLM-spring-boot-starter-modules.md § MongoDB Custom Converters](LLM-spring-boot-starter-modules.md#mongodb-custom-converters)
- <a id="ess-088"></a>`ESS-088` `MongoTimeoutException` at startup, app talks to `localhost/test` — the Mongo connection keys (`spring.data.mongodb.uri`, `host`, `database`, credentials, `ssl.*`, …) are no longer bound; use `spring.mongodb.*` (and `spring.mongodb.representation.uuid` for `uuid-representation`); the other `spring.data.mongodb.*` keys still apply → [LLM-spring-boot-starter-modules.md § Gotchas](LLM-spring-boot-starter-modules.md#gotchas)
- <a id="ess-089"></a>`ESS-089` No handler found for any command, event handlers never called — `reactive-bean-post-processor-enabled=false` → [LLM-spring-boot-starter-modules.md § Gotchas](LLM-spring-boot-starter-modules.md#gotchas)

### admin-api ([LLM-admin-api.md](LLM-admin-api.md))

- <a id="ess-090"></a>`ESS-090` Admin UI and API answer `401`/`403` for everyone — both security SPIs default to no access → [LLM-admin-api.md § Security](LLM-admin-api.md#security)

---

## Upgrading

- <a id="ess-091"></a>`ESS-091` Coming from before 0.50: the 0.50 changes that start clean and compile clean → [MIGRATION-0.60.md § Coming from before 0.50](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#coming-from-before-050)
- <a id="ess-092"></a>`ESS-092` Coming from 0.50: every 0.60 change → [MIGRATION-0.60.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md)

### 0.60 changes that compile and still bite ([MIGRATION-0.60.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md))

- <a id="ess-093"></a>`ESS-093` `UnsupportedClassVersionError` at startup — the runtime is older than Java 25 → [MIGRATION-0.60.md § Platform: Java 25, Spring Boot 4.1, Kotlin 2.3](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#platform-java-25-spring-boot-41-kotlin-23)
- <a id="ess-094"></a>`ESS-094` `IllegalStateException` "… is not a Jackson 3 module" at startup — a 0.50 `types-jackson`/`immutable-jackson` jar is still on the classpath → [MIGRATION-0.60.md § Swap the Jackson modules](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#swap-the-jackson-modules)
- <a id="ess-095"></a>`ESS-095` Persisted JSON changes shape or stops reading back — a Jackson module bean no longer reaches the starters' persistence mapper; define your own `JSONSerializer`/`JSONEventSerializer` → [MIGRATION-0.60.md § Spring Boot starters](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#spring-boot-starters)
- <a id="ess-096"></a>`ESS-096` Upgrade is not zero-downtime on a large queue table — the first start drops superseded queue indexes during table initialisation → [MIGRATION-0.60.md § Two indexes are dropped on startup](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#two-indexes-are-dropped-on-startup)
- <a id="ess-097"></a>`ESS-097` Queue statistics gone after the first start, nothing exported — the statistics trigger, function and table are dropped; the `enable-queue-statistics` properties are unbound (0.60.1: the starter logs an ERROR per key still set) → [MIGRATION-0.60.md § The queue statistics feature is removed](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#the-queue-statistics-feature-is-removed)
- <a id="ess-098"></a>`ESS-098` A message whose exception type is listed in `alwaysRetryOn(...)` is now retried instead of dead-lettered on its first delivery → [MIGRATION-0.60.md § `alwaysRetryOn(...)` now works](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#alwaysretryon-now-works)
- <a id="ess-099"></a>`ESS-099` A handler failure that retried now dead-letters on its first delivery — an `IllegalArgumentException`/`ClassCastException` anywhere in the cause chain counts → [MIGRATION-0.60.md § The whole cause chain is examined](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#the-whole-cause-chain-is-examined)
- <a id="ess-100"></a>`ESS-100` Dead letters arrive later, and a test waiting a fixed time for one times out — redelivery backoff now grows, the framework defaults included → [MIGRATION-0.60.md § Redelivery delays now grow](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#redelivery-delays-now-grow)
- <a id="ess-101"></a>`ESS-101` A dashboard reading `GET /durable-queues/queues/{queueName}/statistics` breaks or misreads — the body is now `ApiQueueStatistics`, per-instance counters and handler duration rather than delivery latency → [MIGRATION-0.60.md § Queue statistics are replaced, not restored](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#queue-statistics-are-replaced-not-restored)
- <a id="ess-102"></a>`ESS-102` Handlers observe a different order — `QueueMessage.builder().setMessage(orderedMessage)` used to queue it unordered and now keeps its ordering → [MIGRATION-0.60.md § `QueueMessage.builder().setMessage(…)` no longer discards ordering](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#queuemessagebuildersetmessage-no-longer-discards-ordering)
- <a id="ess-103"></a>`ESS-103` `essentials.durable-queues.transactional-mode=fully-transactional` ignored (silently in 0.60.0; 0.60.1 logs an ERROR at startup) — every queue operation runs in its own transaction, so a handler's rollback no longer undoes the delivery attempt → [MIGRATION-0.60.md § `TransactionalMode` is retired](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#transactionalmode-is-retired)
- <a id="ess-104"></a>`ESS-104` `IllegalArgumentException` from `new AppendToStream(type, id, Optional, List)` — the removed constructor's call now binds to the varargs one → [MIGRATION-0.60.md § The 0.50 `forRemoval` members are removed everywhere else](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#the-050-forremoval-members-are-removed-everywhere-else)
- <a id="ess-105"></a>`ESS-105` A stream holds an `Optional` and an array as two events — written through `EventStore.appendToStream(…, Optional<Long>, Object...)` before 0.60 → [MIGRATION-0.60.md § Fixed: `EventStore.appendToStream(…, Optional<Long>, Object...)` appended the wrong events](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#fixed-eventstoreappendtostream-optionallong-object-appended-the-wrong-events)
- <a id="ess-106"></a>`ESS-106` Startup fails under `ddl-auto=validate`, or amounts read back at a different scale, after opting into `AmountNumericAttributeConverter`/`PercentageNumericAttributeConverter` → [MIGRATION-0.60.md § `types-springdata-jpa`: exact `numeric` converters](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#types-springdata-jpa-exact-numeric-converters-for-amount-and-percentage-opt-in)
- <a id="ess-107"></a>`ESS-107` `SchemaValidationException` when an `AggregateType` is registered at runtime under `essentials.schema.mode=validate` — its table is not in the emitted script → [MIGRATION-0.60.md § Opting in: `essentials.schema.mode`](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#opting-in-essentialsschemamode)
- <a id="ess-108"></a>`ESS-108` DDL still runs outside `essentials.schema.mode=create`, failing for a user without DDL rights — your own `ClosingBooksSetup` bean or hand-built component was not given the `SchemaOwnership` → [MIGRATION-0.60.md § Your own `ClosingBooksSetup` bean](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#your-own-closingbookssetup-bean)
- <a id="ess-109"></a>`ESS-109` Registering a shard-owned queue fails outside `create` mode — its sequences are created at runtime and need `CREATE` on the schema → [MIGRATION-0.60.md § The shard-owned engine needs the right to create sequences at runtime](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#the-shard-owned-engine-needs-the-right-to-create-sequences-at-runtime)
- <a id="ess-110"></a>`ESS-110` `validate`/`emit` never see the event store's notify trigger — `enableNotifyTriggerInstallation(...)` runs its DDL beside the schema harness; use `enableNotifyTriggers(...)` → [MIGRATION-0.60.md § Deprecated: installing the event store's notify trigger yourself](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#deprecated-installing-the-event-stores-notify-trigger-yourself)
- <a id="ess-119"></a>`ESS-119` A test asserting a `QueuedMessageCounts` by equality fails, or a three-argument `new QueuedMessageCounts(...)` stops compiling — the record gained `numberOfMessagesBeingDelivered` and `oldestReadyMessageTimestamp`; assert on the components you need → [MIGRATION-0.60.md § `QueuedMessageCounts` gains two components](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#queuedmessagecounts-gains-two-components)
- <a id="ess-120"></a>`ESS-120` An alert on `essentials.cdc.backfill_live.stall_detected` never fires and `essentials.eventstore.cdc.event-bus.live-drain-stall-threshold` changes nothing — a subscription under CDC no longer waits for a missing global order; remove the key and the alert → [MIGRATION-0.60.md § Under CDC, an event that commits late is delivered instead of dropped](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#under-cdc-an-event-that-commits-late-is-delivered-instead-of-dropped)

### 0.60 changes that stop the build ([MIGRATION-0.60.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md))

- <a id="ess-121"></a>`ESS-121` Compile errors on `JacksonJSONSerializer`, `JacksonJSONEventSerializer`, `createForActiveJacksonFlavor()`, `createJackson2ObjectMapper()`, `jackson3Modules()`, `WalMessageFilters` or `Jackson3WalMessageFilter`, or in a custom `NotificationDuplicationFilter` — the Jackson 2 API is removed or renamed → [MIGRATION-0.60.md § Removed and renamed API](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#removed-and-renamed-api)
- <a id="ess-122"></a>`ESS-122` `setUseOrderedUnorderedQuery(...)` or `isUseOrderedUnorderedQuery()` no longer compiles, and `essentials.durable-queues.use-ordered-unordered-query` binds to nothing (0.60.1 logs an ERROR at startup) — the unified claim query is gone; delete the call, the argument or the key → [MIGRATION-0.60.md § `useOrderedUnorderedQuery` is removed](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#useorderedunorderedquery-is-removed)
- <a id="ess-123"></a>`ESS-123` A constructor or member 0.50 deprecated for removal no longer compiles — `DefaultWalMessageFilter(JSONEventSerializer, Supplier)` and `PostgresqlEventStreamGapHandler(PostgresqlEventStore, …)` among them; switch to the replacement its `@deprecated` tag named → [MIGRATION-0.60.md § The 0.50 `forRemoval` members are removed everywhere else](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.60.md#the-050-forremoval-members-are-removed-everywhere-else)

---

### 0.60.1 changes that compile and still bite ([RELEASE-NOTES-0.60.1.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md))

- <a id="ess-131"></a>`ESS-131` A shard-owned `PostgresqlMessageQueue` subscription paused with `close()` never resumes — the queue's `start()` skips it without a word and its own `start()` throws `IllegalStateException`: since 0.60.1 `Subscription.close()` unsubscribes; pause with `stop()` → [RELEASE-NOTES-0.60.1.md § 1.1.23 Shard-owned engine: `Subscription.close()` ends the subscription](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md#1123-shard-owned-engine-subscriptionclose-ends-the-subscription)
- <a id="ess-132"></a>`ESS-132` `UnsupportedOperationException` from `ShardOwnedStorage.bumpAttemptsOnTakeover(connection, shard)` or `bumpOrderedAttemptsOnTakeover(connection, shard)` — since 0.60.1 the 0.60.0 overloads write nothing and throw; use the overloads taking an owner and a fence, and `releaseFencedLeases(...)` instead of `releaseLeases(...)` → [RELEASE-NOTES-0.60.1.md § 1. Breaking — what you MUST apply](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md#1-breaking--what-you-must-apply)
- <a id="ess-133"></a>`ESS-133` No bean of `ShardOwnedSchemaContributor` to inject, or your own one no longer replaces the starter's — since 0.60.1 the shard-owned starter registers the engine's `dk.trustworks.essentials.components.queue.shardowned.ShardOwnedSchemaContributor`, not `postgresql-queue-shard-owned-adapter`'s class of that name; inject and declare the engine's → [RELEASE-NOTES-0.60.1.md § 1. Breaking — what you MUST apply](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md#1-breaking--what-you-must-apply)
- <a id="ess-134"></a>`ESS-134` A client generated from the 0.60.0 admin API contract fails to read the shard-owned queue responses, or `queueName.value` reads nothing — since 0.60.1 their `queueName` is a string, not `{"value": …}`; regenerate the client → [RELEASE-NOTES-0.60.1.md § 1. Breaking — what you MUST apply](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md#1-breaking--what-you-must-apply)
- <a id="ess-135"></a>`ESS-135` The first start on 0.60.1 is refused under `essentials.schema.mode=validate` with "applied with other statements" — the change-notification trigger and every repeatable `CREATE INDEX` / `ADD COLUMN` are written differently; re-run `emit` and apply the script before the first start → [RELEASE-NOTES-0.60.1.md § 1. Breaking — what you MUST apply](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md#1-breaking--what-you-must-apply)
- <a id="ess-136"></a>`ESS-136` `UnexpectedRollbackException` from a unit of work's `commit()`, and a queued message retried instead of acknowledged — an inner `@Transactional` method or `TransactionTemplate` failed and the caller caught it, leaving the transaction rollback-only; since 0.60.1 it is rolled back rather than left bound to the thread → [RELEASE-NOTES-0.60.1.md § 1.1.19 A rollback-only Spring transaction is rolled back on commit](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.60.1.md#1119-a-rollback-only-spring-transaction-is-rolled-back-on-commit-and-its-queued-message-retried)

### 0.61 changes that compile and still bite ([MIGRATION-0.61.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.61.md))

- <a id="ess-140"></a>`ESS-140` Shard-owned queue messages dead-lettered by a 0.60.x instance during an upgrade to 0.61 — 0.61 writes message format 2, which 0.60.x cannot read; stop every 0.60.x instance on the same shard-owned queues before starting 0.61 → [MIGRATION-0.61.md § Shard-owned adapter: stop every 0.60.x instance first](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.61.md#shard-owned-adapter-stop-every-060x-instance-first)
- <a id="ess-141"></a>`ESS-141` The first start on 0.61 is refused under `essentials.schema.mode=validate`, naming the change `transient-gaps-index-dropped` as not applied — apply the script `emit` writes, then start → [MIGRATION-0.61.md § Schema validate mode: apply the gap-table index drop](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/MIGRATION-0.61.md#schema-validate-mode-apply-the-gap-table-index-drop)
- <a id="ess-142"></a>`ESS-142` A WARN at start that an `EventProcessor`'s inbox is "consumed with GlobalCompetingConsumers, but … does not keep an ordered message key in order across instances" — since 0.61 an override to competing consumers on `PostgresqlDurableQueues`/MongoDB is named; with more than one instance one aggregate's events can be handled out of order; remove the override, or move to the shard-owned engine and `PartitionedEventProcessor` → [RELEASE-NOTES-0.61.0.md § 2.8](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.61.0.md#28-a-handler-that-outlasts-message-handling-timeout-is-logged-foundation-postgresql-queue)

### 0.61.1 changes that compile and still bite ([RELEASE-NOTES-0.61.1.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.61.1.md))

- <a id="ess-143"></a>`ESS-143` The first start on 0.61.1 is refused under `essentials.schema.mode=validate`, naming the change `durable-subscriptions-fence-token` as not applied — it adds the nullable `fence_token` column to the durable subscriptions table; apply the script `emit` writes, then start; the fencing of exclusive subscriptions' resume-point saves takes full effect only once every instance runs 0.61.1 → [RELEASE-NOTES-0.61.1.md § 1](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.61.1.md#1-breaking--what-you-must-apply)
- <a id="ess-144"></a>`ESS-144` The first start on 0.61.1 with the shard-owned queue is refused under `essentials.schema.mode=validate`, reporting `engine-schema` as applied with other statements — it now also adds the nullable `last_error` column to both live tables; re-run `emit` and apply the script, then start → [RELEASE-NOTES-0.61.1.md § 1](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.61.1.md#1-breaking--what-you-must-apply)
- <a id="ess-145"></a>`ESS-145` Every resume-point save of an exclusive subscription refused with "was written by a newer fenced lock holder (stored fence token is newer than …)" and the stored resume point stops moving — the fenced-locks table was recreated, truncated, restored from an older backup or swapped, so new lock tokens are lower than the stored `durable_subscriptions.fence_token`; run `UPDATE durable_subscriptions SET fence_token = NULL` before the next save → [RELEASE-NOTES-0.61.1.md § 1](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.61.1.md#1-breaking--what-you-must-apply)
- <a id="ess-146"></a>`ESS-146` An ordered message that another node queues or resurrects (or SQL inserts) onto a classic `PostgresqlDurableQueues` queue that held no ordered message is delivered up to 1 s later — since 0.61.1 such a queue skips the ordered claim until its next check; restore the old behaviour with `essentials.durable-queues.ordered-claim-skip-recheck-interval=0` (`setOrderedClaimSkipRecheckInterval(Duration.ZERO)`) → [RELEASE-NOTES-0.61.1.md § 1.1](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/releases/RELEASE-NOTES-0.61.1.md#11-️-silent-behaviour-changes)

## Retired ids

A retired id keeps its line here, anchor included, so a citation of it still resolves: the old symptom, then
"retired:", why, and the id that replaced it, if any.

- <a id="ess-114"></a>`ESS-114` A `ViewEventProcessor` event neither in the view nor in its queue — retired: a failed handler that appended events or changed an aggregate is now queued in a `UnitOfWork` of its own once the subscription's `UnitOfWork` rolled back and the `SubscriptionErrorPolicy` has used up its retries (`PersistedEventHandler#handOffFailedEvent`), so the event is no longer lost under any policy; no replacement → [LLM-postgresql-event-store.md § ViewEventProcessor](LLM-postgresql-event-store.md#vieweventprocessor)
- <a id="ess-151"></a>`ESS-151` Events reach an inbox twice — retired: not a pitfall: `EventLogInboxProcessor` forwards exactly once; hand-rolled forwarding is covered in the porting guide; no replacement → [LLM-postgresql-event-log.md § Porting from the EventProcessor family](LLM-postgresql-event-log.md#porting-from-the-eventprocessor-family)
- <a id="ess-147"></a>`ESS-147` A rebuilt view keeps stale rows — retired: not a pitfall: rebuild hook semantics are documented in the porting guide; no replacement → [LLM-postgresql-event-log.md § Porting from the EventProcessor family](LLM-postgresql-event-log.md#porting-from-the-eventprocessor-family)
- <a id="ess-149"></a>`ESS-149` A subscription stalls on one event and never parks it, the handler having thrown an I/O-classified exception (SQLState `08*`, `SQLTransientConnectionException`) — retired: fixed in 0.62.0 before release: handler-thrown connection errors are now retried and parked; only a failure of the engine's own page connection or statements is retried indefinitely; no replacement → [LLM-postgresql-event-log.md § Gotchas](LLM-postgresql-event-log.md#gotchas)
- <a id="ess-150"></a>`ESS-150` Duplicate side effects after a restart — retired: not a pitfall: same at-least-once contract as the classic `EventProcessor`; no replacement → [LLM-postgresql-event-log.md § Porting from the EventProcessor family](LLM-postgresql-event-log.md#porting-from-the-eventprocessor-family)
