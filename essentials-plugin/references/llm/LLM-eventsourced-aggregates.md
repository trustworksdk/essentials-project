# EventSourced Aggregates - LLM Reference

> Quick reference for LLMs. For detailed explanations, see [README](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/eventsourced-aggregates/README.md).

## Quick Facts
- **Base package**: `dk.trustworks.essentials.components.eventsourced.aggregates`
- **Purpose**: Event-sourced aggregate patterns for DDD
- **Deps**: postgresql-event-store (EventStore), foundation (UnitOfWork), foundation-types (AggregateType, EventOrder, GlobalEventOrder, ...), immutable-jackson3
- **Status**: WORK-IN-PROGRESS

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>eventsourced-aggregates</artifactId>
</dependency>
```

## TOC
- [Pattern Selection](#pattern-selection)
- [EventStreamDecider (Functional)](#eventstreamdecider-functional)
- [Decider Pattern (Typed Errors)](#decider-pattern-typed-errors)
- [Modern AggregateRoot (OOP)](#modern-aggregateroot-oop)
- [FlexAggregate (Explicit Control)](#flexaggregate-explicit-control)
- [StatefulAggregateRepository](#statefulaggregaterepository)
- [Declaring Aggregates](#declaring-aggregates)
- [Aggregate Snapshots](#aggregate-snapshots)
- [Closing the Books](#closing-the-books)
- [In-Memory Projections](#in-memory-projections)
- [Common Patterns](#common-patterns)
- ⚠️ [Security](#security)

## Pattern Selection

| Pattern | State | Testing | Snapshots | Best For |
|---------|-------|---------|-----------|----------|
| **EventStreamDecider** | Immutable, event stream | Given-When-Then | **No** - full stream per command | Event Modeling, functional, slicing |
| **Decider** | Immutable, external | Result types | Yes (`deciderBasedCommandHandler`) | Typed errors, enterprise |
| **Modern AggregateRoot** | Mutable, internal | Unit tests | Yes (`StatefulAggregateRepository`) | OOP, Spring Boot |
| **Modern + WithState** | Mutable, separated | Unit tests | Yes (`StatefulAggregateRepository`) | Complex state separation |
| **FlexAggregate** | Immutable, internal | Functional | **No** - full stream per load | Explicit event control |
| **Classic AggregateRoot** | Mutable, requires Event base | Unit tests | Yes (`StatefulAggregateRepository`) | Legacy (avoid for new) |

All `StatefulAggregate` patterns use `StatefulAggregateRepository`.

**Snapshots** reach only the `StatefulAggregateRepository` (`setAggregateSnapshotRepository(...)` on its builder) and
the typed-error `Decider` (the `AggregateSnapshotRepository` argument of `CommandHandler.deciderBasedCommandHandler`).
`EventStreamDeciderCommandHandlerAdapter` takes no `AggregateSnapshotRepository` and fetches the aggregate's whole
stream on every command, and so do `FlexAggregateRepository` and Kotlin's `DeciderCommandHandlerAdapter`. For a long
stream on those patterns, keep the stream short instead ([Closing the Books](#closing-the-books)).

---

## EventStreamDecider (Functional)

**Interface**: `dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamDecider`

Pure functional, slice-based, ideal for Event Modeling. Returns single event (or none).

### API
```java
interface EventStreamDecider<COMMAND, EVENT> {
    Optional<EVENT> handle(COMMAND command, List<EVENT> events);
    boolean canHandle(Class<?> command);
}
```

**Parameters**:
- `command`: Command to process
- `events`: Complete event history (loaded from EventStore)

**Returns**:
- `Optional.of(event)` - Success
- `Optional.empty()` - Idempotent/no-op
- Throws exception - Invalid/business validation failed

### Basic Decider
```java
public class CreateOrderDecider implements EventStreamDecider<CreateOrder, OrderEvent> {
    @Override
    public Optional<OrderEvent> handle(CreateOrder cmd, List<OrderEvent> events) {
        requireNonNull(cmd, "command cannot be null");

        // Check idempotency
        if (events.stream().anyMatch(e -> e instanceof OrderCreated)) {
            return Optional.empty();
        }

        return Optional.of(new OrderCreated(cmd.orderId(), cmd.customerId()));
    }

    @Override
    public boolean canHandle(Class<?> command) {
        return CreateOrder.class == command;
    }
}
```

### State Validation with EventStreamEvolver

**Interface**: `dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamEvolver`

Reconstructs state by folding over events (left-fold pattern).

```java
public class ConfirmOrderDecider implements EventStreamDecider<ConfirmOrder, OrderEvent> {
    private final OrderEvolver evolver = new OrderEvolver();

    @Override
    public Optional<OrderEvent> handle(ConfirmOrder cmd, List<OrderEvent> events) {
        Optional<OrderState> state = EventStreamEvolver.applyEvents(evolver, events);

        if (state.isEmpty()) throw new IllegalStateException("Order not found");
        if (state.get().status() == CONFIRMED) return Optional.empty();
        if (!state.get().canBeConfirmed()) throw new IllegalStateException("Invalid status");

        return Optional.of(new OrderConfirmed(cmd.orderId()));
    }

    @Override
    public boolean canHandle(Class<?> command) {
        return ConfirmOrder.class == command;
    }
}

// EventStreamEvolver - reconstructs state
public class OrderEvolver implements EventStreamEvolver<OrderEvent, OrderState> {
    @Override
    public Optional<OrderState> applyEvent(OrderEvent event, Optional<OrderState> current) {
        return switch (event) {
            case OrderCreated e -> Optional.of(OrderState.created(e.orderId(), e.customerId()));
            case OrderConfirmed e -> current.map(s -> s.withStatus(CONFIRMED));
            case OrderShipped e -> current.map(s -> s.withStatus(SHIPPED));
            default -> current;
        };
    }
}
```

**Immutable State Pattern**:
```java
// State as record - inherently immutable
public record OrderState(OrderId orderId, CustomerId customerId, OrderStatus status) {
    public static OrderState created(OrderId id, CustomerId customerId) {
        return new OrderState(id, customerId, PENDING);
    }

    // Return NEW instances
    public OrderState withStatus(OrderStatus newStatus) {
        return new OrderState(orderId, customerId, newStatus);
    }

    public boolean canBeConfirmed() { return status == PENDING; }
}
```

### Spring Boot Wiring

**Dependencies from other modules**:
- `AggregateType`, `AggregateIdSerializer` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `CommandBus` from [reactive](./LLM-reactive.md)

Configure `EventStreamAggregateTypeConfiguration` per `AggregateType`.  
Auto-wiring via `EventStreamDeciderAndAggregateTypeConfigurator`.

**Parameters**:

| Parameter | Purpose | Example |
|-----------|---------|---------|
| `aggregateType` | Aggregate identifier | `AggregateType.of("Orders")` |
| `aggregateIdType` | ID type | `OrderId.class` |
| `aggregateIdSerializer` | Serializer | `AggregateIdSerializer.serializerFor(OrderId.class)` |
| `deciderSupportsAggregateTypeChecker` | Decider filter | `HandlesCommandsThatInheritFromCommandType(OrderCommand.class)` |
| `commandAggregateIdResolver` | Extract ID from cmd | `cmd -> ((OrderCommand) cmd).orderId()` |
| `eventAggregateIdResolver` | Extract ID from event | `event -> ((OrderEvent) event).orderId()` |

```java
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.AggregateIdSerializer;
import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamAggregateTypeConfiguration;
import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamDecider;
import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.EventStreamDeciderSupportsAggregateTypeChecker.HandlesCommandsThatInheritFromCommandType;
import dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.adapters.EventStreamDeciderAndAggregateTypeConfigurator;

@Configuration
public class EventSourcingConfig {
    @Bean
    public EventStreamDeciderAndAggregateTypeConfigurator configurator(
            ConfigurableEventStore<?> eventStore,
            CommandBus commandBus,
            List<EventStreamAggregateTypeConfiguration> configs,
            List<EventStreamDecider<?, ?>> deciders) {
        return new EventStreamDeciderAndAggregateTypeConfigurator(
            eventStore, commandBus, configs, deciders
        );
    }

