# Durable Workflows

**Status:** phases 0-11 of the implementation plan and the rewrite step of example E3 are built, on branch
`design/durable-workflows`. The modules are not released: `skipPublishing` keeps them off Maven Central until the event
log leaves preview (plan decision P4). The text up to *Open questions* began as the proposal of
2026-12-07; where a later *Settled in phase N* or *Settled for ...* section differs from it, the *Settled* section wins.
What is done and what remains for the release is in the implementation plan,
[`../archive/durable-workflows-implementation-plan.md`](../archive/durable-workflows-implementation-plan.md).

Scoped to a new module, `components/durable-workflows`, plus its Spring Boot starter. It builds on
`postgresql-event-log` (history), `foundation` (durable queues, unit of work, `@MessageHandler`, causation) and
`eventsourced-aggregates` (the `Decider` shape). It changes none of them. If a gap turns up, it is raised as a
separate, additive change to the owning module.

## Why

Users keep asking for a structured way to write longer-running business processes in Essentials: "reserve stock,
charge the card, wait up to three days for the warehouse, ship, refund if anything fails". They want such a process
to be:

- **atomic**: every step of the process is recorded together with the scheduling of the next step, or not at all
- **resumable**: a crash, a deploy or a downstream outage pauses the process; it never loses or repeats the process's
  own progress
- **dry-runnable**: they can see what the process would do without it doing anything

Today they build this by hand from an event-sourced aggregate (the process state), an `EventLogReactor` or inbox
processor (the reaction), `DurableQueues` (retries, delays) and a scheduler (timeouts). Every team builds it slightly
differently, and none of them gets visibility, versioning or a dry-run.

The model they point at is Temporal. What they do not want is Temporal's central server: another clustered system to
run, upgrade and secure, with its own database, beside the PostgreSQL database they already run.

## Decided

Decided with the maintainers on 2026-12-07.

| # | Decision | Why |
|---|---|---|
| D1 | **The core is a pure Decider; a step DSL compiles onto it.** No Temporal-style deterministic replay of arbitrary Java code. | A pure `decide`/`evolve` has no determinism trap, is trivially unit-testable, and makes a dry-run cheap. Linear "step after step" code is still offered, as a thin layer whose determinism surface is the code *between* named steps only |
| D2 | **Dry-run means a shadow run**: the workflow runs with stubbed or recorded activities and persists nothing. | It is what users ask for. Plan previews and replay checks against production history are possible later on the same machinery (see *Later*) but are not in scope |
| D3 | **Built on the event-log engine (`postgresql-event-log`)**, not the classic event store. | Building it twice is the alternative. The consequence: durable workflows ship no earlier than the event log leaves preview |
| D4 | **Versions are explicit and strict** (decided 2026-12-09). Any change to a definition's steps, step ids, request or result types, or branching is a new version. Versions run side by side, each instance runs the version it started on, and an explicit upgrade moves a running instance to a newer version. | A version number must say exactly which code an instance runs. "Compatible edits within a version" made that unanswerable, and left long-running instances with no way forward except waiting them out |
| D5 | **The step DSL keeps the replay style** (decided 2026-12-09): the engine calls `run` again from the top on every transition. A declarative flow builder was considered and rejected (see *The step DSL*). | Ordinary Java control flow (`if`, loops, `try`) for branching, which a builder turns into a graph API |

## The server is the database

A Temporal cluster provides a handful of services. Essentials already has each of them inside the application's own
PostgreSQL database:

| What Temporal's server does | What Essentials uses instead |
|---|---|
| Workflow history | One event-log stream per workflow instance |
| Task queues and workers | `DurableQueues` with competing consumers on every instance |
| Activity retries with backoff | The workflow's own retry schedule, delivered with `queueMessage(queue, message, deliveryDelay)` |
| Durable timers | A queue message with a delivery delay |
| Only one transition of an instance at a time | Optimistic append: `appendToStream` with the expected event order, retried on `OptimisticAppendToStreamException` |
| Atomic "record result, schedule next task" | One unit of work: the event append, the enqueue and the queue acknowledgement commit together |
| Visibility | An `EventLogViewProcessor` maintaining an instances table, served through the admin API and admin UI |

The last-but-one row is where this design is *stronger* than Temporal. A Temporal worker's side effects and Temporal's
history are two systems, so an activity that writes to the application's database and then reports completion is a
dual write. Here they are one database. An activity whose effect is a write to the same database can
commit that write, the workflow history and the scheduling of the next step in a single transaction. That is
exactly-once, not at-least-once, for in-database effects.

What makes the atomicity possible, and is already true today:

- `EventLogEventStore` appends inside the current `UnitOfWork`.
- `queueMessage` called inside a `UnitOfWork` joins it (the Outbox relies on this).
- Since 0.60.1 a durable-queue handler's writes and the message's acknowledgement commit in the handler's
  transaction (`LLM-postgresql-queue.md` § Transactions).

## Non-goals

- **Cross-service orchestration.** Queues and leases are intra-service (the same rule as FencedLock, queues, Inbox and
  Outbox). A workflow lives in one service. It talks to other services through activities that use the Outbox, and
  their replies come back through an Inbox as signals. One workflow cluster serving many services, as Temporal does,
  is out of scope.
- **Polyglot workers.** Activities are JVM code in the same application.
- **Temporal API compatibility.** The concepts carry over; the API does not try to.
- **Very high throughput of short workflows.** Every transition is a transaction on the application's PostgreSQL. That
  is plenty for business processes (thousands of transitions per second on ordinary hardware, to be measured), and
  the wrong tool for millions of tiny workflows per second.
- **The classic event store.** See D3.

## Concepts

| Term | Meaning |
|---|---|
| **Workflow type** | A named definition, e.g. `OrderFulfilment`. Has one or more **versions** registered side by side (D4) |
| **Workflow instance** | One run, identified by a caller-chosen `WorkflowId` (usually a business key). Runs the version it started on until explicitly upgraded |
| **History** | The instance's event-log stream: every fact the workflow has observed and every effect it has issued |
| **Fact** | Something that happened *to* the workflow: started, activity completed or failed, timer fired, signal received, cancel requested |
| **Effect** | Something the workflow *asks for*: schedule an activity, start a timer, complete, fail, compensate |
| **Activity** | The only way a workflow does work. A definition is pure and may not touch the world, so every side effect (a call to another system, a write to the database) is an activity, run by the engine outside the definition, with retries. See *Activities* for the two kinds |
| **Step** | One point in a definition where the workflow waits for something: an activity's result, a timer or a signal |
| **Step id** | The name the workflow author gives a step, e.g. `"reserve"`. Written in the definition, unique within an instance, recorded in the history. It names *this use* of an activity in *this* workflow, not the activity itself, and is part of the version's contract |
| **Activity type** | The stable name of an activity implementation, e.g. `@WorkflowActivity("Inventory.Reserve")`. Recorded in the history instead of a class name, so renaming the class does not break running instances |
| **Transition** | One atomic transaction: append a fact, run `decide`, append the resulting effects, enqueue the work they ask for |

The three identifiers in one line: `ctx.step("reserve", new ReserveStock(lines), …)` schedules **step** `"reserve"`
with a request of type `ReserveStock`, which the engine routes to the **activity type** `Inventory.Reserve`, the one
activity registered for that request type. Two workflows (or one workflow twice, as `"reserve"` and `"reserve-backorder"`)
can use the same activity type under different step ids.

## The core: a workflow is a Decider

The engine's API is deliberately close to `eventsourced-aggregates`' typed `Decider` (`handle(command, state)`,
`applyEvent(event, state)`, `isFinal(state)`), with facts playing the role of commands:

```java
public interface WorkflowDefinition<INPUT, STATE> {
    WorkflowType type();                       // name + version

    STATE initialState(INPUT input);

    /** Fold a fact into the state. Pure. {@code at} is the transition's timestamp (G8). */
    STATE evolve(STATE state, Fact fact, Instant at);

    /** Given the state after a fact, what should happen next. Pure. */
    List<Effect> decide(STATE state, Fact fact, Instant at);
}
```

Facts and effects are engine types (sealed interfaces). The application supplies the activity requests and results,
signal payloads, the state and the workflow's own result:

```java
sealed interface Fact {
    record Started(Object input)                                   implements Fact {}
    record ActivityCompleted(StepId step, Object result)           implements Fact {}
    record ActivityFailed(StepId step, Failure failure)            implements Fact {}   // retries exhausted
    record TimerFired(TimerId timer)                               implements Fact {}
    record SignalReceived(Object signal)                           implements Fact {}
    record CancelRequested(String reason)                          implements Fact {}
}

sealed interface Effect {
    record ScheduleActivity(StepId step, Object request, ActivityOptions options) implements Effect {}
    record StartTimer(TimerId timer, Duration after)               implements Effect {}
    record CancelTimer(TimerId timer)                              implements Effect {}
    record Complete(Object result)                                 implements Effect {}
    record Fail(String reason)                                     implements Effect {}
}
```

An example: reserve stock, then charge, then wait for the warehouse for up to three days.

```java
public final class OrderFulfilment implements WorkflowDefinition<PlaceOrder, Fulfilment> {
    public WorkflowType type() { return WorkflowType.of("OrderFulfilment", 1); }

    public Fulfilment initialState(PlaceOrder input) { return Fulfilment.from(input); }

    public Fulfilment evolve(Fulfilment s, Fact fact, Instant at) {
        return switch (fact) {
            case ActivityCompleted(var step, StockReserved r) -> s.withReservation(r);
            case ActivityCompleted(var step, PaymentCaptured p) -> s.withPayment(p);
            case SignalReceived(Packed p)                       -> s.packed();
            default                                             -> s;
        };
    }

    public List<Effect> decide(Fulfilment s, Fact fact, Instant at) {
        return switch (fact) {
            case Started _                                       -> List.of(schedule("reserve", new ReserveStock(s.lines())));
            case ActivityCompleted(var step, StockReserved _)    -> List.of(schedule("charge", new CapturePayment(s.total())));
            case ActivityCompleted(var step, PaymentCaptured _)  -> List.of(new StartTimer(TimerId.of("warehouse"), Duration.ofDays(3)));
            case SignalReceived(Packed _)                        -> List.of(new CancelTimer(TimerId.of("warehouse")), new Complete(s.summary()));
            case TimerFired _, ActivityFailed _                  -> List.of(schedule("refund", new Refund(s.payment())), new Fail("not fulfilled"));
            default                                              -> List.of();
        };
    }
}
```

Rules the engine enforces:

- **Step ids are stable keys, not positions.** An effect that schedules a step id already in the history is a no-op
  when the request is equal, and a *divergence* (see *Versioning*) when it differs. This is what makes `decide`
  safe to run again after a crash: re-issuing an effect never repeats work.
- **`decide` and `evolve` must be pure.** They receive time only through the fact (each fact carries the
  timestamp of its transition), never through a clock call. The definition is unit-tested like any Decider: given
  facts, expect effects.
- **Terminal states.** After `Complete` or `Fail` the instance accepts no more facts except reads. Late activity
  results and timers are recorded as ignored. Of the answers given through `completeActivity` or `failActivity` to one
  attempt only the first ignored one is recorded (G105).

### Where step ids come from

A step id is a string the workflow author writes in the definition: the first argument of `schedule(...)` in the
Decider form, of `ctx.step(...)`, `ctx.awaitSignal(...)` and `ctx.sleep(...)` in the DSL. It is not derived from the
activity type, the request class or the position in the code. Each kind of step id comes from one place:

| Step id | Comes from |
|---|---|
| `"reserve"` | Written by the author |
| `"apply#chunk-0042"` | Derived by `ctx.forEachChunk("apply", …)` from the author's id and the chunk number |
| `"reserve#compensate"` | Derived by the engine for a step's compensation |
| `"reserve"` attempt 3 | Not a new id: retries are attempts of the same step, numbered in the history |

A step id must be unique within an instance and deterministic: computed from the input and earlier results only, never
from a clock or a random number. The engine uses it as the key for everything about the step:

- the history events (`ActivityScheduled`, `ActivityCompleted`, …)
- the `RunActivity` and `FireTimer` queue messages
- the activity's idempotency key
- the admin timeline

Because running instances and in-flight queue messages refer to steps by id, step ids are part of a version's contract:
renaming one is a new version, and moving a running instance across the rename is an upgrade with a step-id map (see
*Versioning*).

### Why facts and effects are engine types

An alternative is to let the definition's own domain events be the history, as in an aggregate. It was rejected for
the core: the engine has to understand the history to schedule, retry, time out and display it, and it cannot do that
with arbitrary event types. Domain events still have a place: an activity can append domain events to the
application's own aggregates, and the workflow can be started by, or receive signals from, an event reaction.

## The step DSL

Most processes are linear with a few branches, and the Decider form makes the author write a state machine by hand.
The DSL lets them write the process as one method, `run`.

**Read this first: nobody calls `run` once and waits for it.** `run` is not executed as a long-lived call that blocks
for three days. It is the *definition* of the process, and the **engine** calls it again, from the top, on every
transition: once when the workflow starts, and once each time an activity completes, a timer fires or a signal
arrives. Each call is short (microseconds) and ends in one of two ways:

- **It reaches a step that has no result yet.** The `ctx` call records "schedule this" and ends the call by throwing an
  engine-owned suspension. The engine catches it, persists the scheduled work, and the call is over. No thread waits.
- **Every step it waits for already has a result.** Then `run` returns normally, and its return value becomes the
  workflow's `Complete` effect. This is the only way `run` ever "completes", and it happens on the last transition. When
  a parallel step the run did not wait for is still open, `Complete` waits for it (G157): `run` then returns the same
  value on each transition until the last such step has completed or failed.

So the code reads like a blocking program, but executes as a series of short replays, each one getting one step
further because the history holds one more result. `StepWorkflow` is a `WorkflowDefinition` whose `decide` is "replay
`run` against the history", nothing more.

```java
public final class OrderFulfilmentFlow extends StepWorkflow<PlaceOrder, FulfilmentSummary> {
    public WorkflowType type() { return WorkflowType.of("OrderFulfilment", 2); }

    @Override   // called by the engine on every transition, never by application code
    protected FulfilmentSummary run(PlaceOrder order, StepContext ctx) {
        StockReserved reservation = ctx.step("reserve", new ReserveStock(order.lines()), StockReserved.class,
                                             r -> new ReleaseStock(r.reservationId()));      // compensation

        PaymentCaptured payment = ctx.step("charge", new CapturePayment(order.total()), PaymentCaptured.class,
                                           p -> new Refund(p.paymentId()));                  // compensation

        Optional<Packed> packed = ctx.awaitSignal("packed", Packed.class, Duration.ofDays(3));
        if (packed.isEmpty()) {
            throw ctx.failAndCompensate("warehouse did not pack within 3 days");
        }
        return new FulfilmentSummary(reservation, payment, packed.get());
    }
}
```

The same order, transition by transition:

| # | Triggered by (fact appended) | What the engine's call of `run` does | Effects persisted |
|---|---|---|---|
| 1 | `start(...)` → `Started` | `"reserve"` has no result → suspend | `ScheduleActivity("reserve", ReserveStock)` |
| 2 | `ActivityCompleted("reserve")` | `"reserve"` returns the recorded `StockReserved`; `"charge"` has no result → suspend | `ScheduleActivity("charge", CapturePayment)` |
| 3 | `ActivityCompleted("charge")` | `"reserve"`, `"charge"` return recorded results; `"packed"` has no signal → suspend | `StartTimer("packed", 3 days)` |
| 4a | `SignalReceived(Packed)` | all three return recorded values; `run` **returns** | `CancelTimer("packed")`, `Complete(summary)` |
| 4b | `TimerFired("packed")` instead | `awaitSignal` returns empty; `failAndCompensate` | `ScheduleActivity("charge#compensate", Refund)`, `ScheduleActivity("reserve#compensate", ReleaseStock)`, then `Fail` once both complete |

**How it maps onto the core.** `StepWorkflow` implements `WorkflowDefinition`. Its state is the journal: the facts
received so far, indexed by step id. Its `decide` runs `run(...)` from the top against that journal:

- `ctx.step(id, …)` returns the journalled result when step `id` has completed.
- Otherwise it records a `ScheduleActivity` effect and suspends the run.
- `awaitSignal(id, …)` and `sleep(id, …)` do the same with signals and timers. Every suspension point takes a step id,
  so every point the history refers to has a stable name (see *Versioning*).
- `decide` returns the effects collected up to the first suspension.

There are no continuations, threads or bytecode tricks; the method is simply run again on every transition.
Its cost is linear in the number of completed steps and bounded by a configurable maximum history length (see *History
length*).

**Alternative considered: a declarative flow builder** (`flow().step("reserve", …).then("charge", …).awaitSignal(…)`),
which separates definition from execution visibly. Rejected for the core DSL (D5): every branch, loop and
`try`/`catch` becomes a builder construct (`.when(...)`, `.forEach(...)`, `.onFailure(...)`), and a step's result is
only available inside lambdas passed further down the chain, so a five-step flow with two branches becomes a nested
graph. Replay keeps plain Java for that. A builder remains possible later on the same core, since both compile to a
`WorkflowDefinition`; the plan preview in *Later* would be its main gain.

**The determinism surface.** Only the code *between* steps must be deterministic. Inside `run`:

- Read time with `ctx.now()`. It returns the timestamp of the newest fact the run has consumed at that point (G21), so a line sees the same value on every re-run.
- Use `ctx.random()` for randomness and `ctx.uuid()` for ids. Both are seeded by the workflow id and the step count.
- Do not call services, repositories or `Instant.now()` directly. Side effects belong in steps.

### How much of that can be enforced

Java offers no way to prove a method pure. No layer below makes it impossible to break the rule, and the documentation
must not claim otherwise. What the design does is close the easy paths and catch the rest early. Four layers, from
strongest to weakest:

