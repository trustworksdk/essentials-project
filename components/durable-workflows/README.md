# Essentials Components - Durable workflows

Long-running processes written as plain Java that survive crashes, restarts and deployments. The history of each
workflow instance is a stream in the [event log](../postgresql-event-log/README.md), its work and timers are
`DurableQueues` messages, and both commit in the application's own PostgreSQL transactions. There is no separate
workflow server to run.

> **Unreleased.** The module is not on Maven Central. It ships after the event log leaves preview, and its API, settings
> and tables may change until then. To try it, build the repository (`mvn install`) and use the snapshot from `~/.m2`.

- **Steps are durable checkpoints.** After a crash a workflow continues from the first step that has not completed.
- **Database work is exactly once.** A transactional activity commits together with the workflow's progress. A call to
  another system is at least once, with an idempotency key to pass on.
- **Waiting is cheap.** Timers, signals from people or other systems, and asynchronous results hold no thread.
- **Retries, timeouts, compensation (saga) and cancellation** belong to the engine.
- **Versions run side by side**, and a running instance can be upgraded to a newer version.
- **Shadow runs** execute a workflow, or continue a live instance, in memory without writing anything.

It orchestrates work inside one service, like the queues and fenced locks. It is not for orchestration across services.

## Example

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

Each step's request is handled by an activity, the only place where work is done:

```java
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

```java
workflows.start(OrderFulfilment.class, WorkflowId.of("order-42"), new PlaceOrder("order-42", 25_000));
```

The engine calls `run` again from the top on every transition. The code between the steps must therefore be
deterministic: no clock, no random numbers, no service calls. Use `ctx.now()`, `ctx.random()` and `ctx.uuid()`.

## Modules

| Module | What it provides |
|---|---|
| `durable-workflows` | The engine, the step DSL, activities, shadow runs and upgrades. No Spring |
| `spring-boot-starter-durable-workflows` | Auto-configuration on top of `spring-boot-starter-postgresql-event-log` |
| `spring-boot-starter-durable-workflows-admin` | HTTP admin API for workflows, on top of `spring-boot-starter-admin-api` |
| `spring-boot-starter-durable-workflows-admin-ui` | The *Workflows* view of the admin console |

A Spring Boot application adds the starter:

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-durable-workflows</artifactId>
    <version>${essentials.version}</version>
</dependency>
```

```yaml
essentials:
  event-log:
    enabled: true
  workflows:
    enabled: true
    definitions:
      - com.acme.orders.OrderFulfilment
    activity-tokens:
      keys:
        k1: ${WORKFLOW_TOKEN_KEY}      # Base64 of at least 32 random bytes; the application refuses to start without a key
```

Activities are Spring beans annotated `@WorkflowActivity`. A workflow definition is never a bean.

## Documentation

- [LLM-durable-workflows.md](../../LLM/LLM-durable-workflows.md) - the consumer reference: the step DSL, activities, versioning, testing, settings, admin, limits and gotchas
- [Trade reconciliation example](../../examples/durable-workflows-reconciliation/README.md) - a complete Spring Boot application, with a walkthrough and a page to try it
- [docs/design/durable-workflows.md](../../docs/design/durable-workflows.md) - how the engine works and why
- [LLM-postgresql-event-log.md](../../LLM/LLM-postgresql-event-log.md) - the event log it runs on, including the database role it needs