    @Bean
    public EventStreamAggregateTypeConfiguration ordersConfig() {
        return new EventStreamAggregateTypeConfiguration(
            AggregateType.of("Orders"),
            OrderId.class,
            AggregateIdSerializer.serializerFor(OrderId.class),
            new HandlesCommandsThatInheritFromCommandType(OrderCommand.class),
            cmd -> ((OrderCommand) cmd).orderId(),
            event -> ((OrderEvent) event).orderId()
        );
    }

    @Bean public CreateOrderDecider createOrderDecider() { return new CreateOrderDecider(); }
    @Bean public ConfirmOrderDecider confirmOrderDecider() { return new ConfirmOrderDecider(); }
}
```

Each command type must be handled by exactly one command handler on the `CommandBus`, or every send of it fails
(`MultipleCommandHandlersFoundException`, or the adapter's "Multiple deciders found"). Since 0.60.1 an overlap is
reported at startup, but registration never fails because of it: an overlap that is never sent keeps working.

The command types checked are the ones a decider declares: `implements EventStreamDecider<CreateOrder, …>`, or the
concrete permitted subtypes of a sealed one (`EventStreamDeciderCommandHandlerAdapter.handledCommandTypes()`).

- **Another command handler already handles the type** (another adapter, or an `@CmdHandler`): the `CommandBus` WARNs
  as the adapter is registered (see `CommandBus` in [reactive](./LLM-reactive.md)). The configurator adds the overlap to
  the `EssentialsRunReport`, and also WARNs itself when the bus is not an `AbstractCommandBus`.
- **Two deciders of the same adapter handle the type**: the bus sees only one handler, the adapter, so the configurator
  WARNs about this case itself.

A handler registered *after* the configurator is warned about by the bus alone. The adapter's `toString()` names its
`AggregateType` and deciders, so the exception's handler list is readable.

Since 0.60.1 the configurator also WARNs at construction for every concrete command a **sealed** command type permits
(walked recursively via `getPermittedSubclasses()`) that no command handler on the bus handles - every send of it would
fail with `NoCommandHandlerFoundException`. Checked: the command type of a `HandlesCommandsThatInheritFromCommandType`
aggregate configuration, and a decider's own `COMMAND` type argument when sealed. Every handler the bus lists counts
(`CommandBus.getCommandHandlers()`): adapters of earlier configurators and `@CmdHandler`s registered before. A command
handled only by a handler registered later is still reported. Seal the command root type
(`sealed interface OrderCommand permits ...`) to get the check.

### Command Sending

**Dependencies from other modules**:
- `CommandBus` from [reactive](./LLM-reactive.md) - `dk.trustworks.essentials.reactive.command.CommandBus`
- `UnitOfWorkControllingCommandBusInterceptor` from [foundation](./LLM-foundation.md) - `dk.trustworks.essentials.components.foundation.reactive.command.UnitOfWorkControllingCommandBusInterceptor`

The `CommandBus` should be configured with `UnitOfWorkControllingCommandBusInterceptor` to manage transactions.

```java
@Service
public class OrderService {
    private final CommandBus commandBus;

    public boolean createOrder(OrderId orderId, CustomerId customerId) {
        OrderCreated event = (OrderCreated) commandBus.send(new CreateOrder(orderId, customerId));
        return event != null; // null if idempotent (decider returned Optional.empty())
    }
}
```

**Rejections.** A decider that throws rolls back: `UnitOfWorkControllingCommandBusInterceptor` runs the handler in
`withUnitOfWork`, so its own writes are discarded, an outer `UnitOfWork` it joined is marked rollback-only even if the
caller catches the exception, and under `sendAndDontWait` the command is redelivered (details:
[LLM-reactive.md § When a handler throws](./LLM-reactive.md#when-a-handler-throws-rejections)). Throw for a failure.
A business rejection that must persist is an outcome: emit a rejection event, which is appended and which `send()`
returns.

```java
public Optional<OrderEvent> handle(ConfirmOrder cmd, List<OrderEvent> events) {
    if (/* not confirmable */) return Optional.of(new OrderConfirmationRejected(cmd.orderId(), "no lines"));
    return Optional.of(new OrderConfirmed(cmd.orderId()));
}

var result = (OrderEvent) commandBus.send(new ConfirmOrder(orderId));
if (result instanceof OrderConfirmationRejected rejected) { /* 409/422 with rejected.reason() */ }
```

**Getting the appended `GlobalEventOrder`** (since 0.60.1): `send` returns the event, not the `PersistedEvent`. Wrap
the send in `AppendedEvents.recordDuring(...)` (`postgresql-event-store`, package
`dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`) to receive the `PersistedEvent`s appended
during it - e.g. to await a processor with `awaitProcessed` (see `LLM-postgresql-event-store.md`, *Awaiting a
processor*):

```java
var recorded = AppendedEvents.recordDuring(() -> commandBus.send(new CreateOrder(orderId, customerId)));
OrderCreated event = (OrderCreated) recorded.result();                    // what send returned
orderViewProcessor.awaitProcessed(recorded.lastAppendedEvent().orElseThrow(), Duration.ofSeconds(10));
```

It records at the event store, so it works for every appender - `EventStreamDecider`, decider `CommandHandler`,
`StatefulAggregateRepository`, `FlexAggregateRepository`, Kotlin deciders, direct `appendToStream` - once per event.
Scoped to the calling thread (a `ScopedValue`): it sees `send`, not `sendAsync`/`sendAndDontWait` (their handler runs
on another thread); appends of synchronous subscribers on that thread during the action are included. Recordings nest.
A repository that appends at commit is recorded only when its `UnitOfWork` commits during the action: with the
`UnitOfWorkControllingCommandBusInterceptor` the events are committed when `send` returns; inside an outer
`UnitOfWork`, nothing lazy is appended until it commits - record around that commit, and await only after it.

### Testing with GivenWhenThenScenario

**Class**: `dk.trustworks.essentials.components.eventsourced.aggregates.eventstream.test.GivenWhenThenScenario`

```java
@Test
void shouldCreateOrder() {
    var scenario = new GivenWhenThenScenario<>(new CreateOrderDecider());

    scenario
        .given() // No events
        .when(new CreateOrder(orderId, customerId))
        .then(new OrderCreated(orderId, customerId));
}

@Test
void shouldBeIdempotent() {
    var scenario = new GivenWhenThenScenario<>(new CreateOrderDecider());

    scenario
        .given(new OrderCreated(orderId, customerId))
        .when(new CreateOrder(orderId, customerId))
        .thenExpectNoEvent();
}

@Test
void shouldRejectInvalidTransition() {
    var scenario = new GivenWhenThenScenario<>(new ShipOrderDecider());

    scenario
        .given(new OrderCreated(orderId, customerId))
        .when(new ShipOrder(orderId))
        .thenFailsWithExceptionType(IllegalStateException.class);
}

@Test
void shouldCreateOrderWithCustomAssertions() {
    var scenario = new GivenWhenThenScenario<>(new CreateOrderDecider());

    scenario
        .given()
        .when(new CreateOrder(orderId, customerId))
        .thenAssert(actualEvent -> {
            if (actualEvent == null) throw new AssertionException("Expected event");
            if (!(actualEvent instanceof OrderCreated)) throw new AssertionException("Wrong type");
        });
}
```

**Why Single Event?**

Forces explicit event modeling over implementation steps:

| Anti-pattern | Correct Pattern |
|--------------|-----------------|
| `CreateOrder` → `OrderCreated` + `ProductsAdded` | `OrderWithProductsPlaced` |
| `RegisterCustomer` → `CustomerCreated` + `AddressAdded` | `CustomerRegistered` |

**Test refs**: `EventStreamDeciderTest`, `EventStreamDeciderIT`

---

## Decider Pattern (Typed Errors)

**Interface**: `dk.trustworks.essentials.components.eventsourced.aggregates.decider.Decider`

Pure functional with `HandlerResult<ERROR, EVENT>` instead of exceptions. Can return multiple events.

### API
```java
interface Decider<COMMAND, EVENT, ERROR, STATE>
    extends Handler<COMMAND, EVENT, ERROR, STATE>,
            StateEvolver<EVENT, STATE>,
            InitialStateProvider<STATE>,
            IsStateFinalResolver<STATE> {}

interface Handler<COMMAND, EVENT, ERROR, STATE> {
    HandlerResult<ERROR, EVENT> handle(COMMAND command, STATE state);
}

