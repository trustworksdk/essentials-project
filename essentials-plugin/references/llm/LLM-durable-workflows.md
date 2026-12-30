# Durable Workflows (unreleased) - LLM Reference

> Quick reference for LLMs. Durable, versioned, dry-runnable processes on the PostgreSQL event log.
> **Unreleased: these modules are not on Maven Central**, and ship after the event log
> ([LLM-postgresql-event-log.md](LLM-postgresql-event-log.md)) leaves preview. API, settings and tables may change until
> then. Do not add them to a project that depends on released Essentials artifacts; use an `EventProcessor` with
> `DurableQueues` ([LLM-foundation.md](LLM-foundation.md)) there.

## Quick Facts

| Aspect | Details |
|--------|---------|
| **Modules** | `durable-workflows` (engine, no Spring), `spring-boot-starter-durable-workflows`, `spring-boot-starter-durable-workflows-admin` (HTTP API), `spring-boot-starter-durable-workflows-admin-ui` (console view) |
| **GroupId** | `dk.trustworks.essentials.components` |
| **Package** | `dk.trustworks.essentials.components.workflows`, with `.dsl`, `.activity`, `.upgrade`, `.shadow`, `.persistence`, `.api` |
| **Entry points** | `StepWorkflow` (write a workflow), `Activity` / `AsyncActivity` (do work), `DurableWorkflows` (start, signal, cancel), `ShadowRun` (test) |
| **Requires** | The event log engine (`postgresql-event-log`) and `DurableQueues` in the same PostgreSQL database |
| **Storage** | History: event-log aggregate type `wf_<name>`, one stream per instance. Work and timers: queue `wf:<name>`. Tables `wf_instance_heads`, `wf_activity_leases`, `wf_instances` (view), `wf_snapshots` |
| **Guarantee** | Transactional activity: exactly once with the workflow's progress. Any other activity: at least once |
| **Scope** | Intra-service, across the instances of one application. Not for cross-service orchestration |

## TOC

