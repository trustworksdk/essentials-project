# Plan: moving the remaining `ThreadLocal`s to `ScopedValue`

Status: plan, not started. Branch of origin: `fix/graceful-queue-consumer-stop`, where `GracefulConsumerStop` already
moved its delivery marker from a `ThreadLocal` to a `ScopedValue` (`GracefulConsumerStop.deliveringFor`).

## Why

Essentials targets JDK 25, where `ScopedValue` is final (JEP 506). New code binds per-call context with a
`ScopedValue` (`CausationContext`, `AppendedEvents`, `PostgresqlEventStreamGapHandler`, `NetworkWaitBound`,
`GracefulConsumerStop`). A `ScopedValue` is bound for the dynamic extent of one call and unbound when the call
returns, on every path, so it cannot leak onto a pooled thread the way a missed `ThreadLocal.remove()` does. It is
immutable while bound, cheap on virtual threads, and inherited by `StructuredTaskScope` subtasks.

The catch decides every item below: a `ScopedValue` can only express **"bound for the duration of this call"**
(`ScopedValue.where(KEY, value).run(...)` / `.call(...)`). A `ThreadLocal` that is set in one method and read or
cleared in a later, unrelated call - a begin/commit pair, a Spring lifecycle callback pair, a scope left open between
two interceptor calls - has no lexical extent to bind to. Converting such a use means restructuring the code so the
work happens inside one call, which can change public API.

Also note: `ScopedValue.orElse(null)` throws a `NullPointerException`; use `isBound()` before `get()` to test for "not
bound" (this bit `GracefulConsumerStop`).

## Inventory

`ThreadLocalRandom` uses are out of scope (it is not thread-bound state). Four `ThreadLocal` fields remain in main
code:

| # | Where | What it holds | Bound how today | Fit |
|---|---|---|---|---|
| 1 | `foundation` `messaging/queue/micrometer/DurableQueuesMicrometerTracingInterceptor` | the `Observation.Scope` of the message being delivered | opened in `restoreTraceContext` on `GetNextMessageReadyForDelivery`, `GetQueuedMessage`, `GetDeadLetterMessage` and `HandleQueuedMessage`; closed only by the next `restoreTraceContext` on the same thread | Good, with a restructure (fixes a leak) |
| 2 | `postgresql-event-store` `interceptor/micrometer/MicrometerTracingEventStoreInterceptor` | same, for a `PersistedEvent` | `restoreTraceContext` (protected); every call site in the class is commented out, so only a subclass can open a scope | Good: the field is close to dead |
| 3 | `foundation` `startup/EssentialsRunReport` (`CURRENT`, a `Deque<Binding>`) | the run report bound to the refreshing thread, nested | `bindToCurrentThread()` returns an `AutoCloseable` `Binding`; `EssentialsRunReportPublisher` binds in `postProcessBeanFactory` and closes in a later Spring callback | Partial: library callers fit, the Spring publisher does not |
| 4 | `foundation` `transaction/jdbi/GenericHandleAwareUnitOfWorkFactory` (`unitOfWorks`), subclassed by `JdbiUnitOfWorkFactory` and `EventStoreManagedUnitOfWorkFactory` | the current `UnitOfWork` | `getOrCreateNewUnitOfWork()` sets it, `commit()`/`rollback()` remove it; `getCurrentUnitOfWork()` / `getRequiredUnitOfWork()` read it from anywhere below | Poor: begin/commit across calls is public API |

## Plan, in order of payoff and risk

### Step 1 - queue tracing interceptor (#1)

Today a scope opened for a fetched message stays open on the worker thread after its handler returns, until that
thread fetches again. An idle worker therefore keeps the last message's observation open and current, and anything
traced on that thread in between is attributed to it.

- Trace the handling as one call: in `intercept(HandleQueuedMessage, chain)`, build the receiver observation from the
  message's metadata and run `chain.proceed()` inside `observation.observe(...)` (Micrometer opens and closes the scope
  around the call). The fetch operations (`GetNextMessageReadyForDelivery`, `GetQueuedMessage`,
  `GetDeadLetterMessage`) record their own short observation, or none, and no longer leave a scope open.