interface StateEvolver<EVENT, STATE> {
    STATE applyEvent(EVENT event, STATE state);
}

interface InitialStateProvider<STATE> {
    default STATE initialState() { return null; }
}

interface IsStateFinalResolver<STATE> {
    boolean isFinal(STATE state);
}
```

### Implementation
```java
public class OrderDecider implements Decider<OrderCommand, OrderEvent, OrderError, OrderState> {
    @Override
    public HandlerResult<OrderError, OrderEvent> handle(OrderCommand cmd, OrderState state) {
        return switch (cmd) {
            case AddProduct c -> {
                if (state.accepted()) {
                    yield HandlerResult.error(new OrderError.AlreadyAccepted(state.orderId()));
                }
                yield HandlerResult.events(new ProductAdded(state.orderId(), c.productId(), c.quantity()));
            }
            case AcceptOrder c -> {
                if (state.accepted()) yield HandlerResult.events(); // Idempotent
                if (!state.hasProducts()) {
                    yield HandlerResult.error(new OrderError.NoProducts(state.orderId()));
                }
                yield HandlerResult.events(new OrderAccepted(state.orderId()));
            }
        };
    }

    @Override
    public OrderState applyEvent(OrderEvent event, OrderState state) {
        return switch (event) {
            case OrderAdded e -> OrderState.initial(e.orderId());
            case ProductAdded e -> state.withProduct(e.productId(), e.quantity());
            case OrderAccepted e -> state.withAccepted();
        };
    }

    @Override
    public OrderState initialState() { return OrderState.empty(); }

    @Override
    public boolean isFinal(OrderState state) {
        return state.status() == COMPLETED || state.status() == CANCELLED;
    }
}
```

### Typed Errors
```java
// Sealed for exhaustive pattern matching
public sealed interface OrderError {
    record AlreadyAccepted(OrderId orderId) implements OrderError {}
    record NoProducts(OrderId orderId) implements OrderError {}
    record InvalidQuantity(ProductId productId, int quantity) implements OrderError {}
}

// Handling
var result = decider.handle(command, state);
switch (result) {
    case HandlerResult.Success<OrderError, OrderEvent> s -> persistEvents(s.events());
    case HandlerResult.Error<OrderError, OrderEvent> e -> switch (e.error()) {
        case AlreadyAccepted err -> Response.conflict("Already accepted");
        case NoProducts err -> Response.badRequest("No products");
        case InvalidQuantity err -> Response.badRequest("Invalid: " + err.quantity());
    };
}

// Or use fold()
result.fold(error -> handleError(error), events -> persistEvents(events));
```

### Wiring with CommandHandler

**Class**: `dk.trustworks.essentials.components.eventsourced.aggregates.decider.CommandHandler`

**Dependencies from other modules**:
- `AggregateType` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `UnitOfWorkFactory` from [foundation](./LLM-foundation.md)

```java
var commandHandler = CommandHandler.deciderBasedCommandHandler(
    eventStore,
    AggregateType.of("Orders"),
    OrderId.class,
    cmd -> Optional.of(cmd.orderId()),
    event -> Optional.of(event.orderId()),
    snapshotRepository,
    OrderState.class,
    new OrderDecider()
);

// Usage
unitOfWorkFactory.usingUnitOfWork(unitOfWork -> {
    var result = commandHandler.handle(new AddProduct(orderId, productId, 2));
    result.fold(error -> handleError(error), events -> handleSuccess(events));
});
```

⚠️ A `HandlerResult.error(...)` does not throw, but the `CommandHandler` marks the active `UnitOfWork` rollback-only
(ignored for a transaction Spring manages), so every other write in that `UnitOfWork` is discarded too. A rejection that must persist is returned as an event
(`HandlerResult.events(new OrderRejected(...))`), not as an error.

**Test refs**: `DeciderTest`, `DeciderBasedCommandHandlerIT`

---

## Modern AggregateRoot (OOP)

**Class**: `dk.trustworks.essentials.components.eventsourced.aggregates.stateful.modern.AggregateRoot`

Mutable, automatic change tracking. Works with any event type (records, POJOs).

### Basic Pattern
```java
public class Order extends AggregateRoot<OrderId, OrderEvent, Order> {
    private Map<ProductId, Integer> productAndQuantity;
    private boolean accepted;

    public Order() {} // For snapshot deserialization

    // Rehydration constructor
    public Order(OrderId orderId) {
        super(orderId);
    }

    // Business constructor
    public Order(OrderId orderId, CustomerId customerId, int orderNumber) {
        this(orderId);
        apply(new OrderEvent.OrderAdded(orderId, customerId, orderNumber));
    }

    // Command methods
    public void addProduct(ProductId productId, int quantity) {
        if (accepted) throw new IllegalStateException("Order accepted");
        apply(new OrderEvent.ProductAddedToOrder(aggregateId(), productId, quantity));
    }

    public void accept() {
        if (accepted) return; // Idempotent
        apply(new OrderEvent.OrderAccepted(aggregateId()));
    }

    // Event handlers
    @EventHandler
    private void on(OrderEvent.OrderAdded e) {
        productAndQuantity = new HashMap<>();
    }

    @EventHandler
    private void on(OrderEvent.ProductAddedToOrder e) {
        productAndQuantity.merge(e.productId, e.quantity, Integer::sum);
    }

    @EventHandler
    private void on(OrderEvent.OrderAccepted e) {
        accepted = true;
    }
}
```

### WithState Pattern (Separated State)

**Interface**: `dk.trustworks.essentials.components.eventsourced.aggregates.stateful.modern.WithState`

```java
public class Order extends AggregateRoot<OrderId, OrderEvent, Order>
        implements WithState<OrderId, OrderEvent, Order, OrderState> {

    public Order(OrderId orderId) { super(orderId); }

    public Order(OrderId orderId, CustomerId customerId, int orderNumber) {
        super(orderId);
        apply(new OrderEvent.OrderAdded(orderId, customerId, orderNumber));
    }

    public void addProduct(ProductId productId, int quantity) {
        if (state().accepted) throw new IllegalStateException("Order accepted");
        apply(new OrderEvent.ProductAddedToOrder(aggregateId(), productId, quantity));
    }

    @Override
    protected OrderState state() { return super.state(); }
}

// Separate state class
public class OrderState extends AggregateState<OrderId, OrderEvent, Order> {
    Map<ProductId, Integer> productAndQuantity;
    boolean accepted;

    @EventHandler
    private void on(OrderEvent.OrderAdded e) {
        productAndQuantity = new HashMap<>();
    }

    @EventHandler
    private void on(OrderEvent.ProductAddedToOrder e) {
        productAndQuantity.merge(e.productId, e.quantity, Integer::sum);
    }

    @EventHandler
    private void on(OrderEvent.OrderAccepted e) {
        accepted = true;
    }
}
```

**Test refs**: `OrderAggregateRootRepositoryIT`, `OrderAggregateRootWithStateRepositoryIT`

---

## FlexAggregate (Explicit Control)

**Class**: `dk.trustworks.essentials.components.eventsourced.aggregates.flex.FlexAggregate`

**Dependencies from other modules**:
- `AggregateType` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `UnitOfWorkFactory` from [foundation](./LLM-foundation.md)

Command methods return `dk.trustworks.essentials.components.eventsourced.aggregates.EventsToPersist`. Must explicitly persist using `dk.trustworks.essentials.components.eventsourced.aggregates.flex.FlexAggregateRepository`.

```java
public class Order extends FlexAggregate<OrderId, Order> {
    private Map<ProductId, Integer> products;
    private boolean accepted;

    // Static factory - returns events
    public static EventsToPersist<OrderId, Object> createOrder(OrderId id, CustomerId customerId) {
        return newAggregateEvents(id, new OrderAdded(id, customerId));
    }

    // Command methods return EventsToPersist
    public EventsToPersist<OrderId, Object> addProduct(ProductId productId, int quantity) {
        if (accepted) throw new IllegalStateException("Order accepted");
        return events(new ProductAddedToOrder(aggregateId(), productId, quantity));
    }

    public EventsToPersist<OrderId, Object> accept() {
        if (accepted) return noEvents(); // Idempotent
        return events(new OrderAccepted(aggregateId()));
    }

    @EventHandler
    private void on(OrderAdded e) { products = new HashMap<>(); }