- [When to use it](#when-to-use-it)
- [Enabling it with the starter](#enabling-it-with-the-starter)
- [Writing a workflow](#writing-a-workflow)
- [Activities](#activities)
- [Starting, signalling, cancelling](#starting-signalling-cancelling)
- [Failure, compensation and cancel](#failure-compensation-and-cancel)
- [Versioning](#versioning)
- [Testing with shadow runs](#testing-with-shadow-runs)
- [The Decider form](#the-decider-form)
- [Long histories: continueAsNew](#long-histories-continueasnew)
- [Settings](#settings)
- [Observability](#observability)
- [Admin](#admin)
- [Without Spring](#without-spring)
- [Known limits](#known-limits)
- [Gotchas](#gotchas)
- [See Also](#see-also)

## When to use it

Use a workflow for a process with several steps that must finish although nodes crash, deployments happen or a person
answers days later: an order flow with a payment and an approval, a chunked file import, a settlement that waits for a
date. For a single reaction to one event, an event processor or a queue handler is simpler.

## Enabling it with the starter

```yaml
essentials:
  event-log:
    enabled: true                      # the workflow engine runs on the event log
  workflows:
    enabled: true
    definitions:                       # class names; instantiated through the no-argument constructor
      - com.acme.orders.OrderFulfilment
    activity-tokens:
      keys:
        k1: ${WORKFLOW_TOKEN_KEY}      # Base64 of at least 32 random bytes, from a secret store
```

- **Definitions** come from `essentials.workflows.definitions`, or from a `WorkflowDefinitionRegistrar` bean when a
  definition needs constructor arguments. A `WorkflowDefinition` declared as a Spring bean is refused at startup.
- **Activities** are Spring beans annotated `@WorkflowActivity`; upgrades are `WorkflowUpgrade` beans. All are registered
  automatically.
- **`DurableWorkflowsCustomizer`** beans adjust the engine's builder for what has no property, such as the
  `RedeliveryPolicy`.
- **Activity tokens are signed by default**, and the application refuses to start without a key. Every instance of the
  application needs the same keys. `essentials.workflows.activity-tokens.enabled=false` turns signing off.
- The tables follow `essentials.schema.mode`.

```java
@Bean
WorkflowDefinitionRegistrar workflowDefinitions(OrderProperties properties) {
    return definitions -> definitions.register(new OrderFulfilment(properties.approvalTimeout()));
}
```

## Writing a workflow

Extend `StepWorkflow<INPUT, RESULT>` and write the process as one method:

```java
public final class OrderFulfilment extends StepWorkflow<PlaceOrder, Fulfilled> {
    @Override
    public WorkflowType type() {
        return WorkflowType.of("OrderFulfilment", 1);
    }

    @Override
    protected Fulfilled run(PlaceOrder order, StepContext ctx) {
        var reservation = ctx.step("reserve", new ReserveStock(order.orderId()), Reservation.class,
                                   r -> new ReleaseStock(r.reservationId()));       // compensation

        if (order.amount() > 10_000) {
            var approval = ctx.awaitSignal("approval", Approved.class, Duration.ofDays(3));
            if (approval.isEmpty()) {
                throw ctx.failAndCompensate("not approved in time");                // releases the stock, then fails
            }
        }

        var payment = ctx.step("charge", new ChargeCard(order.orderId(), order.amount()), PaymentCaptured.class,
                               ActivityOptions.defaults().withRetry(RetrySchedule.defaults().withMaxAttempts(5)));
        return new Fulfilled(reservation.reservationId(), payment.paymentId());
    }
}
```

The engine calls `run` **again from the top on every transition**. A step whose result is in the history returns it at
once; the first step without a result suspends the run. That gives three rules:

1. **The code between steps is deterministic and has no side effects.** No `Instant.now()`, `UUID.randomUUID()`, I/O or
   service call, and no logging that must appear once. Use `ctx.now()`, `ctx.random()` and `ctx.uuid()`, which answer the
   same on every re-run.
2. **Step ids are a contract.** Each is unique within the instance and computed only from the input and earlier results.
   Using one id twice in a run fails the transition.
3. **A definition holds only final fields of value types**: primitives, `String`, enums, records of those, Essentials
   single-value types, `Duration`, immutable collections. Registration refuses anything else.

| `StepContext` method | What it does |
|---|---|
| `step(id, request, resultType[, options][, compensation])` | Runs one activity and returns its result. Throws `StepFailedException` when its retries are exhausted |
| `async(id, request, resultType[, compensation])` | Schedules a step without waiting; returns a `StepHandle` |
| `all(handles...)`, `any(handles...)` | Waits for every handle, or for the first |
| `forEachChunk(id, totalItems, chunkSize, maxParallel, requestForChunk, resultType[, compensation])` | One step per chunk, at most `maxParallel` in flight; results in chunk order |
| `awaitSignal(id, signalType, timeout)` | Waits for a signal; an empty `Optional` when the timeout fires first. Without a timeout argument it waits until one arrives |
| `sleep(id, duration)` | A durable timer |
| `now()`, `random()`, `uuid()`, `workflowId()` | Deterministic replacements for the clock and randomness |
| `throw ctx.failAndCompensate(reason)` | Undoes the completed steps, then fails |
| `throw ctx.continueAsNew(input)` | Ends this generation and starts the next, see [below](#long-histories-continueasnew) |

A run that returns completes the workflow only once every parallel step it scheduled has completed or failed, awaited or
not. A failure during that wait does not fail the workflow, so await a step whose result matters.

**Keep large data in tables.** Requests, results and signals are recorded in the history. Let them carry ids, counts and
totals, and let the activities read and write the rows.

## Activities

An activity is the only place where a workflow does work. The engine routes a step by its **request type**: one activity
per request type, registered under a stable activity type name.

| Kind | Declared with | Guarantee and rule |
|---|---|---|
| **Transactional** | `@WorkflowActivity(value = "…", transactional = true)` | Runs in the transition's transaction, exactly once with the workflow's progress. Writes only through the current unit of work and never calls out |
| **External** (default) | `@WorkflowActivity("…")` | Runs with no transaction open, **at least once**. Make it idempotent with `ctx.idempotencyKey()` |
| **Asynchronous** | implements `AsyncActivity` | `begin` hands the work over and returns; the result arrives later with the activity token. No thread waits |
| **Rollback-only** | `transactional = true, rollbackOnly = true` | A dry run of domain code in a unit of work that is always rolled back. An event-store append inside it is refused (`RollbackOnlyAppendRefusedException`) |

```java
@Component
@WorkflowActivity(value = "Inventory.Reserve", transactional = true)
class ReserveStockActivity implements Activity<ReserveStock, Reservation> {
    private final HandleAwareUnitOfWorkFactory<?> unitOfWorkFactory;

    ReserveStockActivity(HandleAwareUnitOfWorkFactory<?> unitOfWorkFactory) {
        this.unitOfWorkFactory = unitOfWorkFactory;
    }

    @Override
    public Reservation execute(ReserveStock request, ActivityContext ctx) {
        var reservationId = ctx.idempotencyKey();
        unitOfWorkFactory.getRequiredUnitOfWork().handle()
                         .execute("INSERT INTO reservation(id, order_id) VALUES (?, ?)", reservationId, request.orderId());
        return new Reservation(reservationId);
    }
}

@Component
@WorkflowActivity(value = "Payments.Charge", maxConcurrent = 8)
class ChargeCardActivity implements Activity<ChargeCard, PaymentCaptured> {
    private final PaymentGateway gateway;

    ChargeCardActivity(PaymentGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public PaymentCaptured execute(ChargeCard request, ActivityContext ctx) {
        // At least once: the gateway must recognise the key when an attempt is repeated
        return new PaymentCaptured(gateway.charge(request.orderId(), request.amount(), ctx.idempotencyKey()));
    }
}
```

- **`maxConcurrent`** (default 16) caps the running attempts of one activity type per application instance.
- **`ActivityOptions`** per step: `retry`, `startToCloseTimeout` (10 minutes: how long one attempt may take, including the
  wait for an asynchronous result) and `leaseDuration` (1 minute: how long an attempt may go without a heartbeat before
  it is taken over).
- **`RetrySchedule.defaults()`**: 1 second, doubling, at most 5 minutes, 10 attempts. `withNonRetryable(...)` names
  exceptions that fail the step at once; `RetrySchedule.noRetries()` allows one attempt.
- **Long work**: call `ctx.heartbeat(checkpoint)` more often than the lease duration, and start from
  `ctx.lastCheckpoint(Type.class)`, so another instance resumes where a lost attempt stopped. `ActivityLeaseLostException`
  from `heartbeat` means another attempt has started: stop.

**Asynchronous results.** Hand the token to the other system and give it back with the answer:

```java
@Component
@WorkflowActivity("Payments.ChargeAsync")
class ChargeCardAsync implements AsyncActivity<ChargeCard> {
    private final PaymentGateway gateway;

    ChargeCardAsync(PaymentGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public void begin(ChargeCard request, ActivityContext ctx) {
        gateway.startCharge(request.orderId(), request.amount(), ctx.idempotencyKey(), ctx.token().toString());
    }
}

// The webhook (or Inbox handler) that receives the answer
workflows.completeActivity(ActivityToken.parse(token), new PaymentCaptured(paymentId));
```

This class handles `ChargeCard` *instead of* `ChargeCardActivity`; registering both is refused. Report a failure with
`failActivity(token, Failure.of(exception))`. An answer that is too late is recorded as ignored and the call returns
normally.

## Starting, signalling, cancelling

`DurableWorkflows` is the bean to inject. Every call joins the caller's unit of work, or opens its own.

```java
var id = WorkflowId.of("order-42");                                        // usually the business key
workflows.start(OrderFulfilment.class, id, new PlaceOrder("order-42", 25_000));
workflows.signal(OrderFulfilment.class, id, new Approved("anna"), "approval-event-id");
workflows.cancel(OrderFulfilment.class, id, "customer changed their mind");
workflows.status(OrderFulfilment.class, id);                               // Optional<WorkflowStatus>
```

- **`start` is idempotent by id.** The same id with an equal input leaves the running instance as it is; a different
  input is refused. A start made from an event must therefore be a function of the event alone: take dates from the event,
  not the clock, or a redelivery becomes a different start.
- **`start` uses the highest registered version**, unless you pass a `WorkflowType`.
- **Give a signal an id when its sender can repeat it** (an Inbox handler, a webhook). A signal id already received is
  ignored. Without an id, every call is a new signal, and a repeated approval can satisfy a later wait for the same type.
- A signal that arrives before its wait is kept. `awaitSignal` takes the oldest signal of its type that no earlier wait
  took. Signalling an unknown or stopped instance throws `IllegalStateException`.
- **`terminate`** stops the instance at once, with no compensation.
- **`status` reads the history**, so it includes your own uncommitted writes. Lists and counts come from the
  `wf_instances` view, which follows a moment later.

Statuses: `RUNNING`, `WAITING_TIMER`, `WAITING_SIGNAL`, `CANCELLING`, `COMPLETED`, `FAILED`, `TERMINATED`, `DIVERGED`
(the code no longer matches the history) and `VERSION_MISSING` (this deployment lacks the instance's version).

## Failure, compensation and cancel

The last argument of `step`, `async` and `forEachChunk` computes a compensation request from the step's result. The
compensations run when the workflow fails (`failAndCompensate`, or a `StepFailedException` that `run` does not catch) or
is cancelled: one at a time, in reverse completion order, as steps named `<step>#compensate` with retries of their own.
The instance is then `FAILED`.

- A compensation request is an ordinary request: it needs an activity.
- A parallel step without a compensation is waited for but not undone.
- Catch `StepFailedException` in `run` to continue on another path. Catching it also means no compensation runs, unless
  you throw `ctx.failAndCompensate(...)`.
- Any other exception from `run` is treated as a bug: the transition rolls back and nothing is recorded. A direct call
  (`start`, `signal`) throws it to the caller; a queued transition is redelivered until the redelivery policy gives up
  and dead-letters it.

## Versioning

Each version is its own class, and an instance runs the version it started on. **Any change to what a definition asks
for is a new version**: adding, removing, reordering or renaming a step, changing a request or result type or how a request
is built, or changing a branch. Changing the code inside an activity is not, as long as its activity type, request and
result stay the same.

1. Keep `OrderFulfilment` (version 1) registered, and add `OrderFulfilmentV2` returning `WorkflowType.of("OrderFulfilment", 2)`.
   New instances start on version 2 and existing ones finish on version 1.
2. Delete the old class when no instance runs it. An engine refuses to start while instances run on a version it
   does not know. `allow-missing-versions=true` turns that into a warning, and those instances wait.
3. To move running instances, register an upgrade and trigger it:

```java
@Component
final class OrderFulfilmentV1ToV2 implements WorkflowUpgrade {
    @Override public WorkflowType from() { return WorkflowType.of("OrderFulfilment", 1); }
    @Override public WorkflowType to()   { return WorkflowType.of("OrderFulfilment", 2); }

    @Override
    public StepIdMap stepIds() {
        return StepIdMap.builder()
                        .rename("reserve", "reserve-stock")   // same step, new id
                        .build();                             // ids not listed keep their name
    }

    @Override
    public PayloadConversion payloads() {                     // optional: only when a recorded type changed
        return PayloadConversion.builder()
                                .result("reserve-stock", Reservation.class, r -> new ReservationV2(r.reservationId(), "MAIN"))
                                .build();
    }
}
```

`workflows.upgrade(type, id, 2)` upgrades one instance and `upgradeAll(from, 2, startAfter, limit)` a range. Both replay
the recorded history through the new version first and refuse the upgrade when it does not match. `checkUpgradeAll(...)`
and `shadowUpgrade(type, id, 2)` preview the outcome without writing.

**Never rename or move a payload class that a history holds.** The history stores the class names of inputs, requests,
results and signals. Never rename an activity type or a `WorkflowName` that has running instances either.

## Testing with shadow runs

A `ShadowRun` executes the real definition in memory with stubbed activities and a virtual clock. It needs no database:

```java
var result = ShadowRun.of(new OrderFulfilment())
                      .input(new PlaceOrder("order-42", 25_000))
                      .stub(ReserveStock.class, r -> new Reservation("res-1"))
                      .stub(ReleaseStock.class, r -> new StockReleased(r.reservationId()))
                      .stub(ChargeCard.class, r -> new PaymentCaptured("pay-1"))
                      .signal(Duration.ofHours(5), new Approved("anna"))
                      .run();

assertThat(result.outcome()).isEqualTo(new ShadowOutcome.Completed(new Fulfilled("res-1", "pay-1")));
```

- Leave the signal out and the outcome is `Failed("not approved in time")`, after `reserve#compensate` ran.
- Outcomes: `Completed`, `Failed`, `Waiting`, `Diverged`, `Terminated`. `result.trace()` lists every fact with its effects.
- A stub that throws fails the step at once; retries are not simulated. An activity without a stub fails the run unless
  you call `lenient()`.
- `workflows.shadow(type, id)` continues a **live** instance the same way and writes nothing. `shadow(type, id, version)`
  replays it under another version, which checks a new version against real histories before you deploy it.
- `DurableWorkflowRules.definitionsAreDeterministic()` (`foundation-test`) is an ArchUnit rule that finds direct use of
  clocks, randomness, threads and I/O in definitions.

## The Decider form

`StepWorkflow` is a layer over `WorkflowDefinition<INPUT, STATE>`, a pure Decider. Implement it directly for a process
that reacts to events in any order rather than running step after step:

```java
public final class PaymentReminder implements WorkflowDefinition<PaymentReminder.Invoice, PaymentReminder.State> {
    public record Invoice(String invoiceId) {}
    public record State(Invoice invoice, boolean paid) {}
    public record Paid() {}
    public record SendReminder(String invoiceId) {}
    public record ReminderSent() {}

    @Override public WorkflowType type() { return WorkflowType.of("PaymentReminder", 1); }
    @Override public State initialState(Invoice invoice) { return new State(invoice, false); }

    @Override
    public State evolve(State state, Fact fact, Instant at) {
        return fact instanceof SignalReceived(Paid _) ? new State(state.invoice(), true) : state;
    }

    @Override
    public List<Effect> decide(State state, Fact fact, Instant at) {
        return switch (fact) {
            case Started _ -> List.of(startTimer("due", Duration.ofDays(14)));
            case SignalReceived(Paid _) -> List.of(cancelTimer("due"), complete("paid"));
            case TimerFired(var timer) when timer.is("due") -> List.of(schedule("remind", new SendReminder(state.invoice().invoiceId())));
            case ActivityCompleted(var step, var _) when step.is("remind") -> List.of(complete("reminded"));
            case ActivityFailed(var step, var failure) -> List.of(fail(step + " failed: " + failure.message()));
            case CancelRequested(var reason) -> List.of(fail("cancelled: " + reason));
            default -> List.of();
        };
    }
}
```

The record patterns are the nested types of `Fact`, and the effects are static imports from `Effects`. This form does its
own bookkeeping: handle `CancelRequested` and `ActivityFailed` yourself, and override `snapshotState()`,
`unconsumedSignals(...)` and `signalTypes()` when you need snapshots, `ContinueAsNew` or signals through the admin API.

## Long histories: continueAsNew

A generation holds at most `max-history-events` entries (10 000); past that, transitions are refused. A workflow that
polls or loops for a long time ends its generation with `throw ctx.continueAsNew(input)`: the same id starts `run` again
with a fresh history. Signals no wait has taken are carried over. Open steps and pending timers are abandoned, so await
parallel steps first. Idempotency keys differ between generations.

## Settings

All under `essentials.workflows`:

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Turns the starter on; needs `essentials.event-log.enabled=true` |
| `definitions` | empty | Definition class names to register |
| `parallel-consumers` | `4` | Queue consumers per workflow type and application instance |
| `types.<WorkflowName>.parallel-consumers` | global value | Override for one type; an unregistered name refuses to start |
| `max-concurrent-activities` | `256` | Running external and asynchronous attempts per application instance |
| `backpressure-delay` | `500ms` | First wait of an attempt that found no free permit; doubled twice |
| `max-transition-attempts` | `3` | Attempts of a transition that hits a concurrent append before its message is redelivered |
| `max-scheduled-per-transition` | `1000` | Most effects one transition may schedule |
| `max-payload-bytes` | `262144` (256 KiB) | Largest payload, as JSON |
| `max-history-events` | `10000` | Most history entries per generation |
| `snapshot-every` | `100` | History entries between snapshots; `0` turns them off |
| `shutdown-grace-period` | `30s` | How long stopping waits for running attempts |
| `allow-missing-versions` | `false` | Start although running instances need a version that is not registered |
| `verify-determinism` | empty | Type names (or `*`) whose transitions run twice and compare the effects |
| `instances-view.enabled` | `true` | Run the `wf_instances` view here. Some instance of the application must |
| `instances-gauge-refresh-interval` | `30s` | How often the instances gauge is refreshed |
| `worker-id` | JVM runtime name | The name recorded on activity leases |
| `activity-tokens.enabled` | `true` | Sign activity tokens |
| `activity-tokens.keys.<id>` | none | Base64 secret of at least 32 bytes; older keys still verify the tokens they signed |
| `activity-tokens.current-key-id` | the only key | The key that signs new tokens; required with several keys |
| `activity-tokens.accept-unsigned` | `false` | Accept unsigned tokens while signing is rolled out |

## Observability

With a `MeterRegistry` (Micrometer):

| Meter | Tags |
|---|---|
| `essentials.workflow.transitions` | type, outcome (`applied`, `ignored`, `diverged`, `failed`, `limit`, `continued`) |
| `essentials.workflow.activity.attempts` | type, activity, outcome (`completed`, `failed`, `retried`, `timed_out`, `lease_lost`) |
| `essentials.workflow.transition.retries` | type |
| `essentials.workflow.instances` (gauge) | type, version, status |

Alert on `diverged`, and on dead letters of the `wf:<name>` queues. A dead-lettered transition recorded nothing, so the
instance still looks as if it is running; `workflows.deadLetters(type, id)` finds them for one instance.

## Admin

`spring-boot-starter-durable-workflows-admin` adds endpoints under the admin API's base path
(`/api/essentials/admin/v1/workflows/…`): list and inspect instances, signal, cancel, terminate, retry, resume, upgrade,
and run a shadow run. `spring-boot-starter-durable-workflows-admin-ui` adds the *Workflows* view to the console. Both build
on the published admin starters and their security beans, see [LLM-admin-api.md](LLM-admin-api.md).

| Role | Allows |
|---|---|
| `essentials_workflow_reader` | Reads and shadow runs, payloads hidden |
| `essentials_workflow_payload_reader` | Shows payloads as well; allows no operation by itself |
| `essentials_workflow_writer` | Signal, cancel, terminate, retry, resume, upgrade |
| `essentials_admin` | All of the above |

A signal can be sent through the admin API only when the definition lists its class in `signalTypes()`, or the application
allows the type explicitly.

**Retention.** Nothing is deleted automatically. `workflows.purgeStopped(name, Duration.ofDays(90), 500)` removes the
`wf_instances` and `wf_snapshots` rows of stopped instances. Their history and the reservation of their id stay.

## Without Spring

```java
var registry = new WorkflowRegistry().register(OrderFulfilment.class)
                                     .registerActivity(new ReserveStockActivity(unitOfWorkFactory))
                                     .registerActivity(new ChargeCardActivity(gateway));
var workflows = EventLogDurableWorkflows.builder()
                                        .setRegistry(registry)
                                        .setEventStore(eventLogEventStore)
                                        .setDurableQueues(durableQueues)
                                        .build();
workflows.start();      // consumers and the instances view; stop() on shutdown
```

`EventLogDurableWorkflows` creates its tables when built (`SchemaOwnership.COMPONENT`). Pass
`SchemaOwnership.HARNESS` when a schema harness applies the `DurableWorkflowsSchemaContributor`. Token signing is off
until you call `setActivityTokenKeys(...)`.

## Known limits

- One database: the event log, the queues and the workflow tables live in the application's PostgreSQL database.
- A history is never deleted, because the event log cannot delete a stream.
- A `DIVERGED` instance stays stopped until it is resumed under matching code or upgraded.
- There are no child workflows: a workflow cannot start another one as a step and wait for its result.
- The business key (`StartOptions.withBusinessKey`) is for display: not indexed and not unique.

## Gotchas

- ⚠️ **An external activity can run twice.** Pass `ctx.idempotencyKey()` on, or make the activity transactional when it
  only writes to this database.
- ⚠️ **A side effect in `run` repeats on every transition**, and neither the engine nor a shadow run can detect one that
  does not change the steps. Put it in an activity.
- ⚠️ **Never catch `Throwable` or `Error` in `run`.** The engine suspends a run by throwing an `Error`; swallowing it fails
  the transition with `SuspensionSwallowedException`. `catch (Exception e)` does not catch it, but does catch
  `StepFailedException`.
- ⚠️ **Editing a deployed definition without a new version** stops its running instances as `DIVERGED`.
- ⚠️ **An activity that needs `DurableWorkflows`** injects `ObjectProvider<DurableWorkflows>`; a constructor dependency on
  the bean itself is a cycle.
- ⚠️ **A transactional activity must not call other systems**: it holds the instance's lock and a database connection.
- ⚠️ **A rollback-only attempt uses a second pooled connection.** Size the pool for two per parallel consumer.
- ⚠️ **`WorkflowId` refuses `~`**, which the engine uses to number generations.
- ⚠️ **Two waits for the same signal type** are told apart by order only. Name the step in the payload, or use signal ids
  for senders that repeat.

## See Also

- [components/durable-workflows/README.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/durable-workflows/README.md) - module introduction
- [Trade reconciliation example](https://github.com/trustworksdk/essentials-project/blob/0.61.1/examples/durable-workflows-reconciliation/README.md) - a complete Spring Boot application
- [docs/design/durable-workflows.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/design/durable-workflows.md) - design and decisions
- [LLM-postgresql-event-log.md](LLM-postgresql-event-log.md) - the event log engine underneath
- [LLM-foundation.md](LLM-foundation.md) - `DurableQueues`, `UnitOfWork`, Inbox/Outbox