- Delete the field and `closeAnyActiveObservationScope`. No `ScopedValue` is needed: the extent is the call.
- `restoreTraceContext` is `protected`: keep it, deprecated (`forRemoval`, per the "deprecate, never delete" rule),
  returning the message unchanged and documenting the new extent.
- Tests: a handler sees the message's trace context as current; after it returns nothing is current on that thread;
  a handler that throws still closes the observation (error recorded). Existing tracing tests keep passing.
- Release notes: behaviour change - the delivery span now ends when the handler returns.
- Note: Micrometer's own current-observation storage (`ObservationThreadLocalAccessor`) is still a `ThreadLocal`
  inside the library. That is outside Essentials; this step removes only our own field and the leak.

### Step 2 - event store tracing interceptor (#2)

- Same shape. With every call site commented out, either remove the dead code paths and deprecate
  `restoreTraceContext` (it then only starts and returns an observation the caller must close), or re-enable tracing
  per loaded event as a call-scoped `observe(...)` where an event is actually handled (an event processor's handler
  invocation is the natural extent, not the load). Decide with the owner of tracing; the recommendation is to
  deprecate here and trace at the processor's handler call.
- Tests as step 1.

### Step 3 - run report binding (#3)

- Add a call-scoped API: `EssentialsRunReport.runBound(Runnable)` / `callBound(Callable)` binding the report with a
  `ScopedValue` for the extent of the call (nesting comes for free: an inner `where` shadows the outer one).
  `addToCurrent(...)` reads the `ScopedValue` first, then the existing `ThreadLocal` stack, then the run-report
  fallback.
- Move every caller that brackets a block (tests, tools) to the new API.
- The Spring publisher cannot use it: Spring calls `postProcessBeanFactory` and the later callback separately, and
  nothing in Essentials wraps the context refresh. Keep `bindToCurrentThread()` for it (not deprecated) and say so in
  its javadoc, unless a wrapping point is found (for example `SpringApplication` run listeners or an
  `ApplicationContextInitializer` that controls the refresh) - investigate before deciding.
- Result: the `ThreadLocal` stays for one documented case; everything else is scoped.

### Step 4 - unit of work factory (#4): do not convert now

- The current `UnitOfWork` is begun and ended across calls through public API (`getOrCreateNewUnitOfWork()`, then
  `commit()`/`rollback()` on the returned object), and read from anywhere below through `getCurrentUnitOfWork()`. The
  Spring variants keep theirs in Spring's `TransactionSynchronizationManager`, itself `ThreadLocal`-based, and must stay
  in step with it. A `ScopedValue` can only carry the callback form (`withUnitOfWork(...)` /
  `usingUnitOfWork(...)`), so moving the store would split one concept over two mechanisms, or break the manual form.
- Recommendation: keep the `ThreadLocal` here. Revisit at the next major only together with a decision to make the
  callback form the only way to run a unit of work; that is a breaking change of a central API (CLAUDE.md "Stable
  central APIs") and needs its own design note.
- Small, safe hardening meanwhile (optional): make sure every path that ends a unit of work calls `remove()` (it does
  today in `commit`/`rollback`), and add a test that a failed `start()` leaves nothing bound.

## Guard against regressions

Add an ArchUnit rule (in `foundation-test` beside `EssentialsConstructionRules`, or a new `EssentialsThreadStateRules`)
that fails on a new `java.lang.ThreadLocal` field in main code, with a frozen allow-list of the remaining cases (#3's
publisher path and #4) so they are visible and cannot grow silently. `ThreadLocalRandom` is allowed.

## Per step

- One commit per step, each with its tests and, where behaviour changes (step 1, possibly 2), an entry in
  `docs/releases/NEXT_VERSION_RELEASE.md`.
- No hot-path cost: steps 1 and 2 replace a `ThreadLocal` get/set with Micrometer's own scope handling, which they
  already used; measure the queue delivery path once with the existing queue benchmarks (`-Dbenchmark.run=true`) after
  step 1.
- Update the `CLAUDE.md` of each touched module and, for consumer-visible behaviour (tracing spans), the matching
  `LLM/LLM-*.md` with a plugin version bump.