    @EventHandler
    private void on(ProductAddedToOrder e) { products.merge(e.productId(), e.quantity(), Integer::sum); }

    @EventHandler
    private void on(OrderAccepted e) { accepted = true; }
}

// Usage - explicit persistence
var repository = FlexAggregateRepository.from(eventStore, AggregateType.of("Orders"),
                                              unitOfWorkFactory, OrderId.class, Order.class);

unitOfWorkFactory.usingUnitOfWork(unitOfWork -> {
    var createEvents = Order.createOrder(orderId, customerId);
    repository.persist(createEvents);

    var order = repository.load(orderId);
    var addEvents = order.addProduct(productId, 2);
    repository.persist(addEvents); // Must explicitly persist
});
```

**Test ref**: `FlexAggregateRepositoryIT`

---

## StatefulAggregateRepository

**Interface**: `dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository`

**Dependencies from other modules**:
- `AggregateType` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `UnitOfWorkFactory` from [foundation](./LLM-foundation.md)

Works with Modern/Classic `AggregateRoot` (with or without `WithState`).

### Setup
```java
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateInstanceFactory;

var ordersRepository = StatefulAggregateRepository.from(
    eventStore,
    AggregateType.of("Orders"),
    StatefulAggregateInstanceFactory.reflectionBasedAggregateRootFactory(),
    Order.class
);

// With snapshots
var ordersRepository = StatefulAggregateRepository.from(
    eventStore,
    AggregateType.of("Orders"),
    StatefulAggregateInstanceFactory.reflectionBasedAggregateRootFactory(),
    Order.class,
    snapshotRepository
);

// With snapshots ONLY when a provider is configured - the common Spring shape.
// Pass the injected Optional straight through instead of branching on it.
var ordersRepository = StatefulAggregateRepository.from(
    eventStore,
    AggregateType.of("Orders"),
    StatefulAggregateInstanceFactory.reflectionBasedAggregateRootFactory(),
    Order.class,
    optionalSnapshotRepositoryProvider     // Optional<AggregateSnapshotRepositoryProvider>
);
```

**Builder** — preferred over picking one of the twelve `from(…)` overloads by argument list:

```java
var ordersRepository = StatefulAggregateRepository.builder(eventStore)
                                                  .setAggregateType(AggregateType.of("Orders"))
                                                  .setAggregateImplementationType(Order.class)
                                                  .setAggregateSnapshotRepositoryProvider(optionalProvider)  // Optional-aware
                                                  .build();
```

| Setter | Required | Default |
|--------|----------|---------|
| `setAggregateType` / `setEventStreamConfiguration` | one of the two | — |
| `setAggregateImplementationType` | yes | — |
| `setAggregateRootInstanceFactory` | no | `reflectionBasedAggregateRootFactory()` |
| `setAggregateIdType` | no | resolved from the implementation type's generic parameters |
| `setAggregateSnapshotRepositoryProvider` / `setAggregateSnapshotRepository` | no | no snapshots |

`setAggregateSnapshotRepositoryProvider` accepts either the value or an `Optional`; an empty `Optional` yields a repository with no snapshot repository attached.

### Usage
```java
// Create
unitOfWorkFactory.usingUnitOfWork(unitOfWork -> {
    var order = new Order(orderId, customerId, 1234);
    ordersRepository.save(order);
});

// Load and modify - auto-persists on commit
unitOfWorkFactory.usingUnitOfWork(unitOfWork -> {
    var order = ordersRepository.load(orderId);
    order.addProduct(productId, 1);
    order.accept();
    // Changes persist automatically on UnitOfWork commit
});

// Optional load
var maybeOrder = unitOfWorkFactory.withUnitOfWork(
    unitOfWork -> ordersRepository.tryLoad(orderId)
);
```

**Test refs**: `StatefulAggregateRepositoryIT`, `TransactionalBehaviorIT`

---

## Declaring Aggregates

**Type**: `dk.trustworks.essentials.components.eventsourced.aggregates.EssentialsAggregateDeclarations`

**Declare every aggregate whose class carries `@AggregateSnapshotPolicy` or `@AggregateClosingBooksPolicy`.** Without a
declaration those annotations do nothing at all: the framework registers them from bean post-processors, which only
observe **Spring beans**, and an aggregate root is not one — a singleton `Order` is meaningless. An undeclared aggregate
therefore reaches no policy registry, the admin API's lifecycle endpoints report nothing, and **no error is raised**.

```java
@Bean
EssentialsAggregateDeclarations tradingAggregates() {
    return EssentialsAggregateDeclarations.builder()
                                          .declare(TRADING_ACCOUNTS,  TradingAccount.class)
                                          .declare(INSTRUMENT_PRICES, InstrumentPrice.class)
                                          .declare(SETTLEMENTS,       Settlement.class)
                                          .build();
}
```

Any number of `EssentialsAggregateDeclarations` beans may exist; all are merged. Declaring one implementation class for
two different `AggregateType`s is rejected — the policy registries are keyed by implementation class, so the second
declaration would silently displace the first.

The Spring Boot starter's `AggregateDeclarationPolicyRegistrar` reads the annotations off each declared class and
registers the descriptors before configuration validation runs. The aggregate type is taken from the annotation's own
`aggregateType()` attribute when set, otherwise from the declaration.

The declaration wins: with the starter's default policy registries, a declared class's annotation is what the registry
answers with, even when the same class is also registered with an explicit `register(...)` or, being a Spring bean
too, by the policy `BeanPostProcessor` - whichever came first. A policy registry bean you supply yourself decides this
itself.

**Test refs**: `EssentialsAggregateDeclarationsTest`, `AggregateDeclarationPolicyRegistrarTest`

---

## Aggregate Snapshots

**Interface**: `dk.trustworks.essentials.components.eventsourced.aggregates.snapshot.AggregateSnapshotRepository`

**Dependencies from other modules**:
- `UnitOfWorkFactory` from [foundation](./LLM-foundation.md)
- `JSONSerializer` / `EssentialsObjectMappers` from [foundation](./LLM-foundation.md) (Jackson 3; value types via [types-jackson3](./LLM-types-jackson.md), immutables via [immutable-jackson3](./LLM-immutable-jackson.md))

Optimize loading for aggregates with many events. Snapshots save state at EventOrder N, then only load events after N.

Used by `StatefulAggregateRepository` and the typed-error `Decider` only - `EventStreamDecider` and `FlexAggregate` always load the full stream (see [Pattern Selection](#pattern-selection)).

### When to Use
| Scenario | Without | With |
|----------|---------|------|
| 500 events | Replay 500 | Snapshot + ~50 |
| Long-lived | Degrades | Consistent |

### Configuration
```java
import dk.trustworks.essentials.components.eventsourced.aggregates.snapshot.*;

var snapshotRepository = new PostgresqlAggregateSnapshotRepository(
    eventStore,
    unitOfWorkFactory,
    jsonSerializer,
    AddNewAggregateSnapshotStrategy.updateWhenBehindByNumberOfEvents(100),
    AggregateSnapshotDeletionStrategy.keepALimitedNumberOfHistoricSnapshots(3)
);

// Async processing
var asyncSnapshot = DelayedAddAndDeleteAggregateSnapshotDelegate.delegateTo(snapshotRepository);
```

### Strategies
| Strategy | Options |
|----------|---------|
| **AddNewAggregateSnapshotStrategy** | `updateWhenBehindByNumberOfEvents(n)` - Every N events<br>`updateOnEachAggregateUpdate()` - Always |
| **AggregateSnapshotDeletionStrategy** | `keepALimitedNumberOfHistoricSnapshots(n)` - Keep last N<br>`keepAllHistoricSnapshots()` - Never delete<br>`deleteAllHistoricSnapshots()` - Only latest |

**Consider first**: ["Closing the Books"](#closing-the-books) pattern to keep streams small.

### Policy-Driven Snapshotting

Alternative to hand-wiring: annotate the aggregate, let the registry/resolver decide. Same `AggregateSnapshotRepository` SPI downstream.

```java
@AggregateSnapshotPolicy(aggregateType = "Orders",
                         mode = SnapshotExecutionMode.ASYNC_DURABLE,
                         everyNEvents = 100,
                         deletionMode = SnapshotDeletionMode.KEEP_LAST_N,
                         keepLastSnapshots = 3)