1. **The definition has nothing to call (enforced at registration, always on).** A workflow definition cannot reach
   a service if it holds no reference to one. Registration refuses a definition class that has:
   - an instance field that is not `final`
   - a field whose type is not an allowed value type (primitives, `String`, enums, records of allowed types, the
     `types` module's single-value types, `Duration`, immutable collections of those)
   - a constructor with parameters other than such values

   In Spring, this means a definition cannot be a bean with injected dependencies. The starter registers definitions
   by class and instantiates them itself. This closes the common path: `@Autowired` repositories and services. It
   cannot close static access (a static singleton, `Instant.now()`, `UUID.randomUUID()`, `ThreadLocalRandom`). Layers 2
   and 3 are for those.
2. **A static rule (opt-in, in the application's tests).** `DurableWorkflowRules`, in `foundation-test` next to the
   existing `EssentialsSchemaRules`, is an ArchUnit rule set. Classes implementing `WorkflowDefinition` or extending
   `StepWorkflow`, and their nested classes and lambdas, must not access:
   - clocks and time sources: `Instant.now`, `LocalDate(Time).now`, `Clock`, `System.currentTimeMillis`, `System.nanoTime`
   - randomness: `Random`, `UUID.randomUUID`, `ThreadLocalRandom`, `SecureRandom`
   - concurrency: `Thread`, executors, `CompletableFuture`
   - I/O: `java.io`, `java.nio`, `java.net`, JDBC, JDBI
   - Essentials persistence: `EventStore`, repositories, `DurableQueues`, `UnitOfWorkFactory`, `CommandBus`
   - Spring's `ApplicationContext`

   ArchUnit sees direct calls in the definition's own bytecode, and only one level deep. A call through a
   helper class outside the definition is not seen unless the helper is also covered.
3. **A double run (always in tests and shadow runs; opt-in in production).** In test mode and every shadow run, the
   engine runs `decide` twice per transition on two independently folded states. It fails the transition if the two
   effect lists differ. This catches non-determinism wherever it hides (helpers, libraries, hash-ordering of
   collections), *as long as a test exercises that path*. In production it can be turned on per workflow type with
   `essentials.workflows.verify-determinism=<WorkflowName>` (`*` for every type), at the cost of a second `decide`.
4. **Divergence in production (always on).** A re-run that asks for a different step at a position the history has
   already recorded, or with a different request, appends `WorkflowDiverged` and stops the instance. Non-determinism
   that slipped through the other three layers therefore stops one instance visibly. It never silently corrupts the
   instance's state.

What remains unenforceable is a hidden side effect that does not change the effect list: for example, a static helper
that sends an e-mail from inside `run` on every re-run. Layers 2 and 3 make this unlikely; nothing makes it
impossible. It needs an ESS trap entry and a clear line in the documentation. The Decider form has the same rule and
the same four layers. Because a definition's methods are short and are given only the state and the fact, it
needs them less.

**Parallel steps.** `ctx.async(id, request)` schedules without suspending and returns a handle.
`ctx.all(handles...)` and `ctx.any(handles...)` suspend until the handles complete. Every step scheduled before the
first suspension goes out in one transition. Both `ctx.async` and `ctx.forEachChunk` take an optional compensation as
their last argument. A run that returns completes only once every parallel step it scheduled has completed or failed,
awaited or not; `ctx.continueAsNew` does not wait for them (G157).

**Suspension mechanics.** Suspension is signalled by an engine-owned `Throwable` that extends `Error`, so ordinary
`catch (Exception e)` blocks in `run` do not swallow it. A `catch (Throwable t)` would, so the DSL's runner detects a
run that returned or threw something else after a suspension was requested, and fails the transition with a message
naming the step. This needs to be an ESS trap entry once built.

**Compensation (saga).** The optional last argument of `ctx.step`, `ctx.async` and `ctx.forEachChunk` (one undo per
chunk) registers an undo activity for that step once it has completed, for a parallel step whether or not the run
awaited it. `ctx.failAndCompensate`, a `CancelRequested` fact, or an exhausted step with no handler schedules the
registered compensations in reverse completion order, each with its own step id (`<step>#compensate`) and retries, then
fails the instance once every compensation has closed and no step the run had scheduled is still open: after a failure
that can only be a parallel step, after a cancel also the `ctx.step` the run was waiting for (G46, G53). A parallel step
without a compensation is waited for but not undone. In the core, compensation is just more effects; the DSL bookkeeps
it.

## Execution

### Storage

- **One event-log aggregate type per workflow type**, named `wf_<type name>` (validated with
  `PostgresqlUtil.checkIsValidTableOrColumnName`). The aggregate id is the `WorkflowId`. A type of its own keeps each
  workflow type's tables, event-type indexes and subscriptions separate. The version is not part of the aggregate
  type, so all versions of a type share one stream space.
- **Event payloads are the engine's records** (`WorkflowStarted`, `ActivityScheduled`, `ActivityAttemptFailed`,
  `ActivityCompleted`, `ActivityFailed`, `TimerStarted`, `TimerFired`, `TimerCancelled`, `SignalReceived`,
  `CancelRequested`, `WorkflowUpgraded`, `WorkflowCompleted`, `WorkflowFailed`, `WorkflowDiverged`, and, settled in
  phase 0, `ActivityStarted`, `WorkflowTerminated` and `WorkflowContinuedAsNew`). Application payloads inside them
  (activity requests and results, signals, input, result) are stored as JSON through `EssentialsObjectMappers`. That
  makes them part of the JSON contract like any event payload, including the Jackson 3 constructor parameter
  name rule.
- **Schema** comes from the event log's own `EventLogSchemaContributor` when the module registers the aggregate types,
  plus a `DurableWorkflowsSchemaContributor` for the visibility table (*Visibility*). No DDL elsewhere.

### Queues

One durable queue per workflow type, `wf:<type name>`, carries three message kinds, all plain `Message`s (not
`OrderedMessage`s, decision G26) with the instance's `workflowId` and the `historyOrder` of the entry that queued them
in the message metadata:

| Message | Sent by | Consumer does |
|---|---|---|
| `RunActivity(workflowId, generation, stepId, attempt)` | a transition that scheduled an activity, or a failed attempt with retries left (with the backoff as `deliveryDelay`) | runs the activity, then a transition with its outcome; ignored when the attempt is no longer current |
| `FireTimer(workflowId, generation, timerId, dueAt)` | a transition that started a timer, with `deliveryDelay` = the timer's duration | a transition with `TimerFired`, unless the history no longer shows that timer pending with that `dueAt` (G27) |
| `Resume(workflowId, generation)` | an operator retry or a divergence resolution | queues a `RunActivity` per open step and a `FireTimer` per pending timer (G30) |

| Metadata key | Value |
|---|---|
| `workflowId` | the instance's workflow id, for observability and dead-letter grouping |
| `historyOrder` | the message's position: the size of the history after the entry that queued it |

The messages are not ordered by key on purpose: both queue engines deliver an ordered key strictly in order, so a
timer's delayed message, a cancelled timer's too, would hold back every later message of its instance until it was due.
Correctness does not depend on delivery order: two messages of the same instance handled at once are serialised by the
instance-head lock and the optimistic append (G25). The plain `PostgresqlDurableQueues` and the shard-owned engine both
work.

### A transition

A transition is one unit of work:

1. Load the instance's history from the event log (or from a snapshot plus the tail; see *History length*).
2. Fold it with `evolve` to the current state. Note its highest event order `n`.
3. Append the new fact with expected event order `n`.
4. Run `decide(state, fact)`. Drop effects already in the history (same step id, equal request). Turn a conflicting
   one into a `WorkflowDiverged` fact instead.
5. Append the effects' events.
6. Enqueue a `RunActivity` per scheduled activity and a `FireTimer` per started timer, in the same unit of work.
7. When run from a queue handler, the message's acknowledgement commits in the same transaction (the 0.60.1 queue
   behaviour).

If any step fails, nothing of the transition is visible: no fact, no effect, no enqueued message, and the triggering
queue message is redelivered. An `OptimisticAppendToStreamException` at step 3 or 5 means another transition of the
same instance committed first. The transition is retried from step 1 a bounded number of times in the same
handler call, then left to queue redelivery.

### Activities

**What they are for.** A workflow definition is pure: it decides *what* should happen, and cannot do anything itself.
An activity is where the doing happens. Every interaction with the world goes through one: charging a card, calling
a warehouse API, sending an e-mail, but also writing to the application's own aggregates and tables. The engine runs
the activity outside the definition, records its result in the history, retries it when it fails, and hands the
result back to the definition as a fact.

There are two kinds, and the difference is whether the activity's effect can be part of the transition's transaction:

| Kind | Effect | Runs | Guarantee |
|---|---|---|---|
| **External** (the default) | Outside the application's database: another service, a payment provider, e-mail, a file store | With no transaction or connection held (see *Long-running work*) | **At least once.** A crash after the call and before its result commits runs it again, so it must be idempotent |
| **Transactional** (`transactional = true`) | Only the application's own database, through the current `UnitOfWork` | Inside the transition's transaction | **Exactly once.** The write, the history and the next step commit together or not at all |

**Identity.** An activity implementation is registered under a stable **activity type** name and declares one request
type. The definition never names the activity: it schedules a step id with a request, and the engine routes the
request type to the single activity registered for it (registration refuses two activities for one request type). The
history records the step id and the activity type name, never a class name.

```java
@WorkflowActivity("Inventory.Reserve")          // activity type: stable, persisted
public final class ReserveStockActivity implements Activity<ReserveStock, StockReserved> {   // request → result
    public StockReserved execute(ReserveStock request, ActivityContext ctx) {
        return inventory.reserve(request.lines(), ctx.idempotencyKey());
    }
}
```

`ctx.step("reserve", new ReserveStock(...), …)` in the flow above runs this class: step id `"reserve"` (from the
definition), activity type `Inventory.Reserve` (from the annotation), chosen because the request is a `ReserveStock`.

- **Idempotency key.** `ctx.idempotencyKey()` is `<type name>:<workflowId>:<stepId>`, the same on every attempt.
  After a `continueAsNew` the workflow id is followed by the generation (`<workflowId>~<n>`), so the next generation's
  step of the same id is new work with a key of its own; so is the same step of another workflow type started with the
  same id. A `%` or `:` in one of the three parts is escaped, so ids that hold a `:` cannot give two steps one key. The
  type's version is not in the key, so an upgrade does not change it (G78). An external activity passes it on to the system it calls. This is the one thing the engine cannot do for the user: an external activity is
  run **at least once**. The documentation must say this in plain words, because "atomic workflows" will otherwise be
  read as "exactly-once side effects".
- **Exactly once for in-database effects.** A transactional activity writes through the current `UnitOfWork` (an
  aggregate command, a document write), so its write commits in the transition's transaction. It must not call out:
  a call to another system from inside it would be repeated whenever the transaction rolls back.
- **Retries belong to the workflow, not the queue.** `ActivityOptions` carries a `RetrySchedule` (initial delay,
  multiplier, max delay, max attempts, non-retryable exception types) and an attempt timeout. On a failed attempt the
  consumer's transaction appends `ActivityAttemptFailed` (so every attempt is visible in the history) and enqueues the
  next `RunActivity` with the backoff as its delivery delay. The queue message itself is acknowledged. The queue's
  own `RedeliveryPolicy` is left for engine-level failures (database unavailable, serialisation), where the engine
  does not get as far as recording anything. After the last attempt the transition appends `ActivityFailed` and runs
  `decide`. The queue's built-in permanent-error list (the one that dead-letters an `IllegalArgumentException`
  on first delivery) does not apply to an activity's own exceptions, because the engine catches them; only the
  `RetrySchedule`'s non-retryable types stop retries early.
- **Non-transactional activities never run inside a transaction.** How they are run without holding a connection is
  the next section.

### Long-running work without exhausting the database

The rule: **no database connection or transaction is held while an activity's own work runs, and none is held while a
workflow waits.** A workflow can run for weeks and an activity for hours without holding a pooled connection or a
lock, and without depending on the queue's `messageHandlingTimeout`.

Waiting costs nothing beyond rows. A workflow waiting for a timer or a signal is a stream plus, for a timer, one queue
row with a future delivery time. No thread, connection or lock is held between transitions. A million workflows
waiting for a T+2 settlement cost a million queue rows and nothing else.

Activities run in three short transactions. The pattern is the lease-and-fencing-token model that the event log
already uses for its subscriptions, applied to one activity attempt:

1. **Claim (short transaction, in the queue handler).** The `RunActivity` handler appends
   `ActivityStarted(step, attempt, worker, leaseUntil)` with the expected event order. In the same transaction it
   enqueues a `FireTimer` for the heartbeat deadline, and the message is acknowledged. That handler transaction then
   commits, and the connection goes back to the pool.
2. **Run (no transaction).** The handler has handed the activity to the activity executor, a bounded pool of
   virtual threads with a per-activity-type concurrency limit (`maxConcurrent`, default 16). It runs there with no
   connection held. If it needs the database it opens its own short units of work, as any application code does.
3. **Heartbeat (short transactions, as needed).** `ctx.heartbeat(details)` extends the lease. It updates a row in a
   small `wf_activity_leases` table, not the history, so heartbeats do not grow the stream, and it stores an optional
   **progress checkpoint** (`details`, JSON). A retried attempt starts with `ctx.lastCheckpoint()`, so a file
   parse can resume at the last committed line instead of line one. Heartbeats are throttled: at most one write per
   `heartbeatInterval` (default leaseDuration / 3) per attempt, however often the activity calls it.
4. **Complete (short transaction).** The result is recorded by a normal transition: `ActivityCompleted(step, attempt,
   result)`, then `decide`, the next effects and enqueues. The attempt number is the **fencing token**. A result whose
   attempt is no longer the current one is a late zombie whose lease expired and was retried. It is recorded as
   ignored and never applied. The same check covers asynchronous completion (below).

If the worker dies or stalls, the heartbeat-deadline `FireTimer` comes due. Its transition checks the lease table:

- **The lease was renewed:** the transition re-arms the timer for the new deadline. It is one queue row per attempt, moved
  forward lazily, never one per heartbeat.
- **The lease ran out:** the transition appends `ActivityAttemptFailed(timeout)` and schedules the next attempt under
  the `RetrySchedule`.

The activity code itself sees the loss through `ctx.heartbeat()`, which throws `ActivityLeaseLostException` once
another attempt has started. A well-behaved activity stops at its next heartbeat; a badly behaved one is fenced out at
completion.

**Asynchronous completion.** An activity that hands work to an external system and gets the answer later by webhook
returns `ActivityResult.pending()` from step 2. No thread waits. The answer arrives through
`DurableWorkflows.completeActivity(token, result)`, where `token` is the attempt's `ActivityToken` (`ctx.token()`, carried
by the webhook as a string; G105), typically from a webhook controller or an
Inbox handler, and is a normal transition with the same fencing. The attempt's `startToCloseTimeout` still bounds
the wait, through the same timer. The token's ids are usually guessable business keys, so an unsigned token can be
forged by anyone who can reach the webhook. With `setActivityTokenKeys` the engine hands out HMAC-signed tokens and
accepts nothing else (G111-G113), which makes a guessed token useless; a webhook reachable from outside should still
authenticate its caller, since signing proves where the token came from, not who is calling.

**Protecting the pool.** Three settings protect the database.

| Setting | Default | Protects against |
|---|---|---|
| `maxConcurrent` per activity type | 16 | A fan-out of 10 000 steps opening 10 000 connections, or flooding a downstream system |
| Number of transition consumers per workflow type (queue consumer threads) | 4 | Transitions competing with the application's own traffic. Each holds a connection only for its short transaction |
| `maxScheduledPerTransition` | 1 000 | One `decide` enqueueing an unbounded fan-out in a single transaction. Larger fan-outs go in batches (below) |

The steady-state connection use of the engine is therefore bounded by the transition consumers plus the heartbeat
and claim transactions in flight, regardless of how many workflows exist or how long their activities run.

### Large data and large fan-outs

- **Payloads go by reference.** An activity request or result above `maxPayloadBytes` (default 256 KiB) is refused at
  the transition. The history is read on every transition and must stay small. A large input (an uploaded file) is
  stored before the workflow starts, or by its first activity, in a table or object store the application owns. The
  workflow carries a reference with an id, a size and a checksum. Intermediate data (parsed lines, generated commands,
  projected balances) goes in staging tables keyed by workflow id, written by activities. The workflow carries counts
  and totals, never rows.
- **Fan-out in chunks.** One step per chunk, not per item: `apply#chunk-0042` applies items 42 000-42 999 from the
  staging table. `ctx.forEachChunk(id, totalItems, chunkSize, maxParallel, chunk -> request)` schedules at most
  `maxParallel` chunks at a time and the next ones as earlier ones complete. A million items in chunks of 1 000 is
  1 000 steps, well inside the history limit, without one row per item in the history.
- **Child workflows** (see *Later*) are the answer when each item is a process of its own with waits and retries,
  rather than a unit of work.

### A domain dry-run inside a workflow: preview, approve, apply

Users who ask for "dry-runnable" often mean something different from D2's shadow run. They mean that the *business
operation* can be previewed: "show me what these 40 000 commands would do to the accounts, let me check it, then do it".
That is not a dry-run of the workflow. It is a step of the workflow, and it is common enough to deserve support:

- **`@WorkflowActivity(transactional = true, rollbackOnly = true)`.** The activity runs its commands through the
  normal command handlers, in a unit of work that the engine always rolls back. It reads the state the commands
  produced (balances, positions) from the loaded aggregates inside that unit of work. It returns a summary as its result,
  or writes it to a staging table through a *separate* unit of work, because the rolled-back one cannot keep anything.
