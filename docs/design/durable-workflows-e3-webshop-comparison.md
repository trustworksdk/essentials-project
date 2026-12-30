# E3: the webshop order flow, event processors against a durable workflow

E3 writes the webshop demo's order flow after placement as a durable workflow, beside the event-processor version
it already had, so that a reader can compare the two on a flow they know. It replaces the question the E1
comparison (`durable-workflows-e1-baseline-comparison.md`) left open: E1 compared the workflow with an aggregate and
a queue written for the occasion, never with what an Essentials team would write first, which is event processors
with their own state. E1's flow is also buried in batch mechanics (chunks, drift rounds); E3's is a plain business
flow.

Both versions live in `examples/essentials-webshop-demo` and are switched by one property,
`webshop-demo.order-flow` (`processors`, the default, or `workflow`, set by the `workflow` profile). They share
every decider, command, event, the gateway port and every view, so both record the same events and the shop page,
the order summary and the warehouse's list look the same either way.

**Headline.** The two are about the same size: 200-odd lines of orchestration each. The difference is where the flow
is. In the workflow version it is one 36-line method that reads top to bottom as the business flow, and the admin
console shows each order's position in it. In the processor version the same flow is the sum of three classes, two
state rows, a to-do view and a scheduled job, and has to be reassembled in the reader's head from the conditions
under which each handler acts. The workflow costs a new set of concepts, a second, slower write path per step
(phase 11 measured 0.76x the baseline's throughput on E2), and plumbing to turn events into signals; the processors
cost nothing new to an Essentials team and remain the simpler choice for a reaction to one event.

## The flow

1. **Placement.** For a card order, ask the gateway for a hold (synchronous) and record `CreditCardHoldPlaced` or
   `CreditCardHoldRejected`. An invoice order needs no hold. A declined hold stops the flow; a person cancels the
   order from the shop page.
2. **The warehouse.** A person packs the order (`OrderPackagingRequested`) or cancels it (`OrderCancelled`).
3. **Capture.** Once packed, record `FundsCaptureRequested` with a derived idempotency key, then ask the gateway for
   the money. The gateway accepts at once (`202`) and answers later on a webhook.
4. **The outcome.** The webhook stores the outcome in an inbox, which records `FundsCaptured` or
   `FundsCaptureFailed`. It may arrive twice, or never; when it has not arrived after
   `webshop-demo.payment.reconcile-captures-after` (15 s), ask the gateway what it knows: record a settled outcome,
   re-send a request it never received, wait on a pending one.
5. **Dispatch.** A person ships the parcel (`OrderShipped`), which is published to Kafka.

## The two versions

### Event processors (default)

| Piece | Kind | What it does |
|---|---|---|
| `HoldFundsOnOrderPlacedPolicy` | `EventLogInboxProcessor` on 3 aggregate types | collects total (`CheckOutRequested`), method (`PaymentDetailsAdded`) and placement (`OrderPlaced`) in its row; when the row is complete work, calls the gateway and sends `PlaceHoldOnCreditCard` |
| `OrderAwaitingHold` | JPA state row | the three facts and the outcome; `outcome` makes redelivery harmless |
| `CaptureFundsWhenPackagedPolicy` | `EventLogInboxProcessor` on 2 aggregate types, two handlers `UnitOfWorkMode.NONE` | collects the authorized amount and packaging in its row; when complete, sends `RequestFundsCapture` in its own unit of work, then calls the gateway with nothing held |
| `OrderAwaitingCapture` | JPA state row | amount, packed, outcome |
| `CaptureReconciler` | `@Scheduled` | every 5 s, asks the gateway about each capture in `captures_awaiting_outcome` older than 15 s |
| `CapturesAwaitingOutcomeProjection` | view (shared) | the reconciler's to-do list; also shown on the shop page, so it stays in both versions |

The order of events across streams is not guaranteed, so each policy keeps a row and every handler ends with the
same question, "is this row complete work now?": whichever event lands last triggers the action. Nothing in the code
says "hold, then wait for packing, then capture"; that sequence emerges from the conditions in `needsHold` and
`needsCapture` and from which events update which row. The time-based step is a separate mechanism (a scheduler
over a view) because there is no event for an answer that never came.

### Durable workflow (`workflow` profile)

All in `fulfilment/workflow/`:

| Piece | What it does |
|---|---|
| `OrderFulfilment` | the flow, one `StepWorkflow` (below) |
| `OrderFulfilmentActivities` | five activities: look up the payment terms, place the hold, record the capture request, request the capture, ask the gateway about an unanswered capture. Each is what the matching policy code does, through the same gateway and commands |
| `OrderFulfilmentMessages` | the input, each activity's request and result, the signals, the result |
| `OrderFulfilmentSignals` | an `EventLogInboxProcessor`: `OrderPlaced` starts an instance (order id = workflow id); `OrderPackagingRequested`, `OrderCancelled`, `FundsCaptured`, `FundsCaptureFailed` and `OrderShipped` become signals, each with the event's id as its signal id |
| `OrderFulfilmentConfiguration` | registers the definition |

The three policies carry `@ProcessorOrderFlow` and the workflow's beans `@WorkflowOrderFlow`
(`config/OrderFlow.kt`); nothing else in the processor version changed.

The workflow file, in full (Kotlin calling the Java step DSL; see "Kotlin and the Java DSL"):

```kotlin
/** How many times the workflow asks the gateway about an unanswered capture before it gives up and fails. */
private const val MAX_RE_ASKS = 20

class OrderFulfilment : StepWorkflow<FulfilOrder, FulfilmentOutcome>() {

    override fun type(): WorkflowType = WorkflowType.of("OrderFulfilment", 1)

    @Suppress("ReturnCount") // each return is one outcome of the order, given at the step of the business flow that decides it
    override fun run(order: FulfilOrder, ctx: StepContext): FulfilmentOutcome {
        val payment = ctx.step("look-up-payment", LookUpPaymentTerms(order.orderId), PaymentTerms::class.java)

        // 1. Reserve the money when the order is placed - card orders only; an invoice needs no hold
        if (payment.byCard) {
            val hold = ctx.step("place-hold", PlaceHold(order.orderId, payment.total), HoldAnswer::class.java)
            if (!hold.authorized) {
                return FulfilmentOutcome.HOLD_DECLINED  // a person cancels the order from the shop page
            }
        }

        // 2. Wait for the warehouse: the order is packed, or a person cancels it first
        val decision = ctx.awaitSignal("warehouse", WarehouseDecision::class.java)
        if (decision is WarehouseDecision.Cancelled) {
            return FulfilmentOutcome.CANCELLED
        }

        // 3. Take the money now the parcel is packed: record the request first, then ask the gateway
        if (payment.byCard) {
            ctx.step("record-capture-request", RecordCaptureRequest(order.orderId, payment.total), Done::class.java)
            ctx.step("request-capture", RequestCapture(order.orderId, payment.total), Done::class.java)

            // 4. Wait for the gateway's answer; when none arrives in time, ask the gateway and wait again
            if (awaitCaptureOutcome(order, payment, ctx) is CaptureSettled.Failed) {
                return FulfilmentOutcome.CAPTURE_FAILED  // the parcel stays on the bench; nothing to undo
            }
        }

        // 5. The parcel leaves
        ctx.awaitSignal("shipped", Shipped::class.java)
        return FulfilmentOutcome.SHIPPED
    }

    private fun awaitCaptureOutcome(order: FulfilOrder, payment: PaymentTerms, ctx: StepContext): CaptureSettled {
        for (round in 1..MAX_RE_ASKS) {
            val outcome = ctx.awaitSignal("capture-outcome-$round", CaptureSettled::class.java, order.reAskCaptureAfter)
            if (outcome.isPresent) {
                return outcome.get()
            }
            ctx.step("ask-gateway-$round", AskGatewayAboutCapture(order.orderId, payment.total), Done::class.java)
        }
        throw ctx.failAndCompensate("No capture outcome for order '${order.orderId}' after $MAX_RE_ASKS re-asks")
    }
}
```

(The file's license header, imports and class comment are left out here; it is 86 lines with them.)

Where the two differ in behaviour, which neither test suite can see because the events are the same:

- **The re-ask is per order, not per sweep.** The workflow starts a timer when it starts waiting; the reconciler
  scans every 5 s and acts on captures older than 15 s, so its re-ask comes 15-20 s after the request. The workflow
  also gives up after 20 re-asks and fails visibly; the reconciler asks forever.
- **The payment terms are read once, from the order summary view.** `OrderPlaced` carries neither the total nor the
  payment method (they are on the basket's and the order's streams). The policy collects them in its row from three
  subscriptions; the workflow's first step reads them from the order summary view, retried until the view has caught
  up with the placement, and the answer is then fixed in the history. It is the one place the workflow version leans
  on a read model's freshness.
- **A declined hold ends the workflow.** The person's later `OrderCancelled` finds it completed and is dropped by
  the signal processor. The processor version has nothing to end.

## Size

Counting method, as in the E1 comparison: lines of code in `src/main` (Kotlin here), excluding the license header,
blank lines, comment and KDoc lines, `package` and `import` lines. Shared code (deciders, commands, events, the
gateway, the views, the webhook endpoint) is excluded from both. The one-line `@ProcessorOrderFlow` added to each
policy for the switch is not counted, nor is the one-line `@Suppress` on `OrderFulfilment.run`.

| | Durable workflow | Event processors |
|---|---|---|
| Flow | `OrderFulfilment` 36 | none: the flow is the sum of the conditions below |
| Step code | `OrderFulfilmentActivities` 91 + `OrderFulfilmentMessages` 24 = 115 | `HoldFundsOnOrderPlacedPolicy` 65 + `CaptureFundsWhenPackagedPolicy` 62 + `CaptureReconciler` 48 = 175 |
| State | none (the history) | `OrderAwaitingHold` 24 + `OrderAwaitingCapture` 20 = 44 |
| Events to signals | `OrderFulfilmentSignals` 55 | none |
| **Orchestration total** | **206** | **219** |
| Wiring (not orchestration) | `OrderFulfilmentConfiguration` 7, `application-workflow.yml` 6 lines of settings, two starter dependencies | none beyond the beans themselves |
| Shared to-do view the scheduler reads | not needed (still shown on the shop page) | `captures_awaiting_outcome`, 63 lines over three files |

The totals are close; the shapes are not. In the workflow version 36 lines answer "what happens to an order?", and
the rest is one adapter per step. In the processor version no part answers it; each part answers "what do I do when
this event arrives?". The event-to-signal adapter (55 lines) is the price of driving the workflow from events the
deciders already record: a workflow written from the start would be signalled where the commands are handled, or
would send the commands itself.

## What each gets without writing it

| | Durable workflow | Event processors |
|---|---|---|
| Where an order is | the admin console's workflow pages and `DurableWorkflows.status`: status (`WAITING_SIGNAL`, `WAITING_TIMER`), the current step, the next timer, the last error, the full history with each step's request and result | inferred from the order summary and the two state rows; nothing records which handler acted, when, or why it did not |
| Timers | `awaitSignal(..., timeout)` and `sleep`, durable, per instance | a `@Scheduled` job over a to-do view, its own interval, and no lock across instances (the reconciler's comment says so) |
| Ordering across streams | the flow waits for what it needs next; a signal that arrives early is kept until a wait takes it | a state row per policy and "complete work?" in every handler |
| Retries | per step, with backoff, recorded with each attempt's failure | the inbox's redelivery policy, per message; a failure after the side effect needs the handler to be idempotent and, here, `UnitOfWorkMode.NONE` to commit before the call |
| No transaction during a gateway call | the default for a non-`transactional` activity | `UnitOfWorkMode.NONE` plus a hand-drawn `withUnitOfWork { }` boundary, which the module's CLAUDE.md warns not to break |
| A dry run | `ShadowRun`: every path, timers included, in about a second without a database (`OrderFulfilmentShadowTest`, 9 scenarios) | only the integration test: `WebshopFlowIT`, about 13 s plus a PostgreSQL container and a Spring context |
| Changing the flow with orders in flight | versions side by side, `upgrade` with a step-id map, a shadow of a live instance before the change | change the handlers and the rows; orders in flight take the new code at their next event, and a row column added later needs `@ColumnDefault` |
| Compensation and cancel | `failAndCompensate`, step compensations, `cancel` with compensation | written by hand |

Compensation is not used here, honestly because the domain has nothing to compensate: the gateway port has no way to
release a hold, and capture is left until the parcel is packed precisely so that a refused capture costs nothing.
Adding a release would add events the processor version does not record. The cancel path is a signal the flow
waits for, not the engine's `cancel`, because a person cancels an order through `sales` (`CancelOrder`), not through
the workflow.

## What each costs

- **New concepts.** The workflow version asks a team to learn the step DSL and its determinism rule (only code
  between steps re-runs; no clock, no services), activities and their retry options, signals, timers, versions and
  the history as a persisted JSON contract (renaming a message class breaks running instances). The processor version
  uses only what the rest of the demo already uses.
- **The plumbing.** Events reach the workflow through an inbox processor that must handle a signal for an instance
  that has not started (retried) or has ended (dropped). The processor version reacts to the events directly.
- **The write path.** Every workflow transition (start, each step's completion, each signal, each timer) locks the
  instance's head row, appends to its history and enqueues the next work; a card order that ships takes eight (the
  start, four step results, three signals), plus the activity attempts' own records. Phase 11
  measured E2 on the trading demo at 1 220 transitions/s against the hand-written baseline's 1 612 steps/s: **0.76x**.
  A webshop's order rate is far below either, but a flow on a hot path pays it per step.
- **A second engine to run.** Its schema (`wf_*` tables), its queues and its meters, and a property set to learn
  (`essentials.workflows.*`). Activity-token signing is turned off in the `workflow` profile because every activity
  completes in-process; a deployment that adds an asynchronous activity sets a key.

## Where the processor version is simpler

- **One reaction to one event.** Publishing `OrderShipped` to Kafka is one inbox processor in both versions; a
  workflow would add a definition, a signal and a history for no gain.
- **No new failure modes.** A processor that throws is retried and then dead-lettered, which the team already
  watches. A workflow adds diverged and failed instances, missing versions and the history contract.
- **Facts arriving in any order, with no "next".** A policy that acts on a combination of facts, whatever order
  they arrive in, is exactly what the "complete work?" row expresses. The workflow has to pick an order to wait in;
  here it can, because the business has one.
- **Debugging with the tools already open.** The processor version's state is a JPA row anyone can query; the
  workflow's is a history read through the engine or the admin console.

## What E3 found

- **An engine defect, fixed in `durable-workflows`.** G4's request equality (`RequestEquality.json`) and the admin
  API's timeline turned payloads into JSON trees with `valueToTree`, which refuses the `writeNumber(String)` that
  the `NumberType` serializer (`Amount`) writes. So every transition that re-issued an open step holding an `Amount`
  (a signal arriving while the gateway call ran) failed, and the order never moved again; the admin console's
  instance page answered 500. Both keep `valueToTree` as the fast path and, only when it throws the token buffer's
  `StreamWriteException`, write the payload as a string and read it back (`WorkflowJson.toTree`); the persisted JSON
  is unchanged. The root cause is outside the engine: the `NumberType` serializer in `types-jackson3` cannot be
  turned into a tree with `valueToTree` at all, a separate fix for `main`. `RequestEqualityTest` fails without the fix. E1 and E2 never put a `NumberType` in a request.
- **Activities are created while the context starts.** The starter's registry instantiates every activity bean before
  the web server has a port, and anything it injects is created then too. The simulated gateway reads
  `local.server.port` when it is created, so it would call the webhook on port 0. The activities take the gateway
  `@Lazy`. Any bean that resolves something from the running server at construction has the same problem.

## Kotlin and the Java DSL

Decision P1 (amended): E3 uses the existing Java step DSL from Kotlin, not a Kotlin DSL. The workflow reads well
enough: `ctx.step("id", Request(...), Result::class.java)` is the only noise, and Kotlin's sealed interfaces and
`is` checks suit the signals. Two things to know: `awaitSignal` with a timeout returns a `java.util.Optional`, so a
lambda cannot `return` from `run` and the code uses `isPresent`/`get()`; and a definition must keep only value-type
fields, so constants are top-level `private const val`s rather than a `companion object`.

## Tests

- `OrderFulfilmentShadowTest`: nine shadow runs (card order end to end, declined hold, invoice order, cancel before
  packing, capture refused, lost webhook chased by two re-asks, no answer ever, waiting for dispatch, snapshots change
  nothing), no database, about a second.
- `AbstractWebshopFlowIT`: the six scenarios of the former `WebshopFlowIT`, run by `WebshopFlowIT` (processors) and
  `WebshopWorkflowFlowIT` (`workflow` profile), each with its own PostgreSQL container so neither version sees the
  other's orders. Same commands, same read-model assertions; each subclass adds its own bookkeeping (the policies'
  rows, or the workflow's status, history and its admin console entry). On one run: `WebshopFlowIT` 6 tests in
  12.7 s, `WebshopWorkflowFlowIT` 6 tests in 18.5 s. The recording gateway checks in both that no unit of work or
  transaction is held during the capture call and that `FundsCaptureRequested` is already committed.