public class Order extends AggregateRoot<OrderId, OrderEvent, Order> { }
```

| Attribute | Default | Notes |
|-----------|---------|-------|
| `enabled` | `true` | |
| `mode` | `SYNC` | `SYNC` / `ASYNC_IN_MEMORY` / `ASYNC_DURABLE` |
| `everyNEvents` | `100` | |
| `deletionMode` | `DELETE_ALL_HISTORIC` | or `KEEP_LAST_N` |
| `keepLastSnapshots` | `1` | used with `KEEP_LAST_N` |
| `aggregateType` | `""` | |

| Mode | Repository | Crash behaviour |
|------|------------|-----------------|
| `SYNC` | `AsyncAggregateSnapshotRepository` | Written in the same UoW as the events |
| `ASYNC_IN_MEMORY` | `AsyncAggregateSnapshotRepository` | Daemon-thread pool; a crash loses only the snapshot, never events |
| `ASYNC_DURABLE` | `DurableAsyncAggregateSnapshotRepository` | Job row survives a crash; processed by `DurableAsyncSnapshotManager` |

**Durable pipeline types**: `AggregateSnapshotStore` (+ `PostgresqlAggregateSnapshotStore`), `AggregateSnapshotJob`, `AggregateSnapshotJobRepository`, `PostgresqlAggregateSnapshotJobProcessor`, `DurableAsyncSnapshotSettings.defaults()`.

`AggregateSnapshotJobStatus`: `PENDING` → `PROCESSING` (reclaimed after `processingTimeout`, default 5m) → `FAILED` (retried up to `maxRetries`) → `PARKED` (retries exhausted; a re-enqueue **replaces** only `PARKED` rows).

```java
var store = PostgresqlAggregateSnapshotStore.builder()
                                            .setEventStore(eventStore)
                                            .setUnitOfWorkFactory(unitOfWorkFactory)
                                            .setJsonSerializer(jsonSerializer)   // snapshot table name: the default
                                            .build();
var repo  = AsyncAggregateSnapshotRepository.builder()
                                            .setSnapshotStore(store)
                                            .setJsonSerializer(jsonSerializer)
                                            .setAddNewSnapshotStrategy(AddNewAggregateSnapshotStrategy.updateWhenBehindByNumberOfEvents(100))
                                            .setSnapshotDeletionStrategy(AggregateSnapshotDeletionStrategy.keepALimitedNumberOfHistoricSnapshots(3))
                                            .setSettings(AsyncAggregateSnapshotSettings.asynchronous())
                                            .setUnitOfWorkFactory(unitOfWorkFactory)
                                            .build();
repo.start();   // Lifecycle
```

### Spring Boot (snapshots)
Auto-configured by `spring-boot-starter-postgresql-event-store`. **Disabled by default.**
```properties
essentials.eventstore.snapshots.enabled=true
essentials.eventstore.snapshots.default-mode=async-durable
essentials.eventstore.snapshots.default-every-n-events=100
essentials.eventstore.snapshots.default-deletion-mode=keep-last-n
essentials.eventstore.snapshots.default-keep-last-snapshots=3
essentials.eventstore.snapshots.worker-threads=1
essentials.eventstore.snapshots.durable.poll-interval=1s
essentials.eventstore.snapshots.durable.batch-size=25
essentials.eventstore.snapshots.durable.worker-threads=2
essentials.eventstore.snapshots.durable.max-retries=3
essentials.eventstore.snapshots.durable.retry-delay=5s
essentials.eventstore.snapshots.durable.processing-timeout=5m
essentials.eventstore.snapshots.aggregates.Orders.mode=async-in-memory
```
Interval precedence: per-aggregate property > `@AggregateSnapshotPolicy.everyNEvents` (default 100) >
`default-every-n-events` (default 1000; 10 before 0.61.0). Annotations on a non-bean aggregate apply only if it is
declared through `EssentialsAggregateDeclarations`; before 0.61.0 they were silently ignored for repositories built as
beans at startup.
⚠️ `snapshot-table-name` / `durable.job-table-name` are concatenated into SQL — hardcoded values only, see [Security](#security).

**Test refs**: `PostgresqlAggregateSnapshotRepositoryTest`, `PostgresqlAggregateSnapshotRepository_keepALimitedNumberOfHistoricSnapshotsIT`, `AsyncAggregateSnapshotRepositoryTest`, `DurableAsyncAggregateSnapshotRepositoryTest`, `PostgresqlAggregateSnapshotJobProcessorTest`, `PostgresqlAggregateSnapshotStoreIT`

---

## Closing the Books

**Package**: `dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks`

**Dependencies from other modules**:
- `HandleAwareUnitOfWorkFactory` from [foundation](./LLM-foundation.md)
- `FencedLockManager` from [foundation](./LLM-foundation.md) (scheduled scans only)

Snapshots make a long stream cheaper to load; closing the books stops it growing. At a boundary the current stream is closed and a new **generation** opens for the same business entity.

| Type | Role |
|------|------|
| `LogicalAggregateId<ID>` | Stable business id, e.g. `Account-123` |
| `AggregateGeneration<ID>` | `aggregateType`, `logicalAggregateId`, `generation`, `streamAggregateId`, `state`, `openedAt`, `closedAt` |
| `GenerationState` | `OPEN` / `CLOSED` — exactly one `OPEN` at a time |
| `ClosingBooksStreamIdGenerator` | logical id + generation → stream id, e.g. `Account-123#2` |
| `ClosingBooksIdSerializer<ID>` | One `ID ↔ String` mapping, used for **both** closing-books id roles: the logical aggregate id (persisted in `logical_aggregate_id`) and the generation stream id. Use `forType(AccountId.class)` — it derives the strategy for `String`, `UUID`, `enum`, any `SingleValueType` (string- or number-backed), or a type with a `(String)` constructor / static `of(String)` / static `from(String)`, and fails immediately if it cannot. `of(serialize, deserialize)` for anything else, `stringBased()` for raw `String` ids. The `LogicalAggregateId` wrapping is handled by the `serializeLogicalAggregateId` / `deserializeLogicalAggregateId` default methods — never implement those |
| `ClosingBooksGenerationResolver` → `ClosingBooksGenerationRepository` → `ClosingBooksOpenGenerationRepository` | Impls: `InMemoryClosingBooksGenerationResolver` (tests), `PostgresqlClosingBooksGenerationRepository` (table `aggregate_generations`) |

### Declaring a Policy
```java
@AggregateClosingBooksPolicy(aggregateType = "Accounts",
                             triggerMode = ClosingBooksTriggerMode.SCHEDULED_SCAN,
                             defaultPolicy = ClosingBooksDefaultPolicyType.EVENT_COUNT_OR_TIME_BOUNDARY,
                             eventThreshold = 10_000,
                             timeBoundary = ClosingBooksTimeBoundary.END_OF_MONTH,
                             zoneId = "Europe/Copenhagen")
public class Account extends AggregateRoot<String, AccountEvent, Account> implements HasClosingBooksPeriodId {
    @Override public String closingBooksPeriodId() { return currentPeriod; }   // "2026-08"
}
```

| Enum | Values |
|------|--------|
| `ClosingBooksTriggerMode` | `ON_ACCESS`, `EXPLICIT_COMMAND`, `SCHEDULED_SCAN` |
| `ClosingBooksDefaultPolicyType` | `UNSPECIFIED`, `MANUAL_ONLY`, `EVENT_COUNT`, `TIME_BOUNDARY`, `EVENT_COUNT_OR_TIME_BOUNDARY`, `EXPLICIT_ONLY` |
| `ClosingBooksTimeBoundary` | `NONE`, `END_OF_DAY`, `EVERY_N_DAYS`, `END_OF_WEEK`, `END_OF_MONTH`, `END_OF_YEAR` |
| `ClosingBooksDecision` | `KEEP_OPEN`, `CLOSE_ONLY`, `CLOSE_AND_OPEN_NEXT` |
| `ClosingBooksPeriodSource` | `CLOCK` (default), `BUSINESS_CALENDAR` |

**Period-id format must match the boundary**: `END_OF_DAY`/`EVERY_N_DAYS` → `yyyy-MM-dd`, `END_OF_WEEK` → `yyyy-Www`, `END_OF_MONTH` → `yyyy-MM`, `END_OF_YEAR` → `yyyy`.