- **The hazard it must guard against: holes in the event log.** An event-log append that rolls back leaves a hole in
  the aggregate type's `global_order`. Every `CONTIGUOUS` subscriber of that type (every view) waits until a probe
  proves the hole can no longer commit. A rolled-back dry-run of 40 000 commands that actually executed its appends
  would stall every account view.
  - It is safe when appends are deferred to commit, as `StatefulAggregateRepository` does: it appends in
    `beforeCommit`, so a rolled-back unit of work never executes an append.
  - It is not safe for a command handler that appends eagerly.
  - So the rollback-only unit of work installs an event-store interceptor that **refuses any append** with a clear
    exception, instead of trusting the handler shape. A dry-run that would draw a `global_order` fails loudly instead
    of stalling views.
- **Drift between preview and apply.** Production keeps running between the preview and the apply. The preview
  records each touched aggregate's event order. The apply step is a transactional activity, exactly once with its
  workflow transition. Before it appends anything it locks the touched streams' head rows in a fixed order and
  compares their event orders with the previewed ones; a changed aggregate makes it report the chunk as drifted,
  having appended nothing (G57). The workflow then decides: re-preview that chunk and re-check the thresholds, or
  apply anyway if the rule allows it. That choice is the application's, expressed in the definition. Letting the
  appends themselves detect drift (`OptimisticAppendToStreamException`) is not enough: a chunk's appends run at commit,
  one stream at a time, and a stream that lost late in the chunk rolls back the appends before it, each of which had
  already drawn a `global_order`. The holes it leaves hold back every `CONTIGUOUS` subscriber of the type.
- **Approval is a signal with a timeout.** `ctx.awaitSignal("approval", Approved.class, Duration.ofHours(8))` waits for a person.
  Auto-approval is a branch in the definition, when every check is inside its threshold.

### Starting, signalling, cancelling

```java
DurableWorkflows workflows = ...;

workflows.start(OrderFulfilmentFlow.class, WorkflowId.of(order.id()), placeOrder);  // idempotent by id
workflows.signal(OrderFulfilmentFlow.class, WorkflowId.of(order.id()), new Packed(shipmentId));   // the type is named (G7)
workflows.cancel(OrderFulfilmentFlow.class, WorkflowId.of(order.id()), "customer cancelled");
Optional<WorkflowStatus> status = workflows.status(OrderFulfilmentFlow.class, WorkflowId.of(order.id()));
```

- Each call is a transition and joins the caller's unit of work when there is one, so starting a workflow commits or
  rolls back with the command that caused it.
- `start` appends `WorkflowStarted` with expected event order "no stream". Starting an existing id with an equal
  input is a no-op that returns the type and version the instance runs now (after an upgrade, the upgraded version);
  a different input is refused.
- A signal to a stopped or unknown instance is refused, not silently dropped. A redelivery of a signal id the instance
  already received is recorded as ignored instead, also after it stopped (G156).
- Signals from other services arrive through an Inbox handler calling `signal`. An Inbox delivers at least once, so the
  handler passes a signal id that is the same on every redelivery, such as the event's id (G156).
- `CausationContext` is bound around every transition, so events an activity appends record the workflow event that
  caused them.

### Versioning

Long-running instances outlive deploys, so a definition changes while instances of it are running. D4 makes the
version the single answer to "which code runs this instance".

**1. What needs a new version.** Any change to what the definition asks for:

- adding, removing, reordering or renaming a step id
- changing a step's request or result type, or the request it builds
- changing which branch is taken for a given history

What does **not** need a new version: changing an activity's implementation behind an unchanged activity type,
request and result (a new warehouse client, a bug fix in `ReserveStockActivity`). The activity type is its own
contract.

**2. Versions run side by side, and routing is explicit.**

- Each version is its own class: `OrderFulfilmentFlowV1` and `OrderFulfilmentFlowV2` both return type
  `OrderFulfilment`, with versions 1 and 2. Registration refuses two classes for the same name and version.
- `WorkflowStarted` records the version. Every transition of the instance loads the definition registered for that
  version, never the newest one.
- `start(...)` uses the highest registered version, unless the caller names one.
- **A missing version fails at startup, not mid-flight.** The starter checks the instances view for running
  instances of versions that are not registered and refuses to start, naming the type, version and count. This
  includes a type of which no version is registered at all (G75). It sees only what some engine's view has written. The engine runs the check in `start()`; the
  builder's `setAllowMissingVersions(true)` (in the starter, `essentials.workflows.allow-missing-versions=true`) or setting
  `essentials.workflows.allow-missing-versions=true` turns this into a warning; the affected instances are then not
  transitioned and show as `VERSION_MISSING` in the admin view. Their queue messages wait for a deployment that
  registers the version, indefinitely: each delivery is acknowledged and an identical copy is queued again, delayed by
  the redelivery policy's capped schedule, so the wait never uses up the policy's redeliveries and never dead-letters
  (G153).
- **Retiring a version.** The instances view counts running instances per version. Once the count is zero, the old
  class can be deleted.

**3. The upgrade path: moving a running instance to a newer version.** Waiting for old instances to finish is the
default, but a workflow waiting three days or three months for a signal needs a way forward. An upgrade is explicit
code, registered next to the newer version:

```java
public final class OrderFulfilmentV1ToV2 implements WorkflowUpgrade {
    public WorkflowType from() { return WorkflowType.of("OrderFulfilment", 1); }
    public WorkflowType to()   { return WorkflowType.of("OrderFulfilment", 2); }

    public StepIdMap stepIds() {
        return StepIdMap.builder()
            .rename("reserve-stock", "reserve")      // same step, new id
            .drop("fraud-check")                       // v2 no longer has this step; its result is discarded
            .build();                                  // ids not listed keep their name
    }
}
```

How an upgrade runs:

- **Trigger.** It is started by an operator, for one instance (`DurableWorkflows.upgrade(type, id, toVersion)`) or
  for the instances of a version, one range of ids per call (`upgradeAll(from, toVersion, startAfter, limit)`, which
  returns an `UpgradeSummary` with the id to continue after, G76); the admin API
  exposes both in phase 9. Upgrades are never automatic on deploy. A refused upgrade throws
  `WorkflowUpgradeRefusedException`, whose `retryLater()` is true only while an attempt runs.
- **One transition.** It appends `WorkflowUpgraded(from, to, stepIds, at)`. From then on the instance is folded and
  decided with the new version. Events written before the upgrade are read through the recorded map, so the history is
  never rewritten.
- **Only at a safe point.** An upgrade is refused while an activity attempt is running (claimed and not yet finished),
  and is retried later. Pending timers and scheduled-but-not-started activities are carried over under their mapped
  ids. A timer whose step was dropped is cancelled.
- **In-flight queue messages.** A `RunActivity` or `FireTimer` message still carries the old step id when it arrives.
  The transition maps it through the maps of the upgrades recorded since the message was queued (its `historyOrder`
  metadata). A message for a dropped step is acknowledged and counted as ignored; nothing is appended (G77).
- **A step keeps its idempotency key.** `ActivityContext.idempotencyKey()` is built from the type name (not its
  version), the instance's id and generation, and the id the step was scheduled under, read from its stored
  `ActivityScheduled`, so a retry after a rename carries the same key as the attempts before it (G78). A step the
  newer version schedules under the id of a step the upgrade dropped or renamed is new work, with a key of its own: the
  key ends with the number of the scheduling under that id, `:2` for the second. The causation id of a renamed step's events is that entry's event id, and the step's lease row moves with it.
- **Checked before it commits.** Inside the upgrade transition, the engine replays the mapped history through the new
  version, like a shadow run. If the new version would ask for anything that contradicts the history (a divergence,
  below), the upgrade is refused, nothing is appended, and the instance stays on its old version. A refused upgrade
  never leaves an instance half-upgraded.

**3b. Upgrading data (built 2026-12-17).** A step id map is enough when only the shape of the
definition changes. When a new version changes a step's request or result type, or the workflow's input or a signal
type, the stored values no longer fit: the history still holds the old version's objects, and the replay check
refuses the upgrade. Review feedback asked for the upgrade to convert that data, including filling in data the old
value objects never held. Those are two different needs, and they are met in two different places.

*Converting stored values* is part of the upgrade. A `WorkflowUpgrade` may declare a payload conversion next to its
step id map:

```java
public final class OrderFulfilmentV1ToV2 implements WorkflowUpgrade {
    // from(), to(), stepIds() as above

    public PayloadConversion payloads() {
        return PayloadConversion.builder()
            .input(PlaceOrderV1.class, v1 -> new PlaceOrder(v1.orderId(), v1.lines(), Currency.DKK))
            .result("reserve", ReservationV1.class, v1 -> new Reservation(v1.reservationId(), v1.lines(), null))
            .request("ship", ShipV1.class, v1 -> new Ship(v1.orderId(), v1.address(), ShippingClass.STANDARD))
            .signal(AddressChangedV1.class, v1 -> new AddressChanged(v1.address(), null))
            .build();                                  // values of types not listed are kept as they are
    }
}
```