### Business-day boundary (`periodSource = BUSINESS_CALENDAR`)

Books that roll at an exchange's or bank's close, not at midnight: keep `timeBoundary = END_OF_DAY` and set
`periodSource = ClosingBooksPeriodSource.BUSINESS_CALENDAR` (annotation member, or `period-source` property). The days
then come from a `ClosingBooksBusinessCalendar` the application supplies — `Optional<LocalDate> currentBusinessDate()` and
`businessDaysClosedBetween(from, to)` — instead of `Clock` + zone. Period ids stay `yyyy-MM-dd`, so switching an existing
aggregate needs no migration.

```java
var calendar = new InMemoryClosingBooksBusinessCalendar();          // thread-safe, volatile snapshot, no I/O per call
calendar.recordClose(LocalDate.parse("2030-01-11"), LocalDate.parse("2030-01-14"));  // feed it from your own store/signal

var evaluator = BuiltInClosingBooksPolicyEvaluator.<Account>builder()
        .setAggregateType(ACCOUNTS)
        .setDefaultPolicy(ClosingBooksDefaultPolicyType.TIME_BOUNDARY)
        .setTimeBoundary(ClosingBooksTimeBoundary.END_OF_DAY)
        .setBusinessCalendar(calendar)                               // clock and zone not needed
        .setEventCountProvider(Account::eventCount)
        .setCurrentPeriodIdProvider(Account::periodId)
        .build();
ClosingBooksTimeBoundaryCalculator.currentPeriodId(calendar);       // Optional<String>: seed for a new aggregate
```

- Friday → Monday is **one** period (`advancedPeriods` counts recorded closes, not calendar days); a gap is > 1.
- **Unknown business date** (empty calendar, e.g. cold start) → **no rollover**, WARN once, counter
  `essentials.closing_books.business_date_unknown`. Load recorded closes into the calendar before serving commands.
- The calendar never moves an aggregate's period backwards; redelivered closes are no-ops, out-of-order closes fill
  their place; a conflicting close (same date, other next date) keeps the first and is counted.
- **The library does not persist closes** — store them yourself (a table fed by your end-of-day signal) and feed every
  instance's calendar (e.g. LISTEN/NOTIFY plus a poll). Between instances a few mutations just after a close may book
  into the closing day.
- Only `END_OF_DAY`: any other boundary with a calendar fails `build()` and startup validation — except `NONE` under a
  policy other than `TIME_BOUNDARY`/`EVENT_COUNT_OR_TIME_BOUNDARY`, which never reads the calendar. (`nextPeriodId`
  evaluates the boundary for every policy, so e.g. `EVENT_COUNT` with `END_OF_DAY` takes its period ids from the calendar.)
- Gap counter gains tag `period_source`. Idle aggregates roll on a scheduled scan only with
  `asDecisionPolicyRollingOn(ON_ACCESS, SCHEDULED_SCAN)` plus a `ClosingBooksScanRollover` (below).

### Decision Policies
`BuiltInClosingBooksPolicyEvaluator` implements the `ClosingBooksDefaultPolicyType` rules — **application code constructs it**, the framework never does. Custom rules via `ClosingBooksDecisionPolicies`:

```java
ClosingBooksDecisionPolicies.<String, Account>closeAndOpenNextWhenAggregate(Account::isPeriodComplete);
ClosingBooksDecisionPolicies.<String, Account>closeOnlyOnScheduledScan(Account::isPeriodComplete);
ClosingBooksDecisionPolicies.anyOf(a, b);   // also allOf, when, whenTriggeredBy, keepOpen, closeOnly, closeAndOpenNext
```

### Setup (preferred)
`ClosingBooksSetup` assembles the generation repository, the coordinator and the admin API's generation access from the
two id types. **`generationAccess()` is derived — never write one by hand.**

```java
@Bean
ClosingBooksSetup<AccountId, AccountGenerationId> accountClosingBooks(
        HandleAwareUnitOfWorkFactory<? extends HandleAwareUnitOfWork> unitOfWorkFactory,
        Optional<MeterRegistry> meterRegistry) {
    return ClosingBooksSetup.<AccountId, AccountGenerationId>builder(ACCOUNTS, Account.class)
                            .setLogicalAggregateIdType(AccountId.class)      // → ClosingBooksIdSerializer.forType(...)
                            .setStreamIdType(AccountGenerationId.class)
                            .setUnitOfWorkFactory(unitOfWorkFactory)
                            .setMeterRegistry(meterRegistry)
                            .build();
}

// The one part the framework cannot derive - it needs your StatefulAggregateRepository
@Bean
ClosingBooksLogicalAggregateRepository<AccountId, AccountGenerationId, AccountEvent, Account> accountRepository(
        ClosingBooksSetup<AccountId, AccountGenerationId> setup,
        StatefulAggregateRepository<AccountGenerationId, AccountEvent, Account> delegate) {
    return setup.logicalAggregateRepository(delegate);
}
```