- **Run once, recorded, never re-run.** The conversion runs inside the upgrade transition, under the instance's row
  lock, on the history read through the step id map (so `"reserve"` is the step's id in the new version). Every value
  it changes is written into the `WorkflowUpgraded` record (`payloads`: history position, field, converted value).
  From then on the history is read through those recorded values, exactly as it is read through the recorded step id
  map. The history keeps explaining itself: the upgrade class can be deleted once it has run, and editing the
  conversion later cannot change how an already upgraded history reads. The old version's payload classes still have
  to stay on the class path, because the original records are still read; removing those is a separate topic.
- **Pure, and part of the check.** A conversion must not do I/O and must give the same output for the same input. The
  replay check runs on the converted history, so the new version is checked against exactly the values it will see.
  An exception in a conversion refuses the upgrade, naming the step and the type, and nothing is appended.
- **A pending step runs with its converted request.** A step scheduled but not started when the upgrade runs is
  carried over, and its worker executes the converted request, not the stored one. Retries of that step do the same.
  A converted request may belong to another activity, so the upgrade resolves the activity type of every converted
  request, as scheduling does, and records it next to the value (`ConvertedPayload.activityType`); the worker runs
  that activity. A converted request that no registered activity handles refuses the upgrade.
  Queue messages carry ids only (`RunActivity`, `FireTimer`), so in-flight messages need no conversion.
- **Size.** Each converted value is checked against `maxPayloadBytes`. A value above it refuses the upgrade in the
  first cut; recording it by reference is left for later.
- **Visible.** The admin timeline's `WorkflowUpgraded` entry lists the converted values: their positions and types in
  the summary, and the values themselves as the entry's payload for the payload reader role (G124).
- **Previewed.** `ShadowRun.fromHistory(...).upgrade(upgrade)` runs the engine's own upgrade transition on an in-memory
  copy of a live history (step id map, conversion and `Fact.Upgraded`), then replays and continues from it. A refused
  upgrade ends the run as `ShadowOutcome.Diverged` with the refusal. Nothing is written.

*Fetching missing data* is not part of the upgrade, because it needs I/O. It is a step of the new version: an
ordinary activity (e.g. `"enrich-order"`), whose result is recorded, so the instance replays deterministically and the
step gets retries and an idempotency key like any other. The replay check stops the new version from asking for that
step at a point the history already covers (the history does not have it, so the upgrade is refused). There are two
ways to place it:

- **When the data is needed**, at the next fact after the upgrade (the next step's completion, a signal). That already
  works, with no engine change.
- **Right after the upgrade.** The upgrade transition delivers a new fact, `Fact.Upgraded(from, to)`, to the new
  version once the history has been checked, and appends the effects it asks for in the same transition. A version
  that has nothing to fetch returns no effects. The fact is recorded as `UpgradeAnnounced` right after
  `WorkflowUpgraded`, so later replays see it at the same point: a later version must ask for the same effects there.
  An upgrade transition appends, in order: the cancelled timers of dropped steps, `WorkflowUpgraded`, the re-decided
  effects of a diverged instance, `UpgradeAnnounced`, and the effects decided for it. A `continueAsNew` on
  `Fact.Upgraded` refuses the upgrade.

**4. Divergence is the backstop, not the versioning mechanism.** If a definition changes without a version bump, the
first transition that notices appends `WorkflowDiverged` and stops the instance instead of corrupting it. Examples:

- a step id the history recorded is no longer asked for at that point
- a step is asked for with a different request
- a step's result no longer deserialises

The transition schedules nothing. The instance shows as `DIVERGED` in the admin view. An operator can resume it after
a fix (`Resume`) or upgrade it to a version that matches its history. A `Resume` of a diverged instance
replays its history through the registered definition and runs `decide` again for the fact that diverged; when that
no longer diverges it appends `WorkflowResumed(reason, at)` and the effects, otherwise it appends nothing and logs a
WARN (G72). The re-decided effects use the diverging fact's recorded time (G79).

The shadow run (below) is the tool for checking a new version or an upgrade before a deploy. Run it against a copy of
a running instance's history and look for `WorkflowDiverged` (see *Later* for automating this).

### History length

The DSL re-runs from the top and the core loads the full stream on every transition, so the history must stay
bounded:

- **Snapshots (phase 8, G90-G93).** A transition that takes the history `snapshotEvery` entries (default 100) past the
  latest snapshot writes a new one in its own transaction to `wf_snapshots` (one row per type, id and generation): the
  engine's bookkeeping (`HistoryView.Memento`: steps, timers, attempts, status), the upgrades the covered prefix holds,
  and the definition's state (for the DSL, its `StepJournal`). The next transition loads the row plus the entries after
  it. The snapshot is a cache: another format, a row that does not parse, a history that does not reach it, an upgrade
  in the tail or another version all fall back to the full history. The event store's own snapshot support was not
  used (G90).
- **A hard limit.** `maxHistoryEvents` (default 10 000) fails a transition that would exceed it, with a message that
  points to `continueAsNew`.
- **`continueAsNew(input)`.** This effect completes the instance and starts a fresh one of the same id with a new
  stream generation, in the same transaction (phase 8, G98-G104). It is for workflows that loop forever (a
  subscription renewal, a polling process). Signals the ended generation received but did not consume are carried over
  to the fresh one (G99).

### Retention of stopped instances

A stopped instance's lease rows are deleted when it stops. Its other rows stay until the application calls
`DurableWorkflows.purgeStopped(type, stoppedFor, maxInstances)`; the engine never purges on its own and has no default
schedule (G154). The caller chooses the workflow type, how old the instance's last history entry must be at least, and
the most instances to purge in the call, and gets back how many were purged, oldest first. A nightly job could call it
in batches:

```java
workflows.purgeStopped(WorkflowName.of("OrderFulfilment"), Duration.ofDays(90), 1_000);
```

| Rows | A purge |
|---|---|
| `wf_instances` (the view: admin list, counts, the instances gauge) | deletes the instance's row |
| `wf_snapshots` | deletes the instance's rows |
| `wf_activity_leases` | nothing to do: deleted when the instance stopped |
| `wf_instance_heads` | keeps the row: it records that the id is taken |
| History in the event log, every generation | keeps it: the event log has no operation that deletes a stream |
| Messages on `wf:<name>`, dead letters included | keeps them |

So the purge bounds the tables the admin list and the counts read, and the snapshots. The history and the small head
rows still grow with every instance started. Do not delete either by hand: a head row without its history, or a history
without its head row, breaks a later `start` of that id.

- **What qualifies.** `COMPLETED`, `FAILED` and `TERMINATED` instances. A `DIVERGED` one never does, because it can
  still be resumed or upgraded.
- **Concurrency.** One statement selects, locks and deletes. An instance in a transition is skipped, not waited for.
  An instance whose view row is a generation behind its head row has continued as new, and is left alone.
- **After a purge.** `status`, `history` and `shadow` answer as before, from the history. Starting the id again with an
  equal input starts nothing and returns its type; a different input is refused.
- **What brings a row back.** A rebuild of the instances view restores the `wf_instances` row of every purged instance.
  A late activity outcome that is recorded as ignored restores that instance's `wf_instances` row, whether it comes from
  `completeActivity` or `failActivity`, or from an external activity attempt that was still running when the instance
  stopped. Where the engine takes snapshots, it can also write a new `wf_snapshots` row. A later purge deletes both once
  the instance qualifies again. Of the answers given through `completeActivity` or `failActivity` to one attempt only the
  first ignored one is recorded (G105), so a further one restores nothing. A signal redelivered with a signal id the instance already received does the same,
  because it is recorded as ignored too (G156). The exception is a late `completeActivity` or `failActivity` for a generation that had
  continued as new: the restored `wf_instances` row names that older generation, so a later purge does not delete it
  until a rebuild of the view, or a late outcome recorded in the current generation, has replaced it with the current
  generation's row.
- **Limits.** Candidates come from the instances view, so nothing is found where no engine runs it.

## Shadow run (dry-run)

```java
ShadowRunResult result = workflows.shadow(OrderFulfilmentFlow.class)
    .input(placeOrder)
    .stub(ReserveStock.class, req -> new StockReserved("R-1"))
    .stub(CapturePayment.class, req -> { throw new CardDeclined(); })
    .signal(Packed.class, after(Duration.ofHours(4)))
    .run();

result.outcome();     // FAILED("not fulfilled")
result.trace();       // every fact and effect in order, with virtual timestamps
result.unstubbed();   // activities the run reached that had no stub
result.finalState();
```

What a shadow run is:

- **The same definition and the same transition code**, run against an in-memory history instead of the event log.
  Nothing is appended, enqueued or committed. A shadow run needs no database at all, so it runs in a unit test.
- **Activities never run.** Each one is resolved by a stub, by a recorded result, or not at all. An unstubbed activity
  either fails the run (`strict()`, the default in tests) or completes with a placeholder and is listed in
  `unstubbed()` (`lenient()`, for exploration). Running a real activity is not offered: whether an activity is "safe
  to run for real" is not something the engine can know, and getting it wrong would be a real side effect from a
  dry-run.
- **Time is virtual.** Timers fire when the virtual clock reaches them; the clock jumps to the next due timer or
  scripted signal. A three-day timeout takes no time.
- **Shadow from a live instance.** `workflows.shadow(type, workflowId)` (phase 8, G106-G110) loads the instance's real history read-only, so
  completed steps replay their recorded results, then continues in shadow from where the instance is with the given
  stubs. This answers "what happens next if the warehouse never answers?" for a real order. With a different
  definition version it is also the manual pre-deploy check for divergence.
- **Exposed in the admin API** as a read-only operation, `POST /workflows/{type}/shadow`, taking an input, stub
  results and scripted signals as JSON. It runs on the serving instance and returns the trace. It needs the reader
  role, because it writes nothing.

## Visibility and admin

- **The instances view.** A `ViewProjection` over every `wf_*` aggregate type (G59) maintains `wf_instances`: id,
  type, version, status (`RUNNING`, `WAITING_TIMER`, `WAITING_SIGNAL`, `COMPLETED`, `FAILED`, `TERMINATED`, `DIVERGED`,
  `CANCELLING`, `VERSION_MISSING`; the last one only overlaid at read time, G67), current step, attempts of the current step, last error, next timer, started and updated timestamps,
  and an optional business key. The view is `CONTIGUOUS` and exactly once, so the status table is never ahead of or
  behind the history it was built from.
- **Admin surface.** The admin surface is one contract kept in three places: a `DurableWorkflowsApi` SPI, its rows in
  the `EssentialsAdminApiSpec` mapping table, and a controller in `spring-boot-starter-admin-api`. Operations:
  - list and filter instances
  - get an instance with its history
  - signal, cancel or terminate an instance
  - retry a failed step now
  - resume a diverged instance
  - upgrade one instance, or every instance of a version, to a newer version
  - start a shadow run
  - count running instances per version

  Reads need a new `WORKFLOW_READER` role, changes `WORKFLOW_WRITER`; `ESSENTIALS_ADMIN` does both.
- **Admin UI.** A *Workflows* page: the instance list, and per instance a timeline of facts and effects with each
  activity's attempts, and a *Flow* diagram of the path the instance took (G151).
- **Meters.** `essentials.workflow.transitions` (outcome), `essentials.workflow.activity.attempts` (outcome),
  `essentials.workflow.instances` (gauge by status and version, from the view), and
  `essentials.workflow.transition.retries` (optimistic conflicts).

## Module layout

| Module | Contents |
|---|---|
| `components/durable-workflows` | Core API (`WorkflowDefinition`, facts, effects), step DSL, transition engine, activity worker, shadow runner, `DurableWorkflowsApi`. Depends on `postgresql-event-log`, `postgresql-event-log-processor`, `foundation`. Third-party dependencies `provided`, as everywhere |
| `spring-boot-starter-durable-workflows` | Registers every `WorkflowDefinition` and `@WorkflowActivity` bean, the queue consumers, the instances view and schema contributor; `essentials.workflows.*` properties; takes `properties.getSchema().getMode().schemaOwnership()` like every schema-owning bean |
| `spring-boot-starter-admin-api`, `-admin-ui` | The controller and the page |
| `kotlin-eventsourcing` (later) | A Kotlin step DSL with `suspend`-free syntax over the same core |

## Verification examples

Three worked examples are written **before** the engine, as the specification it must satisfy. Each one stresses
something the others do not, and none is done until it runs with injected faults, on two instances and as a shadow
run.

### E1 — Trade reconciliation file import (from a production trading engine)

This case comes from a production trading engine outside this repository, and is the kind of process users describe
when they ask for durable workflows. A counterparty sends a large reconciliation file, and every line becomes a cash or
position correction on an account. Applying it blindly is not acceptable: a rule or a person must see the effect first.

It is rebuilt here as a self-contained example: a minimal event-sourced `Account` aggregate (cash balance and
positions, appending at commit), a file format with a control-total trailer, a generator for files of any size, and a
background load that keeps changing accounts while the import runs. It is not part of the trading demo.

| # | Step | Kind | What it proves |
|---|---|---|---|
| 1 | Store the uploaded file (500 k-1 M lines) in a files table; start the workflow with its id, size and checksum | caller's transaction | Payloads by reference; start joins the upload's unit of work |
| 2 | Parse into a staging lines table, heartbeating every 10 000 lines with the line offset as checkpoint | long activity | A parse killed at line 600 000 resumes at the last checkpoint, not at 0; no connection held for the parse's duration |
| 3 | Match lines to accounts and build the account commands into a staging commands table; unmatched lines become breaks | activity | Staging data keyed by workflow id; history holds only counts |
| 4 | Dry-run apply: run the commands per chunk in a rollback-only unit of work; record projected balances and each account's event order | `forEachChunk`, rollback-only | Domain dry-run; no event-log append, so no hole and no stalled view (asserted by `oldest_candidate_age` staying 0) |
| 5 | Check balances: control totals equal the file trailer; no projected negative balance; breaks under a threshold | pure, in `run` | Deterministic logic between steps |
| 6 | Auto-approve when every check passes; otherwise wait for an `Approved` or `Rejected` signal, escalating after 4 hours and expiring after 24 | signal and timers | Human in the loop |
| 7 | Apply per chunk, exactly once, with the dry-run's expected event orders; a drifted chunk is dry-run again and re-checked | transactional `forEachChunk` | Atomic apply together with the workflow's progress; drift while the background load runs |
| 8 | Wait until the account view has caught up past the last apply; compare actual with projected balances | condition poll | Reading your own writes through a `CONTIGUOUS` view |
| 9 | Write the report; on any failure after step 7 began, it lists exactly which chunks applied | activity | No half-applied file is ever unaccounted for |

Faults to pass:

- kill an instance during each of steps 2, 4 and 7
- restart the database during step 7
- deploy a new definition version mid-run: running instances stay on the old version
- upgrade a waiting instance (step 6) to the new version, with one renamed step id
- upload the same file twice: same workflow id, so the second start is a no-op
- a 1 M line file with `maxConcurrent` 4, staying under a fixed connection-pool size

### E2 — Trading demo: order and settlement lifecycle

Place order, then reserve shares or hold funds, then submit to the exchange, then partial fills, then expiry at the
business-day close, then settlement at T+2 business days (`BusinessCalendar`), then settle the trade or reverse the
booking. Today this is spread over several reactions (`OrderLedgerProcessor`, `ExchangeOrderRouter`,
`SettlementLedgerProcessor`).

What it proves:

- **Volume.** One workflow per order, at the order-flow load generator's rate. Measure transitions per second and
  step-to-step latency against today's reactions, with equal burst counts.
- **Long waits at scale.** Hundreds of thousands of workflows waiting on T+2 timers.
- **Signals from translated external events.** Fills, settlement reports and late fills after close.
- **Behaviour under the demo's fault scripts** (`run-faults.sh`, the exchange-simulator outage) with nothing left
  stuck.

The withdrawal flow is a smaller second case:

- hold funds, then submit to the payment gateway, then wait for the webhook
- the bank returns the payment days later, and the flow credits the return
- that return is a compensation arriving after "success"

### E3 — Webshop: the order flow, rewritten and then expanded

Today the webshop (Kotlin, `presentation` branch) builds this from hand-written automations:

- `HoldFundsOnOrderPlacedPolicy`
- packaging by a person
- `CaptureFundsWhenPackagedPolicy`
- the asynchronous capture webhook
- `CaptureReconciler` for unanswered captures
- shipping, published to Kafka

**Step 1, rewrite:** the same behaviour as one workflow, with no work-item rows and no reconciler. Compare the code,
tests and failure behaviour side by side. This is the teaching example and the Kotlin DSL's first user.

**Step 2, expand:**

- customer cancellation at any point, with compensation (release the hold, refund the capture)
- a packaging deadline that escalates, then cancels
- partial shipment of a split order using child workflows
- a capture that never gets an answer, handled by an activity timeout instead of a reconciler

## Open questions

1. **Inline or queued transitions for signals.** `signal` runs its transition in the caller's unit of work, which
   gives the caller immediate feedback and atomicity but makes the caller pay for loading the history. An alternative
   is to enqueue a `Signal` message and return. Proposal: inline by default, with a queued variant for callers on a
   hot path.
2. **Where the DSL's journal lives.** The proposal is to rebuild it from the history on each transition, plus
   snapshots. That needs measuring with 50+ step workflows before it is settled.
   **Answered in phase 8 (2026-12-11, G96): rebuilt from the history, plus snapshots.** Measured at unit level
   (`HistorySnapshotsTest.measure_a_transition_at_step_60_with_and_without_a_snapshot`, in memory, each history entry
   read back from its JSON as the event store hands it over, mean of 400 rounds after 400 warm-up rounds, devcontainer):
   a transition at step 60 of a 60-step DSL workflow (125 history entries) takes **203 µs from the full history** and
   **236 µs from a snapshot at 107 entries plus an 18-entry tail**. In memory the snapshot does not pay: the DSL's
   `decide` replays `run` over the whole journal on every transition, which is linear in the steps either way, and the
   snapshot's JSON (the journal and the bookkeeping) is about as large as the rows it replaces. What a snapshot saves
   is the event store read of the prefix (here 107 rows against 1 row plus 18); that, and the `maxHistoryEvents`
   bound, is why snapshots stay on by default. A 60-step workflow does not need a different place for the journal.
   Re-measure on PostgreSQL in the phase 11 performance gate.
3. **Business-key lookup.** Many users will know an order id rather than a workflow id. Should the
   `WorkflowId` simply be the business key (the proposal), or should there be a separate indexed key?
4. **Timer precision under load.** A delayed queue message is due "at or after" its time. The expected lateness under
   load is the queue's polling interval; it needs a number before documenting.
   **Measured 2026-12-14 (phase 11, trading demo, shard-owned queues):** with 200 000 workflows waiting on T+2 timers,
   2 000 probe timers at 50/s fired p50 10 ms, p99 4 979 ms, max 22 s late (`TimerFired.at - TimerStarted.dueAt`). The
   gate's 1 s p99 was not met in that run.
   **Final gate run, 2026-12-15/16:** p99 20.6 ms with 200 000 waiting, so the gate is met (see the plan's phase 11
   results for the causes and fixes).
5. **Mongo.** The design uses the event log, which is PostgreSQL only. A Mongo variant would need its own history
   store, and is not planned.
6. **Where E1 lives — decided 2026-12-07: a new `examples/` module.** It must be excluded from the release in three
   places (root `pom.xml` `excludeArtifacts`, the release workflow's `-pl` list, and `skipPublishing` in the module);
   CI job `release-exclusions` checks it.
7. **Rollback-only dry-run for eagerly appending handlers.** The append-refusing interceptor makes E1's dry-run fail
   for a command handler that appends eagerly, rather than making it work. Is an in-memory dry-run (load, `decide`,
   `evolve`, no unit of work) worth offering for `Decider`-based handlers?
8. **Where E3 lives.** The webshop is on the `presentation` branch and the classic engine. E3 needs it on the event
   log, which means porting its processors first.
   **Answered:** in `examples/essentials-webshop-demo`, on the event log. The order flow runs there as event processors
   or as a workflow (see [`durable-workflows-e3-webshop-comparison.md`](durable-workflows-e3-webshop-comparison.md)).

## Settled in phase 0 (2026-12-11)

Gaps found while writing the implementation plan and the API sketch. Each changes a public type, so each was settled
before the engine is built. Where an earlier section says otherwise, this section wins.

| # | Gap | Settled |
|---|---|---|
| G1 | The claim step appends `ActivityStarted`, which the *Storage* list did not name; the admin "terminate" had no event | `ActivityStarted` is a history event. Terminate appends `WorkflowTerminated(reason)`: it stops the instance at once, runs **no** compensation and cancels its timers. That is the difference from `cancel`, which compensates |
| G2 | `ActivityResult.pending()` did not fit `Activity<REQ, RES>.execute` returning `RES` | A second interface, `AsyncActivity<REQ>`, whose `begin(request, ctx)` returns nothing. Its result arrives through `completeActivity(...)`. `Activity.execute` keeps returning the result, so the common case stays simple |
| G3 | `continueAsNew` needs "a new stream generation", and an event-log stream is keyed by aggregate id only | Generation 0 is aggregate id `<workflowId>`, generation *n* is `<workflowId>~<n>`. A small `wf_instance_heads` table (`type_name`, `workflow_id`, `generation`; primary key on the first two), written in the same transaction as `start` and `continueAsNew`, is the single place that says which generation is current. Queue messages carry the generation, so a message for an old generation is acknowledged and ignored. `start`'s idempotency check reads the head row, not "no stream" |
| G4 | "Equal request" for the re-issued-effect rule | Equal request type name and equal JSON, both as written by `EssentialsObjectMappers`. Never `equals()`: a request with a non-value field would make every replay diverge |
| G5 | An activity type removed while instances still need it | Scheduling a request that has no registered activity is a **divergence** (the definition asks for something the deployment cannot do; the instance can be upgraded away from it). Running a `RunActivity` whose recorded activity type is not registered is an **engine-level failure**: the message goes through the queue's `RedeliveryPolicy` and, in the end, to the dead letters. Deploying the activity again and resurrecting the message resumes the instance |
| G6 | Design open question 1, inline or queued signals | Inline only. A queued variant is added only if the performance gate (phase 11) shows the need |
| G7 | A workflow id is unique only within its workflow type (one aggregate type per workflow type), but `signal(WorkflowId, …)`, `cancel` and `status` named no type. With the business key as the id (decision P2), one order id can be both an `OrderFulfilment` and an `OrderReturn` | Every call that addresses an existing instance names the workflow type: `signal(WorkflowName, WorkflowId, signal)`, with an overload taking the definition class. The admin API's paths carry the type too |
| G8 | The core said "each fact carries the timestamp of its transition", but the `Fact` records had no timestamp | `evolve` and `decide` take the transition's timestamp as a third parameter, `Instant at`. The fact records stay small enough to deconstruct in a `switch` |
| G9 | `continueAsNew` was described but had no effect type | `Effect.ContinueAsNew(Object input)` |
| G10 | How a failed step surfaces in the DSL | `ctx.step(...)` throws `StepFailedException` (carrying the `Failure`) when the history records `ActivityFailed` for that step. A `run` that catches it can take another path; one that does not fails the workflow and runs its compensations |

## Settled in phase 1 (2026-12-11)

Questions the in-memory transition loop and shadow runner had to answer. Each is implemented and tested.

| # | Question | Settled |
|---|---|---|
| G11 | `StartTimer` for a timer that is already pending | Dropped: the timer keeps its first due time. A re-run computes durations from a later `at`, so a re-issued timer almost never has the same duration; treating that as a conflict would make every re-run diverge. A restart is `CancelTimer` then `StartTimer` |
| G12 | An effect after `Complete` or `Fail` in the same `decide` list | A divergence, and none of the transition's effects are recorded. Effects before the terminal one are fine (`[schedule refund, Fail]`) |
| G13 | A fact that no longer applies (a result for a step never scheduled or already closed, a timer that is not pending) | Recorded as ignored, never applied and never an error; a repeated ignored answer from outside to the same attempt is only logged (G105) |
| G14 | Shadow run: a timer and a scripted signal due at the same instant | The timer first. Activities scheduled by the transition that ends the instance are still resolved (strict mode still catches a missing stub), their results recorded as ignored |
| G15 | Field types a definition may hold (layer 1) | The design's list plus boxed primitives, `BigDecimal`, `LocalTime` and `ZoneId`. `Instant`, `LocalDate` and `LocalDateTime` stay refused: a definition is built once at start-up, so such a field could hold the start-up time and differ between instances and restarts |
| G16 | Static fields on a definition | Not checked at registration; left to the ArchUnit rule (layer 2) |
| G17 | Activity lookup | By the exact request class. An activity registered for a supertype does not take subtype requests. Shadow stubs fall back to a supertype stub |
| G18 | Activity type names | Unique, like request types: two activities may not share a `@WorkflowActivity` name |
| G19 | Registering the same (type, version) twice | Refused, even for the same class: two instances of one class can hold different field values |
| G20 | The engine's history records | Public, but not a JSON contract until phase 3 checks them against *Storage* and writes their golden documents |

## Settled in phase 2 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G21 | `ctx.now()`: "the current fact's timestamp" and "the same on every re-run" cannot both hold, because on a re-run the current fact is a newer one | The run's position: the timestamp of the newest fact that a returning wait has consumed. A line sees the transition's timestamp the first time it runs and the same value on every re-run. `StepHandle.isDone()` follows the same rule |
| G22 | A signal that arrives before its `awaitSignal` is reached | Buffered: `awaitSignal` takes the oldest unconsumed signal of the requested type, so a fast reply is never lost. A signal that arrives after the wait's timer fired is left for a later wait. A `continueAsNew` carries the unconsumed signals over to the next generation (G99). A redelivered signal is a second signal unless it carries a signal id (G156) |
| G23 | An exception from `run` other than `StepFailedException`, `WorkflowFailedException` or the suspension (a bug) | The transition fails and records nothing. From phase 3 the queue redelivers it and, in the end, dead-letters the message, the same path as G5: deploying a fix and resurrecting the message resumes the instance. Failing the instance instead would make a code bug unrecoverable |
| G24 | The double run in production | Off by default, opted into per type with `DeterminismVerification.forTypes(...)`; phase 10 maps `essentials.workflows.verify-determinism` onto it. Always on in shadow runs |

## Settled in phase 3 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G25 | The event log's rule: after a lost optimistic append the transaction must be rolled back, so "retry in the same handler call" cannot reuse the transaction as it is | Every transition runs in a JDBC savepoint and first locks its `wf_instance_heads` row (`SELECT ... FOR UPDATE`; `start` inserts it). The lock serialises an instance's transitions, so a lost append is left to writers outside the engine; it rolls back to the savepoint and retries, at most `maxTransitionAttempts` (3) times, then propagates to the queue's redelivery or the caller. Any other exception also rolls back to the savepoint first, so a caller that catches it and commits keeps nothing of the transition |
| G26 | `OrderedMessage`s keyed by workflow id (the *Queues* table) | **Plain `Message`s**, with the workflow id and the history position as metadata (`workflowId`, `historyOrder`). Both queue engines deliver an ordered key strictly in order, so a timer's delayed message (a cancelled one too) held every later message of its instance until it was due; E2 stalled on it. Order was never needed (G25 serialises transitions) |
| G27 | How a `FireTimer` knows it is stale | It carries the timer's `dueAt`; it fires only when the history shows that timer pending with that very due time. A cancelled timer, and one cancelled and started again under the same id, are acknowledged and ignored. A cancelled timer's message stays queued until due |
| G28 | How the history stores the application's objects (`Object input`, request, result, signal) | Wrapped in their class name, `{"com.acme.PlaceOrder": {...}}` (Jackson `@JsonTypeInfo(use = CLASS, include = WRAPPER_OBJECT)`, the annotation package both Jackson majors share); a `String` or number as it is. The `wf_<name>` types are registered with their own serializer (`WorkflowJson`), whose type validator allows class names for `Object`; no other event type is affected. A `Fact` inside `FactIgnored` is written under its kind's name. The history records themselves are persisted under stable `wf.*` event names, not their class names (G32) |
| G29 | Transactional activity failures | The activity runs in a savepoint of its own, taken on the unit of work (`HandleAwareUnitOfWork.savepoint`) and not on the JDBI handle: a throw rolls its writes back, and with them the events it appended (not published) and the aggregates it registered through a repository (not persisted at commit). An aggregate loaded before the activity and changed in it is not restored. A rollback-only mark the activity left on the unit of work, as a nested `usingUnitOfWork` or a command that throws does, is taken back with the savepoint, so the failure can commit. An activity that catches such a failure and returns leaves the mark in place: the transition cannot commit, so the delivery fails and the queue's `RedeliveryPolicy` redelivers the message. Then, for an activity that threw, the step's `RetrySchedule` decides: `ActivityAttemptFailed` plus the next `RunActivity` with the backoff as delivery delay, or `ActivityFailed` after the last attempt or for a non-retryable type. `ActivityAttemptFailed(step, attempt, failure, nextAttempt, at)` is a history record, not a fact. A `RunActivity` for an attempt that is no longer current is ignored |
| G30 | `Resume` before divergence resolution exists | It queues a `RunActivity` for every open step and a `FireTimer` for every pending timer and appends nothing: an operator's way to restart an instance whose messages were dead-lettered |
| G31 | `CausationContext` around a transition | Bound to the history entry that caused a queued transition: the `ActivityScheduled` of a `RunActivity` (so a transactional activity's events and the step's result name it as their cause) and the `TimerStarted` of a `FireTimer`. `start`, `signal`, `cancel` and `terminate` keep the caller's context |
| G32 | The event type a history record is persisted under (decision QP-5951667853, 2026-12-11) | **A stable name, `wf.<RecordName>`** (e.g. `wf.ActivityCompleted`), stored as the event store's `EventName` instead of the record's class name, so the engine can move or rename its record classes. `HistoryEventNames` holds the one table that maps every `HistoryEvent` record to its name and back (a test asserts each record has exactly one); `WorkflowJson.eventSerializer()` (`HistoryEventSerializer`) writes a record under its name and reads it back by name, since the event store hands back named events as raw JSON. The application objects inside a record keep their class names (G28). The golden documents pin each record's name with its payload; they were regenerated once for this, allowed only because the module had never been released |

## Settled in phase 4 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G33 | How an attempt's deadline is scheduled | An `ActivityDeadline(workflowId, generation, stepId, attempt)` queue message, not a `FireTimer`, queued by the claim with the delay `min(leaseUntil, startedAt + startToCloseTimeout) - now`. The claim's transition reads `startedAt`, from which `leaseUntil` is counted, after it has locked the instance's head row, so waiting for that lock does not shorten the lease |
| G34 | The lease table | `wf_activity_leases`, primary key `(type_name, workflow_id, generation, step_id)`, with `attempt`, `worker`, `lease_until TIMESTAMPTZ NULL` (NULL = fenced) and `checkpoint JSONB NULL`; the second `SchemaChange` of `DurableWorkflowsSchemaContributor`, `activity-leases-table`. A step's row is deleted when the step closes (`ActivityCompleted`/`ActivityFailed` of a claimed step), all of an instance's rows when it stops (terminate included). *Since 2026-12-25 (see G39):* a closing step's row is marked `closed` (column added by the `activity-leases-closed-column` change) instead of deleted, and goes with the instance or when the same step id is claimed again. The deletes are issued only for an instance whose history has an `ActivityStarted`, so a workflow of transactional activities runs no extra statement |
| G35 | The claim | A handoff: the `RunActivity` transition takes a global and a per-type permit (`@WorkflowActivity(maxConcurrent)`); with none free it queues the same `RunActivity` again and records nothing. Otherwise it appends `ActivityStarted`, upserts the lease row (keeping its checkpoint) and queues the `ActivityDeadline`. A duplicate `RunActivity` for an attempt already claimed is ignored. An `AsyncActivity`'s lease is `at + startToCloseTimeout`. *Since 2026-12-28:* a message that found no permit carries the activity type and its number of waits in its metadata (`permitActivityType`, `permitWaits`). Its next deliveries first ask the executor whether a permit of that type is free; when none is, the message is queued again without locking the head row or loading the history. The check takes no permit; the claim does. The activity type is only a hint, as an upgrade can change the step, so every 10th wait runs the transition anyway. The first wait lasts the backpressure delay, the second twice and every later one 4 times as long |
| G36 | The activity executor | One virtual thread per attempt, started by `start()`. The attempt is handed over only after the claim commits (a unit-of-work lifecycle callback); a rollback gives the permits back. No unit of work and no pooled connection is held while the activity runs. Builder: `setMaxConcurrentActivities` (256), `setBackpressureDelay` (500 ms), `setWorkerId` (the JVM's `pid@host`) |
| G37 | Fencing a result | Its own transition, fenced by attempt: a result for an attempt that is not current or not claimed is appended as `FactIgnored` directly; one for a closed step or a stopped instance is recorded as `FactIgnored` by the loop. An ignored answer from outside is recorded once per step and attempt (G105). A failure shares one retry helper with the transactional path; scheduling the next attempt fences the lease row and keeps a pending checkpoint |
| G38 | Heartbeats | `lease_until = GREATEST(lease_until, now + leaseDuration)` by the engine's clock, `checkpoint = COALESCE(new, old)`; fenced by attempt and `lease_until IS NOT NULL`. Throttled to a third of the lease; an attempt's first heartbeat always writes. **A checkpoint skipped by throttling is carried to the next write**: the next heartbeat, or the transaction that records the attempt's failure, stores it, so a retried attempt resumes from it. Once a heartbeat finds the lease lost, it and every later heartbeat throw `ActivityLeaseLostException` |
| G39 | The deadline check | A stale `ActivityDeadline` is ignored. Otherwise the lease row is locked (`SELECT ... FOR UPDATE`): still within `min(lease, startedAt + startToCloseTimeout)` it is queued again for the new deadline; past it the lease is fenced and the attempt recorded as `Failure.timeout(reason)` through the retry helper. A missing or fenced row while the attempt is current counts as timed out. *Since 2026-12-25:* the transition that closes a step (`ActivityCompleted`/`ActivityFailed`) marks its lease row `closed` instead of deleting it; the row goes when the instance stops or a later scheduling of the same step id claims it. A due deadline first reads the row without a lock (`ActivityLeases.find`, `ActivityAttempts.attemptClosed`): a closed row, a row of another attempt or a fenced row is acknowledged without locking the head row or loading the history. No row at all, or the attempt's own row with a lease, goes on to the locked check above, unchanged; every other reader treats a closed row as absent |
| G40 | `Resume` of a claimed step | An open step whose current attempt is claimed gets an `ActivityDeadline` (delay 0) instead of a `RunActivity` |
| G41 | `completeActivity` / `failActivity` | In the caller's unit of work or a new one, for the generation the `ActivityToken` names (G105); an unknown instance is an `IllegalStateException`. **`failActivity` matches `nonRetryable` by class name**: the reported exception type is non-retryable when its name is one of the schedule's types, or names a loadable subclass of one. A timeout is always retryable |
| G42 | The payload types the queues persist (decision QP-c37283459a) | **Class names**, as both queue engines store them. The golden document `queue-payload-types.json` pins the class names of `RunActivity`, `FireTimer`, `ActivityDeadline` and `Resume`, so moving or renaming a queue message fails a test instead of stranding queued messages |
| G43 | A completion transaction that fails | Retried in-process after 100 ms, 400 ms and 1.6 s (`ActivityAttempts.COMPLETION_RETRY_DELAYS`), then left to the attempt's deadline: the attempt times out and runs again, so an external activity runs at least once. Not retried once the executor has stopped |
| G44 | `completeActivity` / `failActivity` on a step whose activity is not an `AsyncActivity` | Refused with an `IllegalStateException` naming the step and the activity type; nothing is recorded. The engine records every other activity's result itself |
| G45 | Shutdown | `stop()` cancels the queue consumers, then gives running attempts a grace period to finish and record their results (`Builder.setShutdownGracePeriod`, 30 s by default; zero interrupts at once). Only attempts still running after it are interrupted; their results are not recorded, and each times out at its deadline as before |

## Settled in phase 5 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G46 | Cancel in the step DSL | The run's other effects are discarded. Completed steps with a registered compensation are compensated: their `<step>#compensate` steps run one at a time, in reverse completion order (as after `failAndCompensate`, G53), then `Fail` "cancelled: &lt;reason&gt;[; compensations that failed: ...]", which waits until every compensation has closed and no step that was open at the cancel is still open. Such an open step that then completes is compensated too when it was given a compensation (`ctx.step`, `ctx.async` or `ctx.forEachChunk`); one that fails needs none. The first cancel's reason wins; later cancels are recorded (not ignored) while `CANCELLING` |
| G47 | `CANCELLING` | A cancel was recorded and the instance has not stopped (also for Decider definitions that ignore the cancel). It is not a stopped status; `terminate` is still allowed |
| G48 | Options of a compensation step | `<step>#compensate` runs with `ActivityOptions.defaults()` |
| G49 | Limits | `maxScheduledPerTransition` 1000 and `maxPayloadBytes` 256 KiB of JSON (`WorkflowJson.mapper()`, the bare payload): the input, a signal, each new activity request, an activity result and the workflow result. A breach in a transition throws `WorkflowLimitExceededException` (an `IllegalArgumentException`) to the caller with nothing recorded. A queued transition that breaches is dead-lettered on its first delivery by both `PostgresqlDurableQueues` and the shard-owned queues (since #85 their `DurableQueues` adapter applies the same built-in permanent-error list), unless the `MessageDeliveryErrorHandler` of the engine's redelivery policy answers `MessageDeliveryVerdict.RETRY` for it, as `alwaysRetryOn(...)` does for the types it lists (`alwaysRetry()` does not). Recover by raising the limit or fixing the definition, then resurrecting the message. An oversized activity result is a non-retryable `ActivityFailed` (a transactional activity's writes roll back with it); an oversized `completeActivity` result is thrown to its caller. An activity failure, thrown by the activity or given to `failActivity`, is never refused for its size, as that would leave the step open: a message above 4,096 characters, or an exception type above 512, is cut to at most that length, ending in `[cut from <n> characters]` (`TransitionLimits.bounded`, fixed lengths). The definition decides on the cut text; `nonRetryable` is matched against the uncut exception type. In-memory loops and shadow runs enforce no limits; the maximum length of a signal id is not one of these and holds in a shadow run too (G156) |
| G50 | Rollback-only activities | A separate unit of work on its own virtual thread, always rolled back. An engine-wide `EventStoreInterceptor` (first in order), keyed by that unit of work's identity, refuses an append before a `global_order` is drawn, so the event table gets no hole. The refusal is non-retryable and fails the attempt even if the activity swallows it. The result is recorded like a transactional activity's. While it runs it holds a second pooled connection, so the pool needs at least two connections per parallel consumer on top of what the queues keep |
| G51 | A step the run reaches for the first time after a cancel | Not scheduled: after a cancel the run's own effects are discarded, so only compensations and the steps already open at the cancel remain. Intended (maintainer, 2026-12-11) |
| G52 | A cancel while a failure is being compensated | The compensations go on unchanged and the workflow fails with the original failure reason, the cancel noted after it: "&lt;failure reason&gt; (cancel requested: &lt;reason&gt;)" (maintainer, 2026-12-11). Added later by the review fix for F-097: the wait for the steps open at the failure (G53) goes on unchanged too |
| G53 | Compensations run one at a time | After `failAndCompensate`, an uncaught step failure or a cancel, the DSL schedules the next `<step>#compensate` only once the previous one has completed or failed, in reverse completion order; this replaces the earlier behaviour of scheduling them all in one transition and running them concurrently. A compensation that fails with its retries exhausted does not stop the following ones; the `Fail` reason names it. A step that was open at a cancel and completes while a compensation runs is compensated after that one. The journal records no scheduling, so the DSL derives the running compensation on every transition from the newest compensation result (maintainer, 2026-12-11). Added later by the review fix for F-097: a failure waits, as a cancel does (G46), for the parallel steps the run had scheduled and that have not closed (`async`, `forEachChunk`, the losers of an `any`): `Fail` follows only once they and every compensation have closed, so a parallel step that never closes holds it back until an operator terminates the instance. Such a step that completes while a compensation runs is compensated after that one when it was given a compensation |
| G54 | Adding non-retryable types to a schedule | `RetrySchedule.withNonRetryable(Class<? extends Throwable>...)` returns a copy with the types added to the existing ones; the schedule it is called on is unchanged. E1's `PARSE_RETRY` is `RetrySchedule.defaults().withNonRetryable(MalformedReconciliationFileException.class)` (maintainer, 2026-12-11) |
| G55 | E1's match step at scale | Bounded memory: the staged lines are read through a server-side cursor (fetch size 10 000) on a connection of their own, opened with `Jdbi.open()` (a nested `inTransaction` would reuse the thread's handle), and the commands are inserted 1 000 at a time on the writing transaction's connection, so no statement runs on a connection with an open cursor. The match therefore holds two pooled connections while it runs. The maintainer required bounded memory (2026-12-11); the cursor on a second connection is the implementer's choice of how |
| G56 | What the E1 gate's "no hole" means | No `global_order` hole anywhere in the `Accounts` event table at the end of the gate, and the `Accounts` reader reports `oldest_candidate_age` 0 throughout steps 4-5 (the rollback-only dry run draws no `global_order`). The step-4-5 window is read from the history: from the match step's `ActivityCompleted` to the first apply's `ActivityScheduled` (G58). Step 7 is hole free because a drifting apply appends nothing (G57). Before G57 the gate allowed holes after step 7: measured, every one came from an apply whose unit of work lost an optimistic append at commit to the background load on a later account of its chunk and rolled back the appends before it (one gate run: 3 such applies, 1 609 holes; none from the transition retry, queue redelivery, the background writer or the dry run) |
| G57 | E1's apply detects drift before it appends | `ApplyChunkActivity` locks the event log's stream head row of every account in the chunk in one statement (`SELECT aggregate_id, version FROM <head table> WHERE aggregate_id = ANY(?) ORDER BY aggregate_id FOR UPDATE`; `version` is the stream's last event order) and compares each with the previewed order. Any difference: the chunk is reported as drifted and nothing is appended. Otherwise the locks are held until the transition commits, so the appends at commit cannot lose; a concurrent writer of one of those accounts waits and then loses its own optimistic check, which draws no `global_order` (the event log moves the head row before it inserts). Locking in account order keeps two applies from deadlocking. No race window remains for writers that go through the event log; what is left is any other rollback of the apply's unit of work after its appends (a failed commit, a lost connection), as with any append. Cost: a background writer of a locked account waits up to one apply's commit. The example reads the head table by name (`EventLogAggregateEventStreamConfiguration.tables.headTable()`): the event log has no public "lock these streams" call |
| G58 | Transactional activities record no `ActivityStarted` | Intended. A transactional (or rollback-only) activity runs inside its `RunActivity` transition and is recorded with the outcome in the same transaction; it has no claim, lease or deadline, so there is nothing for an `ActivityStarted` to fence. Only external and asynchronous activities, which run outside the transition, record one (G35) |

## Settled in phase 6 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G59 | What maintains `wf_instances` | One `ViewProjection` per `wf_<name>` aggregate type (subscriber `wf-instances-view`, `CONTIGUOUS`, exclusive), with `UnitOfWorkPageTransactions` on the engine's unit-of-work factory, so the row update commits with the subscription's resume point (exactly once). Not an `EventLogViewProcessor`, as the design first said: its `@MessageHandler` dispatch is by payload class, and the history events are stored under `wf.*` event names (G32), which it cannot route; also, the view needs whole pages, so it reads each touched instance's history once per page, in the same transaction as the row writes and the resume point; `ViewProjection` with `UnitOfWorkPageTransactions` gives exactly that on the engine's own unit-of-work factory |
| G60 | A row is never ahead of the history | Per page, per touched stream, the view loads the history only up to the newest event order the page delivered (`EventLogHistoryStore.load(type, streamId, upTo)`) and derives the row from that prefix; `history_size` records the prefix length. A row therefore describes a history that exists, never one still being written |
| G61 | No overwrite with older data | The upsert replaces a row only from the same or a newer generation with a `history_size` at least the stored one, so a redelivered or replayed page cannot move a row backwards |
| G62 | The status rule | One derivation, `HistoryView.reportedStatus()` / `toStatus(id, generation)`, shared by `status(...)` and the view: a stopped instance reports its stop (`COMPLETED`, `FAILED`, `TERMINATED`, `DIVERGED`); otherwise `CANCELLING` after a recorded cancel, `RUNNING` with an open step, `WAITING_TIMER` with a pending timer, `WAITING_SIGNAL` with neither. `status(...)` used to say `RUNNING` for the two waits |
| G63 | The row fields | `type_name`, `workflow_id` (primary key together), `version`, `generation`, `status`, `current_step` (the first open step in scheduling order), `attempt` (its current attempt, 0 when none), `last_error`, `next_timer`, `started_at`, `updated_at` (the last history record's time), `business_key`, `history_size`. Indexed by (type, version, status) for the counts, and by (updated_at), (status, updated_at) and (type, updated_at) for the lists and the purge; `business_key` is not indexed (P2) |
| G64 | Rebuild | Per type: one transaction deletes the type's rows and resets its subscription's resume point, and the projection rebuilds them from the start of the history. No global rebuild |
| G65 | The view is exclusive | One instance of the application maintains the view at a time (exclusive subscription with a lease). `Builder.setInstancesView(false)` keeps an engine from starting it |
| G66 | The business key | Optional, given by `start(..., StartOptions.withBusinessKey(key))`, recorded in `WorkflowStarted` as an added, nullable field (written only when present, so older histories read unchanged; the module is unreleased, so the golden document of `WorkflowStarted` gained the field) and copied to `wf_instances.business_key` by the view. Not indexed and not unique (P2). Part of the start's idempotency: a repeated start that gives another business key is refused; one that gives none is not checked (maintainer, 2026-12-11) |
| G67 | How `VERSION_MISSING` is written | Never stored in `wf_instances`. `DurableWorkflowsQueries` overlays it at read time: a row whose `(type, version)` is not registered in this engine's `WorkflowRegistry` and has not stopped reports `VERSION_MISSING`, in results, filters and counts. `countRunningPerVersion` still counts those rows, which is what the phase 7 startup check reads. A direct update would have been overwritten by the view's next page for the instance (maintainer, 2026-12-11) |
| G68 | `~` in a `WorkflowId` | Refused (`IllegalArgumentException`): the stream of a later generation is named `<id>~<n>` (G3), so an id containing `~` could be read as another instance's generation (maintainer, 2026-12-11) |
| G69 | The meters | Installed only when `Builder.setMeterRegistry` is given one (`micrometer-core` is `provided`). `essentials.workflow.transitions` (tags `type`, `outcome` = applied, ignored, diverged, failed, limit; applied, ignored and diverged are counted after commit), `essentials.workflow.activity.attempts` (tags `type`, `activity`, `outcome` = completed, failed, retried, timed_out, lease_lost; counted after commit except lease_lost), `essentials.workflow.transition.retries` (tag `type`; each lost optimistic append that runs again) and the gauge `essentials.workflow.instances` (tags `type`, `version`, `status`, with the `VERSION_MISSING` overlay) refreshed from `countPerVersionAndStatus()` by a daemon thread every 30 seconds (`setInstancesGaugeRefreshInterval`), never by a scrape; a combination with no instances left is removed. Meters are built once and cached; a meter failure is logged and never fails a transition |

## Settled in phase 7 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G70 | Routing | A transition loads the definition of the version recorded in `WorkflowStarted` or the latest `WorkflowUpgraded`, through `HistoryView.type()`. `start(...)` takes the highest version unless one is named |
| G71 | Steps and timers in a `StepIdMap` | One map names steps and timers alike: phase 2 made step and timer ids one shared namespace. A timer with the same name as a renamed or dropped step is renamed or dropped with it (maintainer, 2026-12-11) |
| G72 | `Resume` and upgrade of a `DIVERGED` instance | `Resume` replays the history through the registered definition and re-runs `decide` for the fact that diverged; it appends `WorkflowResumed` plus the effects, or nothing and a WARN when it still diverges. An upgrade of a `DIVERGED` instance does the same under the new version, with the effects after `WorkflowUpgraded` |
| G73 | The replay rule | Facts are replayed in order with their recorded times through an in-memory loop. A refusal is any of: an ignored fact, a divergence, a per-fact effect-set mismatch (scheduled steps by id and request, timers by id, `Complete` by result, `Fail` by kind). Engine records are not compared. A rename onto a step id the history already has is refused as a merge |
| G74 | The instances gauge | Reports 0 for every status of each registered type and version, except `VERSION_MISSING`. Unregistered combinations with no rows disappear |
| G75 | The startup check | Refuses running instances of any type and version this engine does not register, naming type, version and count. That includes an orphaned type, of which no version is registered at all, as *Versioning* point 2 says. Engines that share a database with other types' running instances set `setAllowMissingVersions(true)`, which turns the refusal into a WARN (maintainer, 2026-12-11, amending the first draft, which skipped orphaned types). The check reads `wf_instances`, so it depends on some engine running the view (G65), and the view follows the history asynchronously: an instance started just before the deployment may be missed. An engine whose own view is off logs a WARN at start and still checks what another engine's view has written |
| G76 | No chaining | An upgrade goes directly from the current version to a registered target: v1 to v3 needs a registered 1->3 upgrade, or two upgrades in turn. `upgradeAll(from, toVersion, startAfter, limit)` reads the ids from `wf_instances` (not stopped; `DIVERGED` instances are left to the per-instance upgrade) and upgrades each in its own unit of work. **One range per call:** it examines the first `limit` ids after `startAfter` in id order, so one call, and the HTTP request behind it, is bounded however many instances run. The `UpgradeSummary` holds the exact counts of that range, the first 100 ids of each outcome (`UpgradeSummary.MAX_LISTED_IDS`; a limit of at most 100 lists them all) and `continueAfter`, the `startAfter` of the next call, null when none is left. An instance's id never changes, so an update between two calls neither hides an instance nor shows it twice; one started later with an id before `startAfter` is missed until a run from the first id. The admin API's `limit` defaults to 500 and is clamped to 1000. An instance refused only because an activity attempt is running is reported in `retryLater` only, not also in `refused` (`refused` holds the refusals that need something to change first). A failure of one instance does not stop the others: a broken limit, an instance that no longer exists or a history that cannot be read goes to `refused`; an append that kept losing its race, or any other failure (the database, the commit), goes to `retryLater` with a WARN. In a caller's unit of work, where all instances share one transaction, any other failure is thrown to the caller instead. With this engine's view off, `upgradeAll` logs a WARN and upgrades what another engine's view has written |
| G77 | A message for a dropped step or timer | Logged at DEBUG and counted as `ignored` by the transitions meter. Nothing is appended, as for other stale messages; no `FactIgnored` is written |
| G78 | The idempotency key across a rename | `ActivityContext.idempotencyKey()` is `<type name>:<stream id>:<original step id>`. The stream id is `<workflowId>`, or `<workflowId>~<n>` in generation n > 0 (G3), and the type's version is left out. In each of the three parts `%` is written `%25` and `:` is written `%3A`, so instance `a:b` with step `c` and instance `a` with step `b:c` have different keys. The original step id is the id the step's `ActivityScheduled` was recorded under: after an upgrade the engine reads that stored entry by the position its bookkeeping keeps for the open step (`HistoryView.openStepOrder`, G91, G93). An external system sees the same key on a retry after the rename, so it does not run the side effect twice. An upgrade that drops or renames a step frees its id, and the newer version may schedule another step under it: from the second `ActivityScheduled` recorded under one id in a generation on, the key ends with `:<n>`, the number of that scheduling (`HistoryView.openStepScheduling`, counted from the stored entries and kept in the snapshot). A step that is retried, that `decide` asks for again or whose `RunActivity` a `Resume` queues again gets no new `ActivityScheduled`, so it keeps its key. The causation id of a renamed step's events is that same entry's event id, and the `TimerFired` of a renamed timer names its `TimerStarted` as its cause in the same way (`HistoryView.pendingTimerOrder`). A lease row under the old id (a failed attempt's fence and checkpoint) is moved to the new id by the upgrade, or deleted with a dropped step; no attempt runs then, because the upgrade is refused while one does (maintainer, 2026-12-11) |
| G79 | The time a resumed or upgraded diverged instance decides at | The diverging fact's recorded time, not the time of the `Resume` or upgrade, so timers started by the re-decided effects count from then and may already be due. Accepted: it keeps `decide` deterministic, since a replay of the same history gives the same effects (maintainer, 2026-12-11) |
| G80 | A queue message without `historyOrder` metadata | Read as queued at position 0, so its step or timer id is mapped through every recorded upgrade. Accepted: every message the engine queues carries `historyOrder`, so only a hand-queued message (an operator's `Resume`, which names no step) lacks it (maintainer, 2026-12-11) |
| G81 | A swap rename is an upgrade like any other | A map that swaps two step ids (a->b, b->a) is one-to-one, so the replay's merge refusal (G73) lets it through. `ActivityLeases.carryOver` re-keys the renamed lease rows in two passes (first under a parked id unique to the call, then to the target), so a swap never lands one row on the other's primary key |
| G82 | A crash in the fault gate | the test's `simulateCrash` (G85): the instance's connection requests fail from then on, its server sessions are ended by `application_name` with `pg_terminate_backend`, then its pool is closed and its components stopped only to end their threads. Nothing can write a clean shutdown. The other instance recovers through the queues' message handling timeout and the activity lease |
| G83 | A database restart in the fault gate | Simulated from the `postgres` maintenance database: `ALLOW_CONNECTIONS false` on the application database, every session of it ended with `pg_terminate_backend`, 2 s, then `ALLOW_CONNECTIONS true`. A container restart was not used: Testcontainers maps a new host port on restart, which no running pool would follow |
| G84 | Fault placement in E1 | Through `ReconciliationFaults`, points the E1 activities call (parse started, parse checkpointed, chunk previewed before its rollback, chunk applied before its commit); the engine's `TransitionSeams` stay package-private. A crashed node's threads park at the next point they reach, as a dead process runs nothing |
| G85 | Test seams stay out of E1's public API | `ReconciliationFaults` is a package-private interface and the builder's `faults(...)` and `dataSources(...)` are package-private; the crash (G82) moved into the test (`simulateCrash` over `CrashableDataSource`). Real configuration stays public: `nodeName`, `parseLeaseDuration`, `queues`, `engine`, `observer`, `maxPoolSize`, and `registry(...)`, through which a deployment registers a newer version and its `WorkflowUpgrade` (maintainer, 2026-12-11) |
| G86 | A crash waits for no apply to be committing | The fault plan counts each apply that goes on past the fault point as committing until its unit of work commits or rolls back; a crash waits until the victim has none, and the database restart until no node has any, before sessions are ended. Ending a session inside a commit could roll back drawn `global_order`s, a hole the gate would wrongly blame on the engine |
| G87 | A new version is its own class | Version 2 of E1 is a separate class (in the tests, `ReconciliationImportV2`), never a subclass or a hook in version 1: `ReconciliationImport` stays `final`. The registry refuses one class registered for two versions, as `start(Class)` and the upgrade checks resolve by class (maintainer, 2026-12-11) |
| G88 | A version 1-only node in a rolling deploy | It throws `IllegalStateException` on a version 2 transition and the queue redelivers. Accepted: with E1's `fixedBackoff(100 ms, 50)` a message is dead-lettered only if all 51 deliveries, spread over at least 5 s, reach version 1-only nodes: probability p^51 for a share p, 4.4e-16 at p = 1/2. An overlap under 5 s cannot dead-letter at all (maintainer, 2026-12-11). Proven by a test: `ReconciliationUpgradeGateIT.a_version_1_only_node_hands_a_version_2_message_back_for_redelivery_and_the_version_2_node_completes_it` closes the version 2 node so the version 1-only node alone consumes, sees its refusals redelivered with nothing appended, then completes the instance on version 2 |
| G89 | Renames in an upgrade of a waiting instance | One `StepIdMap` may rename a completed step and the pending signal wait (its timer follows the step id) together; the C2 gate does it for `match` and `approval` (maintainer, 2026-12-11) |

## Settled in phase 8 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G90 | Where snapshots are stored | In `wf_snapshots` (`type_name`, `workflow_id`, `generation`, `format`, `history_size`, `view` JSONB, `state` JSONB; primary key on the first three), created by `DurableWorkflowsSchemaContributor`. Not the event store's snapshot support: `AggregateSnapshotRepository` stores one aggregate object per aggregate id, knows no generation, and cannot hold the engine's bookkeeping beside the definition's state. Written by `EventLogDurableWorkflows` in the transaction of the transition that reached it, so a snapshot never describes a history that was rolled back |
| G91 | What a snapshot holds | `HistorySnapshot`: the history size it covers, the version, the engine's bookkeeping (`HistoryView.Memento`: scheduled and closed steps, pending timers, the position in the history of each open step's `ActivityScheduled` and each pending timer's `TimerStarted`, which scheduling under its recorded id each open step is and how often each id was scheduled before the last upgrade (G78), failed attempts, the last `ActivityStarted` per step, status, result, business key, timestamps, the signal ids the generation received and those it was started with (G156), the attempts that have an ignored answer from outside (G105)), every `WorkflowUpgraded` of the prefix with its position (so `UpgradedHistory` maps a queued step or timer id without the prefix), and the definition's state. Rebuilding bookkeeping from snapshot plus tail gives the same view as the full history (`HistorySnapshotsTest`) |
| G92 | Whose state is snapshotted | Only a definition whose `WorkflowDefinition.snapshotState()` is true; false by default, because `evolve` is application code and a snapshot would keep what an older deployment of the same version computed. `StepWorkflow` returns true (final): its state, the `StepJournal`, only records facts and is the engine's own. A state is written only when it and the bookkeeping write and read back to the same JSON; otherwise the instance is not snapshotted |
| G93 | When a snapshot is not used | A row of another `WorkflowSnapshots.FORMAT`, a row that does not parse or whose state class does not read back, a history whose entry at `history_size - 1` is missing or carries another timestamp than the snapshot's last one, a tail that holds a `WorkflowUpgraded` (an upgrade renames step ids in the entries before it), and a definition of another version than the snapshot's: each falls back to folding the full history (logged as a WARN where the row is broken). `SnapshottedHistory` is the whole history as a `List`; reading an entry the snapshot covers loads the full history once, so the paths that need the prefix (for example an upgrade, the resume of a diverged instance, or a repeated start, which compares the recorded input) stay correct. The start of an open step or a pending timer that the snapshot covers is needed on every attempt (its event id as the cause, and the original id of a renamed step), so the engine reads that one entry by its position in the snapshot's bookkeeping instead |
| G94 | `maxHistoryEvents` | 10 000 by default (`setMaxHistoryEvents`), per generation. Every append except `terminate` and, since G104, a transition that continues as new checks it: a transition, an upgrade, a resume, and the engine's own `ActivityStarted`, `ActivityAttemptFailed` and stale `FactIgnored`. A breach throws `WorkflowLimitExceededException` (`limit()` = `maxHistoryEvents`) pointing to `continueAsNew`, rolls back the transition and, queued, dead-letters like the other limits (G49); `terminate` is always allowed so an operator can end such an instance |
| G95 | The instances view and snapshots | Unchanged for now: the view still reads each touched instance's history prefix (G60). Moving it to snapshots waits for the phase 11 performance gate |
| G96 | Design open question 2, where the DSL's journal lives | Rebuilt from the history on each transition, plus snapshots; the numbers are under *Open questions* |
| G97 | Checking that snapshots do not change behaviour | `ShadowRun.snapshotEvery(n)` runs every transition from a snapshot read back from JSON plus the tail. The equivalence tests run E1 (`ReconciliationImportShadowTest`), E2 (`TradingShadowTest`, through a wrapper that turns `snapshotState` on) and a 64-step DSL flow with a timer and a signal (`HistorySnapshotsTest`) at many intervals and compare outcome and trace with the run from the full history; a unit test also compares the appended entries and the view of single transitions at several snapshot points |
| G98 | How `continueAsNew` runs (phase 8 B) | `Effect.ContinueAsNew(input)` and `throw ctx.continueAsNew(input)` are terminal like `Complete`: an effect after them in the same list diverges. In one transaction (the transition's savepoint) the engine appends `WorkflowContinuedAsNew(input, n+1)` to generation n, appends `WorkflowStarted` with the new input to stream `<id>~<n+1>`, moves the `wf_instance_heads` row to n+1, runs the new generation's first `decide`, delivers the unconsumed signals (G99) and enqueues its effects with generation n+1. A crash anywhere before the commit leaves generation n as it was (`ContinueAsNewIT`). `TransitionLoop.generation(int)` and `HistoryStore.generation(int)` address one generation; the in-memory store and the shadow run support generations too, and a shadow run follows a continue |
| G99 | The old generation's leftovers | Unconsumed signals are carried over: after the `WorkflowStarted` of generation n+1 the engine runs one `SignalReceived` transition per signal, in the order they arrived, with the signal id it had (G156) and at the time of the continue, in the same transaction. `WorkflowDefinition.unconsumedSignals(state)` names them: the step DSL returns those no `awaitSignal` of the run took, a plain Decider returns none unless it overrides the method. When a carried signal makes generation n+1 continue as new too, generation n+2 starts the same way with the signals still unconsumed; a generation that continues on a carried signal without consuming any is refused, as G100 refuses a first `decide`. When the new generation stops otherwise, in its first `decide` or on a carried signal, the signals not yet delivered are recorded there as `FactIgnored`. A signal of a type no wait asks for is carried over by every continue. The rest is abandoned, not cancelled entry by entry: no `TimerCancelled` or step closing is appended, because the generation is closed (`COMPLETED` in its own view) and never read again. Its queue messages (activity runs, deadlines, timers, resumes) carry generation n and are acknowledged and ignored on delivery; an activity attempt still running finishes and its result is ignored the same way. Its lease rows and its snapshot rows (every generation before n+1) are deleted in the continue's transaction. Effects before `ContinueAsNew` in the same decide are recorded in generation n but never run |
| G100 | The new generation's version, business key and first decide | The version generation n ran when it continued (after any upgrade), not the latest registered one: moving to another version stays an explicit upgrade. The business key is carried over, and signal ids are handed on (G156). A first `decide` of the new generation that asks for `ContinueAsNew` again is refused (`IllegalStateException`, the whole transition rolls back): it would continue forever without doing anything |
| G101 | `start` with the same id after a continue | Idempotent against the current generation's `WorkflowStarted`, as the head row names it, and against the original (generation 0) input, so a caller that retries its first `start` gets the type back: either input (and the business key) returns the type, nothing is appended. Another input is refused with a message naming the generation and the types of the current generation's and the given input, not their values (those go to the DEBUG log). Generation 0's history is read only when the current generation's input does not match. `signal`, `cancel`, `terminate`, `status` and `upgrade` read the head row and address the current generation; `completeActivity` and `failActivity` address the generation their `ActivityToken` names (G105) |
| G102 | The instances view across generations | Unchanged machinery from G59-G61: the view parses `<id>~<n>`, keeps one row per type and id, and upserts only from a newer generation or the same generation with at least the stored `history_size`, so a late page of an old generation never overwrites the newer row |
| G103 | Meters for a continue | The transition that continues is counted once with outcome `continued` (`MicrometerWorkflowMeters.TRANSITION_CONTINUED`) |
| G104 | `maxHistoryEvents` and generations | Per generation, as G94; its message names `ctx.continueAsNew(input)` and `Effect.ContinueAsNew(input)`. A transition that continues as new (its last appended entry is `WorkflowContinuedAsNew`) is exempt from the limit, as `terminate` is: it is the way out the limit's message points to, so a generation at the limit can still continue. The fact and the continue are appended to the closing generation, which may then hold up to two entries above the limit; it takes no further transition. The new generation starts with an empty history, and the signals carried over to it (G99) count towards its limit: when they do not fit, the continue is refused |
| G105 | Async completion across generations: the `ActivityToken` | `completeActivity(ActivityToken, result)` / `failActivity(ActivityToken, failure)` replace the (type, id, step, attempt) parameters, which carried no generation: a polling workflow that continues as new schedules the same step ids again from attempt 1, so a late answer of generation n could be taken by generation n+1. `ActivityContext.token()` names type name, workflow id, generation, step id and attempt. Its `toString()` is URL-safe, `wt1.<type>.<workflowId>.<generation>.<stepId>.<attempt>` with the three names in unpadded URL-safe Base64 of their UTF-8 bytes, and `ActivityToken.parse(String)` reads it back (an `IllegalArgumentException` otherwise). It is not signed unless the engine has keys (`wt2`, G111-G113): a webhook reachable from outside authenticates its caller itself. Fencing: a token of the current generation is fenced by attempt as before (G37) and G44 still refuses a non-async step; a token of an older generation is checked against G44 on that generation's history and recorded there as `FactIgnored` (under the head row lock), never applied; when that closed generation is at `maxHistoryEvents` (it may have continued at the limit, G104) the answer is only logged, so a late webhook never fails on a generation that is over. A token stays valid after its attempt has ended, so whoever holds it can post it again and again. In either case (current or older generation) only the first ignored answer to a step's attempt is therefore recorded, whether a result or a failure: a further one is logged at DEBUG, appends nothing and returns normally, so replaying one token cannot fill the history up to `maxHistoryEvents` (G94). `FactIgnored.attempt` holds the attempt the token names (absent for every other ignored fact), and the history view and its snapshot keep which attempts have one. An answer ignored because its attempt had not started yet does not stop the real answer once that attempt runs. The rule covers neither repeated signals (G156) nor invented attempt numbers, which an engine without token keys cannot tell from real ones. A token of a generation the instance has not reached is refused with an `IllegalArgumentException`. The module is unreleased, so the old signatures were replaced, not deprecated |
| G106 | `shadow` from a live instance: what is read | `shadow(type, id)` reads the head row and the current generation's history once, in the caller's unit of work or a new one, without `FOR UPDATE`, and writes nothing (no append, no queue message, no lease, no snapshot, no view row; `LiveShadowIT` compares every table of the schema before and after). Older generations are not read: the shadow starts from the current generation's `WorkflowStarted`. When a continue commits between the two reads, the read generation ends in `WorkflowContinuedAsNew` and the read is repeated for the next one. The run itself is in memory (`ShadowRun.fromHistory`, also usable without a database), so activities never run |
| G107 | Which version a live shadow runs | By default the version the instance runs (its `WorkflowUpgraded` records included), as registered here; an unregistered one is an `IllegalArgumentException`. `shadow(type, id, version)` and `shadow(definitionClass, id)` pick another registered version, `shadow(definition, id)` an unregistered definition of the same type name (a version not deployed yet): the manual pre-deploy check. The history is always read through its recorded upgrades (`UpgradedHistory.map`) before it is replayed |
| G108 | Replay and the divergence check | Every fact of the mapped history is replayed through the chosen version at its recorded time, with its recorded result, in an in-memory loop (the double run on, requests compared with the engine's `RequestEquality.json`, G114). After each fact the replayed effects must be the history's, by the upgrade's rule (G73, now `UpgradeReplay.mismatch`); a fact the version ignores, a divergence, a mismatch, an exception or a `ContinueAsNew` the history lacks stops the run with `ShadowOutcome.Diverged(reason)`, the trace up to that fact and no exception. `ShadowRunResult.replayed()` counts the replayed trace entries. Engine records (attempts, ignored facts) are not replayed |
| G109 | The continuation: open steps, claimed attempts, time | After the replay, every open step (scheduled, no result) is resolved by its stub in scheduling order; `strict`/`lenient` apply. A claimed attempt in progress (`ActivityStarted`, perhaps running at an external service) is treated as open: the stub's answer is the shadow's, the real attempt's result is never awaited or seen. Virtual time starts at the history's last entry: pending timers fire at their recorded due times, scripted signals arrive `after` that start, and `startingAt` may move the start later, never earlier (`IllegalStateException`). `input` and `workflowId` are refused on a live shadow: both are recorded |
| G110 | Which instances can be shadowed | Any instance that exists, read-only: running, waiting, completed, failed, terminated and diverged (revised after phase 8 C; first only running, waiting and completed). The replay is the same for each. An instance stopped by a replayed fact (a `Complete` or `Fail` the definition decides) ends with that outcome. One stopped by an engine record the replay does not reproduce (`WorkflowTerminated`, `WorkflowDiverged`) ends where its history ends, with `ShadowOutcome.Terminated` or `Diverged` carrying the recorded reason; (a `WorkflowFailed` the engine wrote itself is skipped by the replay check since phase 9, G122, and ends the shadow as `Failed`); its open steps are not resolved and the shadow never continues past the stop. When the chosen version diverges from the history first, that divergence is the outcome. An unknown instance is still an `IllegalArgumentException` |
| G111 | Signed activity tokens | Optional HMAC-SHA256 signing (maintainer decision QP-c5ed91473a, "signed but optional"). `Builder.setActivityTokenKeys(ActivityTokenKeys)` takes a current key and optional previous keys, each a key id (1-32 characters of `A-Z a-z 0-9 _ -`) and a secret of at least 32 bytes (`Key.of(id, bytes)` or `Key.ofBase64(id, text)`); `toString()` of keys, key and signer shows key ids only. With keys, `ActivityContext.token()` returns a signed token, `wt2.<keyId>.<type>.<workflowId>.<generation>.<stepId>.<attempt>.<mac>`, where `mac` is the unpadded Base64url HMAC-SHA256 of everything before its dot (so the version, the key id and every field). `ActivityToken` stays a value: a nullable `signature` component (`Signature(keyId, mac)`), `isSigned()`, `unsigned()`; `toString()` gives `wt2` when signed and `wt1` when not, so the string never hides which it is, and a signed token is not `equals` to its unsigned fields. `ActivityToken.parse` reads both forms and verifies nothing; signing and verifying live in `ActivityTokenSigner`. `completeActivity`/`failActivity` verify first, before the payload limit and before any read: a token that does not verify is an `IllegalArgumentException` with the fixed message "The activity token was refused", whatever the reason (unsigned, wrong MAC, unknown key id), and nothing is appended. MACs are compared with `MessageDigest.isEqual`; an unknown key id still costs one MAC. Without keys nothing changes: tokens are `wt1` and every token is accepted, a `wt2` one included (its signature unchecked, so turning signing off does not strand tokens in flight). The Spring Boot starter (phase 10) turns signing on by default from a property |
| G112 | Key rotation | Sign with the new key and keep the old one as a previous key (`ActivityTokenKeys.of(newKey, oldKey)`) until every token it signed has been answered or has timed out (the attempt's `startToCloseTimeout` bounds this); then drop it. A token signed with a previous key verifies; one signed with a dropped key is refused like a forged one. Key ids must be unique within one `ActivityTokenKeys` |
| G113 | Mixed mode | `Builder.setAcceptUnsignedTokens(true)` accepts unsigned `wt1` tokens beside signed ones, for rolling signing out while tokens handed out before it are still in flight. New tokens are signed either way, and a signed token must still verify. Default false; without keys it has no effect. Turn it off once the old tokens are gone |
| G114 | A shadow compares requests like the engine | A live shadow (`ShadowRun.fromHistory`, `DurableWorkflows.shadow(type, id)`) compares requests with `RequestEquality.json(WorkflowJson.mapper())`, the persistent engine's and an upgrade's equality (G4), in the replay check and in its in-memory loop, double run included. Before, it used `typeNameAndEquals`, so a request type without value-based `equals` was reported as diverged although an upgrade would accept it. A shadow from an input (`ShadowRun.of`) keeps `typeNameAndEquals`: its requests are never stored, and a test's request types need not be serializable |

## Settled in phase 9 (2026-12-11)

| # | Question | Settled |
|---|---|---|
| G115 | Where the admin surface lives until release | In unreleased modules (maintainer decision QP-0ce9f12906): the SPI in `durable-workflows` (package `api`), the REST controller in `spring-boot-starter-durable-workflows-admin` (`skipPublishing`). The published admin modules are unchanged; the folding steps for the release that ships durable workflows are in the plan (phase 9) |
| G116 | Roles | `WORKFLOW_READER` (`essentials_workflow_reader`) for reads and shadow runs, `WORKFLOW_WRITER` (`essentials_workflow_writer`) for every change, `ESSENTIALS_ADMIN` for both; checked through `EssentialsSecurityProvider.isAllowed` like the existing SPIs, a missing role is an `EssentialsSecurityException` (403). Plain names in `DurableWorkflowsRoles` until they move into `EssentialsSecurityRoles` |
| G117 | Payload types sent as JSON | Never loaded by name. A type name is looked up by exact class name in an allow-list computed from the registry (`WorkflowPayloadTypes`): signals only the types a registered version of the workflow type lists in the new `WorkflowDefinition.signalTypes()` (empty by default), stub request types only registered activities' request types, stub results only registered `Activity` result types, a shadow input only the chosen definition's `INPUT`; the application may allow more types explicitly (signals and results). Anything else is a 400 naming the allowed types |
| G118 | Retry now and resume | One engine call, `DurableWorkflows.resume(type, id)`, queues a `Resume` for the current generation (G30, G72). The API's `retryNow` refuses a stopped or diverged instance; `resumeDiverged` refuses one that has not diverged. A step waiting for its retry backoff runs at once; the delayed `RunActivity` of the same attempt is then stale |
| G119 | Reading an instance | From its history, not the view (`DurableWorkflows.history(type, id)`, the current generation, as stored): the status, a timeline (each record with kind `FACT`, `EFFECT` or `ENGINE`, step, attempt, a one-line summary and its payload as JSON with its type) and per step its attempts (claim, failures with the next attempt, the final outcome). `getInstance` reads the history once (`DurableWorkflows.instanceHistory`, which returns it with the status derived from it) and returns **one page of the timeline**, oldest entry first: `offset` and `limit` (REST default 100, clamped to 1000), without an `offset` the last page, and `timelineTotal`, the number of entries in all. JSON is built only for the payloads of that page, and none for a caller without the payload role (G124). The steps and the status always cover the whole generation, so each call still reads all of its history. Lists and counts come from the instances view |
| G120 | The shadow request | `POST /workflows/{type}/shadow`, reader role. `{workflowId?, version? or definitionClass?, input?, stubs: [{requestType, resultType, result} or {requestType, failure}], signals: [{after, payloadType, payload}], mode: STRICT/LENIENT, startingAt?}`; with a `workflowId` a live shadow (no input), otherwise a fresh run from `input`. Returns `{outcome, reason, result, trace: [{at, fact, effects}], unstubbed, replayed}`. A stub `failure` answers with `ShadowStubFailure` carrying the message, or with the named type (G125) |
| G121 | The contract's documentation | The existing controllers carry no annotations; their contract is built in `admin-api-spec` with swagger-core, which needs Jackson 2. The unreleased module ships a hand-written OpenAPI fragment instead, kept in step with the controller by a parity test, and translated into `EssentialsAdminApiSpec` rows when folded |
| G122 | Engine records in the replay check (follow-up of G110) | `WorkflowFailed` carries `byEngine` (written only when true, so the golden document is unchanged). `UpgradeReplay.mismatch`, used by upgrade and shadow, skips a `WorkflowFailed` the engine wrote, so an engine-failed instance shadows as `Failed` with the recorded reason and no longer as `Diverged`. No engine path writes one yet: the limit breaches of G49/G94 roll back instead |
| G123 | A limit breach and `byEngine` | Stays as it is: a breach of the limits of G49/G94 rolls back and the message is dead-lettered; it does not become a `WorkflowFailed` with `byEngine`. The `byEngine` marker (G122) stays in place for a later engine path that fails an instance |
| G124 | Who sees payloads | A new role `WORKFLOW_PAYLOAD_READER` (`essentials_workflow_payload_reader`), modelled on the queues' `QUEUE_PAYLOAD_READER`; `ESSENTIALS_ADMIN` has it. It gates no operation. Without it the instance detail's timeline entries keep `payloadType` and have a `null` `payload`, a shadow run's `result` is `null` and every application payload in its trace, and in the timeline summary of an ignored fact, reads `<redacted TypeName>`. The text the engine writes in a divergence reason names steps and payload types, not payload values (those go to the DEBUG log), because every reader sees it. When the replay of an upgrade, a resume or a live shadow, or an upgrade's payload conversion, throws, the reason names only the exception's class, because its message may hold payload values; the exception with its message and stack trace goes to the DEBUG log. A live shadow whose replay throws `NonDeterministicWorkflowException` is different: its reason says that the version is not deterministic, without the class, and the exception's message goes to the DEBUG log without the stack trace. The messages of a `start` refused for a different input and of `NonDeterministicWorkflowException` hold no payload values either (those go to the DEBUG log), because they can end up in logs and in a queue message's stored delivery error. The steps carry only the request type name and failure messages, so they are unchanged. The stored error of an instance's dead letters is left out and only its exception type given, which is `null` unless the text starts with a package-qualified class name ending in `Exception` or `Error` (G155). The OpenAPI fragment lists the role under `x-payload-roles` on the two operations whose responses carry payloads |
| G125 | A shadow stub's failure type | A stub is `{requestType, failure, exceptionType?}` for a failure (or `{requestType, resultType, result}`). `exceptionType` is a plain string written into `Failure.exceptionType` through `shadow.StubFailure`; no class is loaded from it, so a definition that branches on the failure's type can be shadowed without that class on the class path. Without it the type stays `ShadowStubFailure`. An `exceptionType` without a `failure`, or a blank one, is a 400 |
| G126 | Declaring signal types | Stays with `WorkflowDefinition.signalTypes()` (G117): the step DSL learns which signals a definition awaits only while it runs, so the admin API cannot derive the allow-list from it up front |
| G127 | What "retry now" retries | It re-queues the instance's open steps (G118), so a step waiting for its retry backoff runs at once. It does not re-run a step that failed for good: that failure is a fact the definition has already decided on |
| G130 | Where the Workflows page lives (9B) | A second unreleased module, `spring-boot-starter-durable-workflows-admin-ui` (`skipPublishing`), not the API adapter: it mirrors the published `admin-api`/`admin-ui` split and keeps Thymeleaf out of the REST module. `spring-boot-starter-admin-ui` is unchanged |
| G131 | How it plugs into the console | Through the console's extension point: a `ContributedAdminView` bean (`WorkflowsAdminView`, id `workflows`), registered only when `DurableWorkflowsController` and the console's `ContributedAdminViews` are beans. The console renders its nav entry, section, `workflows.css` and `workflows.js` (under `/essentials-admin/contrib/workflows/`) only for a viewer with `essentials_workflow_reader` (or `essentials_admin`); the script registers the view with `EssentialsAdmin.registerView` and uses only `window.EssentialsAdmin`. A first draft that replaced the console's `@ConditionalOnMissingBean` `AdminUiController` and reached into `admin.js` globals was dropped by the maintainer in favour of this generic extension point |
| G132 | Writer actions in the page | Signal, retry, resume, upgrade, cancel and terminate each go through the console's confirmation dialog; terminate and upgrade-all require typing the instance id or `type@version`. Without the view's `write` capability (`essentials_workflow_writer`) the buttons are disabled with the role in the tooltip; buttons that cannot apply to the status (an ended instance, signal, retry, cancel and terminate of a diverged one, resume of a non-diverged one) are disabled with the reason. Presentation only: the SPI decides |
| G133 | Payloads in the timeline | A timeline payload is shown (collapsed) only when the API returns one; a `payloadType` with a null payload reads "payload not returned", so the payload role needs no page change. Likewise a redacted shadow result shows its `resultType` |

## Settled in phase 10 (2026-12-12)

| # | Question | Settled |
|---|---|---|
| G134 | Where the starter lives | `spring-boot-starter-durable-workflows` (`skipPublishing`, P4), on top of `spring-boot-starter-postgresql-event-log`: it declares no event log, event store, unit-of-work factory or queue bean of its own. `DurableWorkflowsAutoConfiguration` is active with `essentials.workflows.enabled=true` and an `EventLog` bean |
| G135 | How definitions are registered | By class, never as beans (registration layer 1): class names in `essentials.workflows.definitions` (instantiated through the no-argument constructor) and `@Bean WorkflowDefinitionRegistrar` callbacks, which may register a class or an instance they build themselves. A `WorkflowDefinition` bean fails the context at bean-factory post-processing (`WorkflowDefinitionBeanGuard`), naming the bean. Then every `@WorkflowActivity` bean and every `WorkflowUpgrade` bean, in that order |
| G136 | The engine bean | `EventLogDurableWorkflows`, the `DurableWorkflows` bean, built from `essentials.workflows.*` (`EssentialsDurableWorkflowsProperties`, defaults equal to the builder's) with the `DurableQueues` bean, the instances view, `schemaOwnership()` from `essentials.schema.mode`, and Micrometer meters when a `MeterRegistry` exists. Started and stopped by the `LifecycleManager` like every Essentials `Lifecycle`. `DurableWorkflowsSchemaContributor` is a bean, applied by the harness outside `create`. `verify-determinism` takes workflow type names, `*` for all |
| G137 | Activity token signing in the starter | On by default (G111): `essentials.workflows.activity-tokens.keys.<id>=<base64>`, `current-key-id` (optional with one key), `accept-unsigned` (G113), `enabled` (true). Without a key the context refuses to start unless `enabled=false`; the message names the properties, never a secret, and only key ids are logged |
| G138 | The admin module and the starter | `DurableWorkflowsAdminAutoConfiguration` orders itself after the starter (`afterName`) and builds `DurableWorkflowsApi` from its engine and registry |
| G140 | The instances view under Spring transactions | `SpringTransactionAwareEventStoreUnitOfWorkFactory` exposes no Jdbi, so the view's default `UnitOfWorkPageTransactions` cannot be built from it. `Builder.setPageTransactions(PageTransactionSource)` takes the page transactions of the view's projections; the starter passes the event-log starter's `PageTransactionSource` bean (`SpringPageTransactions`). Without it the default is unchanged |
| G141 | Proxied activity beans and the Clock bean in the starter | An `@WorkflowActivity` bean behind an AOP proxy (a CGLIB subclass, e.g. for `@Transactional`, or a JDK proxy) does not carry the annotation or the generic request type on its own class. The starter reads both from the target class (`AopUtils.getTargetClass`, `AnnotatedElementUtils.findMergedAnnotation`) and registers the proxy through `WorkflowRegistry.registerActivity(Object activity, WorkflowActivity annotation, Class<?> requestType)`, so the engine invokes the proxy and the application's advice still applies. JDK proxies are found as `Activity`/`AsyncActivity` beans. A single `java.time.Clock` bean is passed to the engine builder (`setClock`); with none the engine keeps its default; with several the starter uses none and logs one INFO line naming them |
| G139 | A redacted shadow result's type | `ApiShadowResult.resultType`: the class name of a completed run's result, present also when the result is redacted (G124). In the OpenAPI fragment |

## Settled for upgrading data (2026-12-17, built)

From review feedback: should an upgrade also convert data, for example fill in data missing from stored value objects?
Design in *Versioning* point 3b.

| # | Question | Settled |
|---|---|---|
| G142 | Does an upgrade convert payloads? | Yes. `WorkflowUpgrade.payloads()` returns a `PayloadConversion` (default: none) that converts the workflow input, activity requests and results, and signals by type, optionally limited to one step id (the id in the new version) |
| G143 | Converted on every read, or once? | Once, inside the upgrade transition. The converted values are recorded in `WorkflowUpgraded`, and the history is read through them, as it is read through the recorded step id map. Converting on every read was rejected: the upgrade class would have to stay registered for as long as any history that crossed it exists, completed instances included, and editing the conversion would silently change how old histories read |
| G144 | What may a conversion do? | Nothing but compute: no I/O, the same output for the same input. It runs before the replay check, which checks the new version against the converted history. An exception refuses the upgrade and appends nothing |
| G145 | Fetching data the old version never held | A step of the new version (an activity), never part of the conversion. It is placed either at the next fact after the upgrade, which needs no engine change, or right after the upgrade through the new `Fact.Upgraded(from, to)`, which the upgrade transition delivers once the history has been checked. Its effects are appended in the same transition |
| G146 | A step that is pending at the upgrade | Carried over as today. Its worker executes the converted request, and so do its retries, with the activity that handles the converted request: its type is resolved at the upgrade and recorded in `ConvertedPayload.activityType`. Queue messages carry ids only, so they need no conversion |
| G147 | A converted value above `maxPayloadBytes` | Refuses the upgrade in the first cut. Recording it by reference is left for later |
| G148 | Can the old version's payload classes be deleted? | Not by this work. The original records are still deserialised, so the classes stay on the class path. Only the upgrade class itself can be deleted once it has run |
| G149 | Is `Fact.Upgraded` delivered on every upgrade? | Yes, recorded as `UpgradeAnnounced` (stable name `wf.UpgradeAnnounced`) after every `WorkflowUpgraded`; a version with nothing to fetch returns no effects. The alternative, an opt-in per version, was rejected: it would make the history's shape depend on a flag of the definition. `Fact` is sealed, so an exhaustive `switch` over it needs a case for `Upgraded`; the module is unreleased, so that is allowed. The step DSL records it as nothing: step code that needs missing data asks for it where it needs it |
| G150 | The queue position of a message the upgrade transition queues | The messages of effects appended after `WorkflowUpgraded` carry the position after it (`historyOrder`), so they are not mapped through that upgrade's step id map again on arrival. Before, every message of a transition carried the position before the append, and a step the newer version scheduled under an id the map drops would have been acknowledged as ignored |

## Settled for a visual representation (2026-12-17)

From review feedback: a visual representation of a workflow, ideally read as JSON at runtime and shown in the admin UI.

| # | Question | Settled |
|---|---|---|
| G151 | Can a definition be read as JSON and drawn? | No. A definition is code: a Decider's `decide`, or the step DSL's plain Java that is replayed on every transition (D5), so its graph exists only as it runs. What is drawn is an instance's own path, from its history: the admin page's *Flow* card shows one column per transition, headed by the fact that triggered it, with what it decided below (steps with their state and attempts, timers, the end), and a column for an upgrade, divergence, resume, termination or engine failure. It needs no API change: it uses the timeline and steps `getInstance` returns, drawn with HTML and the console's CSS tokens, no library. It draws at most the latest 60 transitions of the timeline page on screen (200 entries; an instance opens on its last page, G119). When the timeline has more pages it says which entries it drew from; paging the timeline redraws it. Rejected for now: a hand-written outline on the definition (nothing keeps it in step with the code) and a declarative builder (reverses D5). Next: the observed flow per version (*Later*) |
| G152 | Testing a new version before upgrading | Two read-only previews, both through the engine's own upgrade transition on an in-memory copy of the history (`shadow.UpgradePreview`, shared with `ShadowRun.upgrade`), so a preview judges the replay as the upgrade it predicts does, but does not apply the engine's limits. `DurableWorkflows.shadowUpgrade(type, id, toVersion)` is `shadow(type, id, toVersion)` with the upgrade registered from the instance's version applied first; the admin shadow of a live instance under another version uses it whenever such an upgrade is registered and reports `upgradeFromVersion`. Before, it replayed without the upgrade, so a step the upgrade renames showed as `DIVERGED` although the upgrade would succeed. `checkUpgradeAll(from, toVersion, startAfter, limit)` is the dry run of `upgradeAll`, over the same ranges and with the same counts, first 100 ids per outcome and `continueAfter` (G76): each instance of the range is counted as would upgrade, would be refused (with the refusal's reason) or retry later (an attempt is running), and nothing is written; admin `GET /workflows/types/{type}/versions/{version}/upgrade-check?toVersion=&startAfter=&limit=`, reader role, and a *Check upgrade* button. While instances are left the console says so, adds up the counts and offers *Continue checking*, as Upgrade all offers *Continue upgrading*. It cannot see what changes after the read, nor does it apply the engine's limits, such as `maxHistoryEvents` and `maxPayloadBytes`, so a clean check does not guarantee a clean upgrade; and unlike `upgradeAll` a call fails as a whole when one history of its range cannot be read. The registered upgrades themselves are shown read-only (`getUpgrades`, admin `GET /workflows/upgrades?type=`, reader role): per upgrade its class, step renames and drops, and one line per payload conversion rule (`PayloadConversion.describe()`), in the console's *Upgrades to* column and in the Check upgrade / Upgrade all dialogs, so what those apply is visible without reading the code. Not covered: a version that is not deployed yet against every instance at once (the *Replay check* below) |
| G153 | How a message of a missing version waits (allow-missing-versions) | The queue handler acknowledges the delivery and, in the same unit of work, queues an identical copy (same payload and metadata, `historyOrder` included) delayed by `RedeliveryPolicy.calculateNextRedeliveryDelay(n)`, which the policy caps at its maximum delay; `n` travels in the metadata key `versionMissingWaits`. The transition has already rolled back to its savepoint, so nothing else is written, and the transition counts as ignored, not failed. Before, the transition threw an `IllegalStateException`, so every hand-back was a failed delivery: once the policy's redeliveries were used up the message was dead-lettered and the instance stalled for good, which a rolling deploy with a version 1-only node reached in seconds (seen in `ReconciliationUpgradeGateIT` on CI). Rejected: `QueuedMessage.markForRedeliveryIn` (on `PostgresqlDurableQueues` it still adds to `redelivery_attempts`, so a later real failure after the version arrives would dead-letter on its first try, and the shard-owned adapter cannot report the attempt count for a backoff) and a separate unbounded policy per queue (the queue has one consumer policy for all its messages). A duplicate copy, if an acknowledgement is lost after the commit, is harmless: every message checks the history and its generation. Only this wait changed: an activity type that is not registered stays an engine-level failure left to the redelivery policy (G5) |

## Settled for retention (2026-12-28)

From the code review: a stopped instance's rows had no retention story.

| # | Question | Settled |
|---|---|---|
| G154 | How the rows of stopped instances are removed | By an explicit call only: `DurableWorkflows.purgeStopped(type, stoppedFor, maxInstances)` deletes the `wf_instances` and `wf_snapshots` rows of `COMPLETED`, `FAILED` and `TERMINATED` instances, within the age and the number the caller gives (*Retention of stopped instances*). The head row and the history stay: the event log has no stream delete, and without the head row a `start` would append to the old history. It is not an admin operation: `DurableWorkflowsApi`, the REST controller and the console do not offer it |

## Settled for dead letters (2026-12-28)

From the code review: an instance whose message was dead-lettered still looked healthy.

| # | Question | Settled |
|---|---|---|
| G155 | How an operator sees that an instance's message was dead-lettered | The status rule (G62) and the history stay as they are: a dead-lettered transition rolled back, so neither shows it. `DurableWorkflows.deadLetters(type, id)` reads the dead letters of `wf:<name>` and returns how many address the instance's current generation, and the stored error of the one queued at the latest history position (of several at that position, the one added last). `getInstance` returns them as `deadLetters`, and the console shows them in a banner on the instance. The read is one page of at most 500 dead letters; `truncated` says that the queue holds more, and the count may then be too low. The error text may hold payload values, so it needs `WORKFLOW_PAYLOAD_READER` (G124); every reader gets its exception type, which is `null` unless the text starts with a package-qualified class name ending in `Exception` or `Error`. `deadLetters` is `null` when the read fails, for example on a dead letter whose stored payload no longer deserializes. Once the cause is fixed, Retry queues the open steps and pending timers again (G30, G118); a diverged instance needs Resume instead. Neither removes a dead letter, so it stays counted until it is resurrected or deleted, also when its work has been done since. The instance list has no filter or badge for it: that needs a marker stored with the instance |

## Settled for redelivered signals (2026-12-28)

From the code review of the step DSL (F-098).

| # | Question | Settled |
|---|---|---|
| G156 | A signal delivered twice, for example by an Inbox | An optional signal id: `signal(type, id, signal, signalId)`, with an overload taking the definition class, and `ShadowRun.signal(after, signal, signalId)`. It is stored on the `SignalReceived` record and is not part of `Fact.SignalReceived`, so definitions do not see it. A repeated id is recorded as `FactIgnored` (reason: the id was already received), whatever its payload, and `signal` returns normally, also when the instance has stopped since. It still fails when the instance's version is not registered in the deployment, or its history is full. Only an id on a `SignalReceived` counts as received, so a signal that was refused can be sent again. The known ids are those the current generation received plus those it was started with (`WorkflowStarted.previousSignalIds`): `continueAsNew` writes the ids the closing generation itself received into the next `WorkflowStarted`, which keeps the list from growing with every generation; after two continues an id counts as new again. A generation that starts and ends within one continue, on a carried signal (G99), does not count: the ids it was started with are handed on with its own. A carried signal keeps its id: it is delivered although `previousSignalIds` names it, and a redelivery is ignored, also when the new generation stopped before the carried signal's turn. `unconsumedSignals` returns payloads, so the engine finds the id among the signals the closed generation received, taking the newest of several equal ones; that reads the closed generation's history once more, only when it received a signal with an id and left a signal unconsumed. A payload the definition changed is delivered without an id, and the original id stays known. A signal without an id is a signal of its own every time, so a redelivery can satisfy a later wait for the same type; the payload then has to say what it answers. The admin API's signal takes no id: each request is one operator action. **Size:** an id is at most 256 characters (`FactDetails.MAX_SIGNAL_ID_LENGTH`); `DurableWorkflows.signal` and `ShadowRun.signal` refuse a longer one with an `IllegalArgumentException` and record nothing. A longer key, such as a URL, is passed as a hash. Only what a sender gives is checked: a longer id already in a history is still replayed, carried over and handed on. `maxPayloadBytes` does not measure ids, so the most `previousSignalIds` can hold, of ids that passed this check, is 256 characters times `maxHistoryEvents`, about 2.5 million characters at the default 10,000, when nearly every entry of the closing generation is a signal with an id of the maximum length. A snapshot holds that list and the ids its own generation received, so up to twice as much. This is accepted: dropping ids would let a redelivery through as a new signal |

## Settled for a return with open parallel steps (2026-12-28)

From the code review of the step DSL (F-423).

| # | Question | Settled |
|---|---|---|
| G157 | A step workflow's `run` returns while a parallel step is still open | `Complete` waits, as `Fail` does (G53): it follows only once every parallel step the run scheduled (`async`, the chunks still running after a caught `forEachChunk` failure, the losers of an `any`) has completed or failed (maintainer, 2026-12-28). Before, the workflow completed at once and the step's result was ignored. The result is the value `run` returned; results that arrive during the wait do not change it, a step that fails then does not fail the workflow, and nothing is compensated. Until then the instance is not stopped: it reports `RUNNING`, and a cancel is taken as at any other point (G46), so it compensates and the workflow fails instead of completing. A parallel step that never closes holds the `Complete` back until an operator terminates the instance: a cancel waits for that step too. Pending timers are not waited for. `ctx.continueAsNew` does not wait: open steps are abandoned (G99). A plain Decider's `Complete` still ends the instance at once |

## Later

Built on the same machinery, out of scope now:

- **Replay check** (the dry-run kind not chosen in D2): run a new definition against every running instance's
  history and report divergences, as a test helper and a CI gate before deploy. For a *deployed* version with a
  registered upgrade this exists as `checkUpgradeAll` (G152); what is left is the check of a definition that is not
  deployed yet, against a copy of production's histories.
- **Plan preview**: a static view of which steps a definition can reach, for the Decider form only.
- **Observed flow per version**: the step-to-step paths of every instance of a version, combined into one graph with
  counts on its edges, read from the histories (a projection, or a bounded scan). It shows the paths taken, never a
  branch no instance has reached yet; the follow-up to the per-instance Flow diagram (G151).
- **Child workflows**: a `StartChild` effect, with the child's completion delivered as a fact to the parent.
- **Declarative flow builder**: a second DSL over the same core (rejected for now under D5).

Instance migration was listed here originally. Under D4 it is in scope, as the upgrade path in *Versioning*.

## Implementation plan

**Superseded** by [`../archive/durable-workflows-implementation-plan.md`](../archive/durable-workflows-implementation-plan.md),
which reorders these phases (the step DSL before persistence, the E1 gate after fan-out and the rollback-only activity,
the instances view before versioning) and lists the design gaps to settle first. The original sketch is kept below for
reference.

Each phase ends green on `scripts/fast-verify.sh` and adds its `NEXT_VERSION_RELEASE.md` entry. The module ships as
**preview**, like the event log.

**Phase 0: the examples as tests, before any engine code.** Write E1, E2 and E3 as definitions plus shadow-run tests
against the proposed API. A definition that is awkward to write is an API defect found for free. The engine phases
below then close the gates one at a time:

| Gate | Closed after phase |
|---|---|
| E1 runs end to end on one instance | 3 |
| E3 rewrite passes the webshop's existing behaviour tests | 4 |
| E1 survives every listed fault on two instances | 5 |
| E2 meets the performance gate | 9 |

1. **Core types and the transition engine.** `WorkflowDefinition`, facts, effects, the in-memory transition loop
   (which is also the shadow runner's). Unit tests only, written as given-facts-expect-effects.
2. **Persistence.** Event-log streams, the optimistic transition, the queue and the activity worker, timers. The
   decisive integration test kills an instance between every pair of statements of a transition and checks that the
   history, the queue and an in-database activity's write stay consistent.
3. **Activity retries, async completion, cancellation, compensation.**
4. **The step DSL**, with the determinism guard and the suspension-swallowing detection.
5. **Versioning and divergence.** Side-by-side registration and routing by version, the missing-version startup
   check, `WorkflowUpgrade` with step-id maps and the pre-commit replay check, divergence.
6. **Shadow run**, including from a live instance.
7. **Visibility view, admin API (three places), admin UI, meters.**
8. **Starter, `LLM/LLM-durable-workflows.md`, traps, plugin skill support** (an automation slice can be a workflow).
9. **Performance gate.** Transitions per second and step-to-step latency on the trading-demo hardware, against a
   hand-written reactor-plus-queue process as the baseline.