| Setter | Required | Default |
|--------|----------|---------|
| `setLogicalAggregateIdType` / `setLogicalAggregateIdSerializer` | one of the two | — |
| `setStreamIdType` / `setStreamIdSerializer` | one of the two | — |
| `setUnitOfWorkFactory` | yes | — |
| `setGenerationRepository` | no | `PostgresqlClosingBooksGenerationRepository` |
| `setGenerationRepositoryTableName` | no | `aggregate_generations` |
| `setStreamIdGenerator` | no | `logicalAggregateId + "#" + generation` |
| `setClock` | no | `Clock.systemUTC()` |
| `setMeterRegistry` | no | `Optional.empty()` — no metrics |
| `setSchemaOwnership` | no | `SchemaOwnership.COMPONENT` — the repository creates `aggregate_generations` when built. Outside `essentials.schema.mode=create` pass `essentialsComponentsProperties.getSchema().getMode().schemaOwnership()`; the setup bean then contributes the table to the schema harness ([LLM-foundation.md](./LLM-foundation.md#database-schema-harness)) |

⚠️ **The default stream-id generator is `id#generation`.** An application with existing persisted stream ids in another
format MUST keep calling `setStreamIdGenerator(...)`.

The Spring Boot starter feeds every `ClosingBooksSetup` bean's `generationAccess()` into
`AggregateClosingBooksGenerationAccessProvider`, so the admin API's generation endpoints work with no extra wiring.
Expose `setup.generationRepository()` or `setup.coordinator()` as beans if your own code needs them.
The setup is also an `EssentialsSchemaContributor` for its repository's table, which is how the schema harness sees
it - the repository itself is not a bean.

### Repositories (manual assembly)
```java
var coordinator = new ClosingBooksCoordinator<String>(AggregateType.of("Accounts"),
                                                      new PostgresqlClosingBooksGenerationRepository(unitOfWorkFactory),
                                                      (type, logicalId, generation) -> logicalId.value() + "#" + generation,
                                                      unitOfWorkFactory);

// <LOGICAL_ID, STREAM_ID, EVENT_TYPE, AGGREGATE_IMPL_TYPE>
var repository = new ClosingBooksLogicalAggregateRepository<String, String, AccountEvent, Account>(
        AggregateType.of("Accounts"), delegateRepository, coordinator, ClosingBooksIdSerializer.stringBased());

unitOfWorkFactory.usingUnitOfWork(uow -> repository.load(new LogicalAggregateId<>("Account-123")).deposit(amount));
```

| Method | Behaviour |
|--------|-----------|
| `tryLoad(id)` / `load(id)` | From the open generation; `load` throws if none is open |
| `resolveCurrentGeneration(id)` / `resolveOrOpenCurrentGeneration(id)` | Inspect, or open generation 1 on demand |
| `loadOrOpen(id, …)` | Load, opening the first generation for a new aggregate |
| `closeAndOpenNextGeneration(id, …)` | Explicit rollover — close + open in ONE UoW. Closes whichever generation is open under the generation lock: safe for an aggregate loaded while holding that lock (a scan rollover) |
| `closeAndOpenNextGenerationGuarded(id, currentAggregate, hint, factory)` | Same, for an aggregate loaded before the call (on access, a command handler): throws `ClosingBooksGenerationMovedException`, closing nothing, when the generation `currentAggregate`'s stream id names is no longer the open one |
| `save(aggregate)` | Delegates to the underlying `StatefulAggregateRepository` |

`ClosingBooksCoordinator` has the same guard: `closeAndOpenNextGeneration(AggregateGeneration expected)` and
`evaluatePolicy(AggregateGeneration loadedFrom, aggregate, triggerMode, policy, rollover)`. The unguarded
`evaluatePolicy(id, aggregate, …)` decides on whatever generation is open once the lock is held.

⚠️ `ClosingBooksGenerationMovedException`: a refusal leaves the unit of work rollback-only. Catch it outside the unit of
work, reload and retry in a new unit of work. Do not catch it and carry on inside the same unit of work or
`@Transactional` method: nothing written there afterwards commits.

`ClosingBooksStatefulAggregateRepository` is the thinner variant (3 type params) that only maps logical id → open generation's stream id.

### Scheduled Scans
`ClosingBooksManager` (`Lifecycle`) polls `ClosingBooksScheduledScanProcessor`s under a `FencedLockManager` lock — one node at a time. Required for `SCHEDULED_SCAN` and for time-boundary policies on idle aggregates.

**A scan rolls only the generation row unless given a `ClosingBooksScanRollover`** - the next generation then starts
with an empty stream: no closing event, no carried-forward state, no period id (logged WARN once). Give the scan the
same rollover the app does on access; it runs inside the generation lock and a unit of work, and a throw rolls the
decision back and defers the generation. The scan calls the aggregate loader in that same lock and unit of work, from
the generation it decides on: `context.aggregate()` belongs to `context.currentGeneration()` and may be mutated - a
closing event recorded on it is persisted with the rollover when the loader's repository joins the unit of work, as a
`StatefulAggregateRepository` does. A generation rolled or closed after the scan read it is left alone. The built-in
evaluator's `asDecisionPolicy()` never rolls on a scan; `asDecisionPolicyRollingOn(ON_ACCESS, SCHEDULED_SCAN)` does.

```java
var scanProcessor = DefaultClosingBooksScheduledScanProcessor.<AccountId, Account>builder()
        .setAggregateType(ACCOUNTS)
        .setGenerationRepository(generationRepository)                  // a ClosingBooksOpenGenerationRepository (PostgresqlClosingBooksGenerationRepository)
        .setAggregateLoader(streamId -> accountRepository.tryLoadGeneration(streamId))   // your loader
        .setPolicy(evaluator.asDecisionPolicyRollingOn(ClosingBooksTriggerMode.ON_ACCESS, ClosingBooksTriggerMode.SCHEDULED_SCAN))
        .setCoordinator(setup.coordinator())
        .setScanRollover(context -> {                                   // what you do on access
            var account    = context.aggregate();
            var nextPeriod = evaluator.nextPeriodId(account);
            account.closeBooks(nextPeriod);                             // the domain's closing event
            logicalRepository.closeAndOpenNextGeneration(context.logicalAggregateId(), account, nextPeriod, nextGenerationFactory);
        })
        .build();

new ClosingBooksManager(List.of(scanProcessor),
                        new ClosingBooksManagerSettings(Duration.ofMinutes(5), 100, Duration.ofSeconds(5)),
                        fencedLockManager,
                        LockName.of("closing-books-scan")).start();
```

### With a Decider (`ClosingBooksDeciderCommandHandler`)

A typed `Decider` closes its books through `ClosingBooksDeciderCommandHandler`, a `CommandHandler` built from the same
`ClosingBooksSetup` (pass the decider's state class as the setup's aggregate implementation type). Commands address the
logical id; every command runs against the open generation's stream.

```java
var rollover = ClosingBooksDeciderRollover.<TaskBoardId, BoardEvent, BoardState>of(
        context -> List.of(new PeriodClosed(context.logicalAggregateId().value(), context.aggregate().state().openTasks())),   // closing events, ≥1
        (logicalId, nextGeneration, closedState) -> List.of(new PeriodOpened(logicalId.value(), closedState.openTasks())));    // opening events

var handler = ClosingBooksDeciderCommandHandler.<TaskBoardId, BoardStreamId, BoardCommand, BoardEvent, BoardError, BoardState>builder()
        .setEventStore(eventStore)                                   // same unit-of-work factory as the setup
        .setClosingBooksSetup(setup)
        .setStreamIdType(BoardStreamId.class)                        // only if the event store has no config for the type yet
        .setLogicalAggregateIdFromCommandResolver(cmd -> Optional.ofNullable(cmd.boardId()))
        .setLogicalAggregateIdFromEventResolver(evt -> Optional.of(evt.boardId()))
        .setDecider(new TaskBoardDecider())
        .setRollover(rollover)
        .setOnAccessPolicy(evaluator.asDecisionPolicy())             // optional: evaluated before each command
        .build();

unitOfWorkFactory.usingUnitOfWork(() -> handler.handle(new AddTask(boardId, task)));
unitOfWorkFactory.usingUnitOfWork(() -> handler.rollover(new LogicalAggregateId<>(boardId)));   // explicit rollover
```

| Behaviour | |
|---|---|
| First command | Opens generation 1 only when the decider emits events, in the command's UoW; a rejected command opens nothing |
| Appends | At once, at the event order the state was folded to: a command racing a rollover or another command fails with `OptimisticAppendToStreamException` and rolls back - never lands after a generation's closing events |
| Rollover | `rollover(id)`, the on-access policy and `asScanRollover()`: under the generation lock, one UoW - closing events on the old stream at its expected order, guarded generation swap, opening events on the new stream. No closing events → refused |
| Closed books | A logical id with generations but none open (e.g. `CLOSE_ONLY`) → `IllegalStateException`, not a fresh start |
| Policy `AGGREGATE` | `ClosingBooksDeciderState<STATE>` (`state()`, `eventCount()`, `streamAggregateId()`); implements `HasClosingBooksPeriodId` by delegating to `STATE` |
| Scheduled scan | `.setAggregateLoader(handler.aggregateLoader()).setScanRollover(handler.asScanRollover())` |
| Snapshots | Not supported - closing the books keeps the streams short |
| Startup validator | The handler is a `ClosingBooksRolloverProvider`: as a bean it satisfies the next-generation-factory check for its setup's class |

⚠️ The opening events are all the next generation knows. Anything the decider checks in its history ("already created",
idempotency keys) must be carried in them, or the decider sees a fresh aggregate.

`ClosingBooksCommandHandlers.deciderBasedCommandHandler` is deprecated: it never opened a generation, so the first command
landed on the un-numbered logical-id stream.

**`EventStreamDecider`s** - `ClosingBooksEventStreamDeciderCommandHandler`, one per aggregate type, holding all its deciders
(each command → exactly one). A decider receives only the open generation's events; the policy/rollover state is that
`List<Object>`. Register it with `commandBus.addCommandHandler(handler)`, **not** through
`EventStreamDeciderAndAggregateTypeConfigurator` (that registers the type on the event store with the logical id type;
generation streams are named by stream ids).

```java
var handler = ClosingBooksEventStreamDeciderCommandHandler.<BoardId, String>builder()
        .setEventStore(eventStore).setClosingBooksSetup(setup).setStreamIdType(String.class)
        .setLogicalAggregateIdFromCommandResolver(cmd -> Optional.of(((BoardCommand) cmd).boardId()))
        .setLogicalAggregateIdFromEventResolver(evt -> Optional.of(((BoardEvent) evt).boardId()))
        .setDeciders(List.of(new CreateBoardDecider(), new AddTaskDecider()))
        .setRollover(ClosingBooksDeciderRollover.of(ctx -> List.of(new PeriodClosed(...)),
                                                    (id, next, closedEvents) -> List.of(new PeriodOpened(...))))
        .build();
commandBus.addCommandHandler(handler);
```

**Kotlin deciders** - see [LLM-kotlin-eventsourcing.md](./LLM-kotlin-eventsourcing.md) § Closing the Books.

All three handlers share `ClosingBooksGenerationStreams<LOGICAL_ID, STREAM_ID, EVENT, STATE>` (generation handling, built
with an initial state + evolver); use it directly for another decider shape (`current(id)` before deciding,
`append(current, events, idFromEvent)` after).

### Archiving (`…aggregates.archive`)
`CLOSED` generations are immutable → exportable out of the hot tables.

| Type | Role |
|------|------|
| `AggregateGenerationArchiver` | Archives one `(aggregateType, logicalAggregateId, generation)` → `AggregateArchiveEntry` |
| `AggregateArchiveExporter` | Streams events out; default `JacksonJsonLinesAggregateArchiveExporter` |
| `AggregateArchiveDestination` | Sink; built-in `FileSystemAggregateArchiveDestination` |
| `AggregateArchiveRegistry` | Bookkeeping; `PostgresqlAggregateArchiveRegistry` |
| `AggregateArchiveFormat` / `AggregateArchiveStatus` | `JSONL`, `PARQUET` / `IN_PROGRESS`, `ARCHIVED`, `FAILED` |

### Spring Boot (closing books)
**Disabled by default.**
```properties
essentials.eventstore.closing-books.enabled=true
essentials.eventstore.closing-books.default-trigger-mode=scheduled-scan
essentials.eventstore.closing-books.default-policy=event-count-or-time-boundary
essentials.eventstore.closing-books.event-threshold=10000
essentials.eventstore.closing-books.time-boundary=end-of-month
essentials.eventstore.closing-books.zone-id=Europe/Copenhagen
essentials.eventstore.closing-books.aggregates.Accounts.trigger-mode=on-access
essentials.eventstore.archives.enabled=true
essentials.eventstore.archives.filesystem-root-directory=/var/lib/essentials/archives
```

`DefaultAggregateLifecycleConfigurationValidator` fails startup when:
- `SCHEDULED_SCAN` and no `FencedLockManager`
- an automatic close-and-open-next policy and no `TypedClosingBooksNextGenerationFactory` for that aggregate (a `ClosingBooksRolloverProvider` bean - e.g. a decider's `ClosingBooksDeciderCommandHandler` - counts as one for its setup's class)
- a `TIME_BOUNDARY`/`EVENT_COUNT_OR_TIME_BOUNDARY` policy and the resolved `time-boundary` is `NONE` — the boundary could never advance (use `EVENT_COUNT` if only the event-count half was intended)
- a `TIME_BOUNDARY`/`EVENT_COUNT_OR_TIME_BOUNDARY` policy and the aggregate does not implement `HasClosingBooksPeriodId` — opt out with `essentials.eventstore.closing-books[.aggregates.<Type>].period-id-provided-externally=true` when a custom `currentPeriodIdProvider` supplies it
- `zone-id` is not a valid IANA zone (not checked with `period-source=business-calendar`)
- `period-source=business-calendar` with any `time-boundary` other than `END_OF_DAY` — except `NONE` under a policy other than `TIME_BOUNDARY`/`EVENT_COUNT_OR_TIME_BOUNDARY` (the calendar is never read there, so such an aggregate may inherit a global `business-calendar`)

**Gotcha**: closing a generation does **not** carry balances forward — emit an opening event via `TypedClosingBooksNextGenerationFactory`.

**Test refs**: `ClosingBooksDeciderCommandHandlerIT`, `ClosingBooksEventStreamDeciderCommandHandlerIT`, `ClosingBooksCoordinatorTest`, `ClosingBooksDecisionPoliciesTest`, `ClosingBooksLogicalAggregateRepositoryTest`, `BuiltInClosingBooksPolicyEvaluatorTest`, `ClosingBooksTimeBoundaryCalculatorTest`, `BusinessCalendarClosingBooksTest`, `InMemoryClosingBooksBusinessCalendarTest`, `PostgresqlClosingBooksGenerationRepositoryIT`

---

## In-Memory Projections

**Class**: `dk.trustworks.essentials.components.eventsourced.aggregates.projection.AnnotationBasedInMemoryProjector`

**Dependencies from other modules**:
- `AggregateType` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.InMemoryProjector` from [postgresql-event-store](./LLM-postgresql-event-store.md)

A generic `InMemoryProjector` that uses internal `EventHandler` annotation-based methods to project events
onto any plain Java object (POJO) projection class.

### Implementation
```java
public class OrderSummary {
    private OrderId orderId;
    private List<ProductId> products = new ArrayList<>();
    private boolean accepted;

    public OrderSummary() {} // Required

    @EventHandler
    private void on(OrderAdded event) { this.orderId = event.orderId(); }

    @EventHandler
    private void on(ProductAddedToOrder event) { products.add(event.productId()); }

    @EventHandler
    private void on(OrderAccepted event) { this.accepted = true; }

    // Getters
    public OrderId getOrderId() { return orderId; }
    public List<ProductId> getProducts() { return List.copyOf(products); }
    public boolean isAccepted() { return accepted; }
}
```

### Usage
```java
// Auto-registered by spring-boot-starter-postgresql-event-store
Optional<OrderSummary> summary = eventStore.inMemoryProjection(
    AggregateType.of("Orders"),
    orderId,
    OrderSummary.class
);

// Manual registration
eventStore.addGenericInMemoryProjector(new AnnotationBasedInMemoryProjector());
```

### vs EventStreamEvolver

| Aspect | AnnotationBasedInMemoryProjector | EventStreamEvolver |
|--------|-----------------------------------|---------------------|
| Purpose | Ad-hoc queries | State in deciders |
| State | Mutable class | Immutable records |
| Registration | With EventStore | Used in code |

---

## Common Patterns

### Event Design
```java
// ✅ Immutable with shared interface
public interface OrderEvent {
    OrderId orderId();
}
public record OrderCreated(OrderId orderId, CustomerId customerId) implements OrderEvent {}

// ❌ Mutable
public class OrderCreated {
    private OrderId orderId;
    public void setOrderId(OrderId id) {} // Don't
}
```

### Business Logic
```java
// ✅ Logic in commands
public void addProduct(ProductId productId, int quantity) {
    if (accepted) throw new IllegalStateException("Order accepted");
    apply(new ProductAddedToOrder(aggregateId(), productId, quantity));
}

// ❌ Logic in event handlers
@EventHandler
private void on(ProductAddedToOrder e) {
    if (accepted) throw new IllegalStateException(); // Don't validate here
    productAndQuantity.merge(e.productId, e.quantity, Integer::sum);
}
```

### Aggregate Creation
```java
// ✅ Emit creation event
public Order(OrderId orderId, CustomerId customerId, int orderNumber) {
    super(orderId);
    apply(new OrderAdded(orderId, customerId, orderNumber));
}

// ✅ Use UnitOfWork explicitly (unless in Spring managed transaction or CommandBus with UnitOfWorkControllingCommandBusInterceptor)
unitOfWorkFactory.usingUnitOfWork(unitOfWork -> {
    var order = new Order(orderId, customerId, 1234);
    ordersRepository.save(order);
});

// ❌ No UnitOfWork
var order = new Order(orderId, customerId, 1234);
ordersRepository.save(order); // Throws NoActiveUnitOfWorkException
```

### Event Handlers
```java
// ✅ Simple, focused
@EventHandler
private void on(ProductAddedToOrder e) {
    productAndQuantity.merge(e.productId, e.quantity, Integer::sum);
}

// ❌ No I/O in handlers (use EventProcessor instead)
@EventHandler
private void on(OrderCreated e) {
    emailService.sendConfirmation(e.customerId); // Don't
}
```

---

## Security

### ⚠️ SQL Injection Risk

Components allow customization of table/column/index/function names via **String concatenation** → SQL injection risk.

**Parameters used in SQL**:

| Parameter | Where | Risk |
|-----------|-------|------|
| `AggregateType` | SQL queries | Injection |
| `snapshotTableName` | `PostgresqlAggregateSnapshotRepository` | Injection |

### Mitigations
- `PostgresqlUtil.checkIsValidTableOrColumnName()` provides basic validation
- NOT complete protection

### Your Responsibility
- Generate IDs with `RandomIdGenerator.generate()` or `UUID.randomUUID()`
- Never use unsanitized user input for table names, columns, `AggregateType`, or IDs
- Validate all configuration at startup

See [README Security](https://github.com/trustworksdk/essentials-project/blob/0.61.1/components/eventsourced-aggregates/README.md#security) for details.

### What Validation Does NOT Protect Against

- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

---

## See Also
- [postgresql-event-store](./LLM-postgresql-event-store.md) - Event persistence (EventStore, AggregateType)
- [foundation](./LLM-foundation.md) - UnitOfWork, transactions
- [shared](./LLM-shared.md) - Pattern matching, reflection
- [types](./LLM-types.md) - ID types
