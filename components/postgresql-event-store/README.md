# Essentials Components - PostgreSQL Event Store

> **NOTE:** **The library is WORK-IN-PROGRESS**

Full-featured Event Store for PostgreSQL with durable subscriptions, gap handling, reactive streaming, and high-level event processing.

**LLM Context:** [LLM-postgresql-event-store.md](../../LLM/LLM-postgresql-event-store.md)

## Table of Contents

- [Maven Dependency](#maven-dependency)
- ⚠️ [Security](#security)
- [Quick Start](#quick-start)
- [Core Concepts](#core-concepts)
  - [Event Streams and Aggregate Types](#event-streams-and-aggregate-types)
  - [Typed Events vs Named Events](#typed-events-vs-named-events)
- [Setup](#setup)
- [Event Causation](#event-causation)
- [Multitenancy](#multitenancy)
- [Event Operations](#event-operations)
  - [EventStoreInterceptor](#eventstoreinterceptor)
- [Subscriptions](#subscriptions)
  - [Subscription Error Policy](#subscription-error-policy)
- [EventProcessor Framework](#eventprocessor-framework)
- [In-Memory Projections](#in-memory-projections)
- [Gap Handling](#gap-handling)
- [Event Polling](#event-polling)
- [CDC](#hybrid-cdc-logical-replication)
- [EventStoreSubscriptionObserver](#eventstoresubscriptionobserver)
- [Advanced Configuration](#advanced-configuration)
- [Related Modules](#related-modules)

## Maven Dependency

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>postgresql-event-store</artifactId>
    <version>${essentials.version}</version>
</dependency>
```

**Required `provided` dependencies** (you must add these to your project):

```xml
<!-- PostgreSQL & JDBI -->
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <version>${postgresql.version}</version>
</dependency>
<dependency>
    <groupId>org.jdbi</groupId>
    <artifactId>jdbi3-core</artifactId>
    <version>${jdbi.version}</version>
</dependency>
<dependency>
    <groupId>org.jdbi</groupId>
    <artifactId>jdbi3-postgres</artifactId>
    <version>${jdbi.version}</version>
</dependency>

<!-- Jackson -->
<dependency>
    <groupId>tools.jackson.core</groupId>
    <artifactId>jackson-databind</artifactId>
    <version>${jackson.version}</version>
</dependency>

<!-- Reactive (for subscriptions) -->
<dependency>
    <groupId>io.projectreactor</groupId>
    <artifactId>reactor-core</artifactId>
    <version>${reactor.version}</version>
</dependency>

<!-- Logging -->
<dependency>
    <groupId>org.slf4j</groupId>
    <artifactId>slf4j-api</artifactId>
    <version>${slf4j.version}</version>
</dependency>
```

**Optional `provided` dependencies:**

```xml
<!-- Required only for Kotlin support -->
<dependency>
    <groupId>org.jetbrains.kotlin</groupId>
    <artifactId>kotlin-reflect</artifactId>
    <version>${kotlin.version}</version>
</dependency>
<dependency>
    <groupId>org.jetbrains.kotlin</groupId>
    <artifactId>kotlin-stdlib-jdk8</artifactId>
    <version>${kotlin.version}</version>
</dependency>
```

## Security

### ⚠️ Critical: SQL Injection Risk

The components allow customization of table/column/index/function names that are used with **String concatenation** → SQL injection risk.
While Essentials applies naming convention validation as an initial defense layer, **this is NOT exhaustive protection** against SQL injection.

Configuration parameters are used directly in SQL statements via string concatenation.

> ⚠️ **WARNING:** It is your responsibility to sanitize configuration values to prevent SQL injection.  
> ⚠️ Please see the **Security** notices in the [Security](../README.md#security) section, [foundation-types](../foundation-types/README.md#security) and [components README.md](../README.md#security) for more details.

### Parameters Requiring Sanitization

| Parameter | Description                                                                                                            |
|-----------|------------------------------------------------------------------------------------------------------------------------|
| `AggregateType` | Converted to table name in `SeparateTablePerAggregateTypePersistenceStrategy` and is used in SQL construction using String concatenation |
| `eventStreamTableName` | Defines PostgreSQL table for event storage and is used in SQL construction using String concatenation                  |
| `eventStreamTableColumnNames` | All column names used in SQL construction using String concatenation                                                   |
| `durableSubscriptionsTableName` | Table name for `PostgresqlDurableSubscriptionRepository` used in SQL construction using String concatenation                                                              |

### Mitigations

- Components call `PostgresqlUtil#checkIsValidTableOrColumnName(String)` for basic validation
- This provides initial defense but does **NOT** guarantee complete SQL injection protection

### Developer Responsibility
- Derive values only from controlled, trusted sources
- Never use external/untrusted input for table/column/index names, `AggregateType` names
- Validate all configuration values during application startup

### What Validation Does NOT Protect Against

- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

---

## Quick Start

Once configured (see [Setup](#setup)), basic EventStore usage:

```java
var orders = AggregateType.of("Orders");

// Append events within a UnitOfWork
eventStore.unitOfWorkFactory().usingUnitOfWork(() -> {
    var orderId = OrderId.random();

    // Append first event (no previous events)
    eventStore.appendToStream(orders, orderId,
        new OrderCreated(orderId, CustomerId.random()));

    // Append more events
    eventStore.appendToStream(orders, orderId,
        new ProductAdded(orderId, ProductId.random(), 2),
        new OrderAccepted(orderId));
});

// Fetch events
var stream = eventStore.unitOfWorkFactory().withUnitOfWork(() ->
    eventStore.fetchStream(orders, orderId)
);

stream.ifPresent(s -> {
    s.eventList().forEach(event ->
        System.out.println(event.event().deserialize()));
});
```

---

## Core Concepts

### Event Streams and Aggregate Types

Events are organized into separate EventStreams by `AggregateType`. Each aggregate type has its own PostgreSQL table.

```
EventStore
├── Orders (AggregateType → "orders_events" table)
│   ├── a1b2c3d4-e5f6-7890-abcd-ef1234567890 (AggregateEventStream for "Order" aggregate with id "a1b2c3d4-e5f6-7890-abcd-ef1234567890")
│   │   ├── OrderAdded (EventOrder=0, GlobalEventOrder=1)
│   │   ├── ProductAdded (EventOrder=1, GlobalEventOrder=3)
│   │   └── OrderAccepted (EventOrder=2, GlobalEventOrder=5)
│   └── f47ac10b-58cc-4372-a567-0e02b2c3d479 (AggregateEventStream for "Order" aggregate with id "f47ac10b-58cc-4372-a567-0e02b2c3d479")
│       ├── OrderAdded (EventOrder=0, GlobalEventOrder=2)
│       └── ProductAdded (EventOrder=1, GlobalEventOrder=4)
├── Customers (AggregateType → "customers_events" table)
│   └── ...
```

### EventStore vs ConfigurableEventStore

The library provides two related interfaces for working with the Event Store:

| Interface | Purpose | Key Capabilities |
|-----------|---------|------------------|
| **`EventStore`** | Main event store operations | Event persistence (`appendToStream`, `fetchStream`, `loadEvent`), event polling, subscriptions, in-memory projections |
| **`ConfigurableEventStore<CONFIG>`** | Extends `EventStore` with configuration | Register `AggregateEventStreamConfiguration`s, add/remove `InMemoryProjector`s, add/remove `EventStoreInterceptor`s |

**When to use which:**

- **`EventStore`** - Use as the type for injected dependencies in application code that performs event operations
- **`ConfigurableEventStore<CONFIG>`** - Use during setup/configuration phase to register aggregate types, projectors, and interceptors

The `PostgresqlEventStore` class implements both interfaces, allowing it to be configured during initialization and then used for event operations.

```java
// Configuration phase - use ConfigurableEventStore
ConfigurableEventStore<SeparateTablePerAggregateEventStreamConfiguration> eventStore =
    PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()...build();

// Register aggregate types
eventStore.addAggregateEventStreamConfiguration(AggregateType.of("Orders"), OrderId.class);
eventStore.addEventStoreInterceptor(new MyInterceptor());
eventStore.addGenericInMemoryProjector(new AnnotationBasedInMemoryProjector());

// Application usage - inject as EventStore
@Service
public class OrderService {
    private final EventStore eventStore; // Use EventStore interface

    public void processOrder(OrderId orderId) {
        var stream = eventStore.fetchStream(AggregateType.of("Orders"), orderId);
        // ...
    }
}
```

### Event Ordering

| Order Type | Scope | Starting Value | Purpose |
|------------|-------|----------------|---------|
| `EventOrder` | Per aggregate instance | 0 | Sequence within a specific aggregate |
| `GlobalEventOrder` | Per aggregate type | 1 | Sequence across all aggregates of same type |

### AggregateType Naming

**Important:** `AggregateType` is a logical name, **not** a Java class name. Use **plural names** to distinguish from implementation classes:

| AggregateType | Implementation Class | Purpose |
|---------------|---------------------|---------|
| `Orders` | `Order` | Order events stream |
| `Accounts` | `Account` | Account events stream |
| `Customers` | `Customer` | Customer events stream |

### Typed Events vs Named Events

The Event Store supports two approaches for identifying events: **Typed Events** (default) and **Named Events**.

| Approach | Identifier | Payload | Deserialization | Use Case |
|----------|------------|---------|-----------------|----------|
| **Typed Events** | `EventType` (Java FQCN) | Java object | Automatic via `deserialize()` | Standard domain events with Java classes |
| **Named Events** | `EventName` (logical string) | Raw JSON string | Manual via `getJson()` | External events, legacy systems, schema-less |

#### **Typed Events** (default): 
Use the Java class's Fully Qualified Class Name (FQCN) to identify the event type.  
The event is stored with a `FQCN:` prefix (e.g., `FQCN:com.example.events.OrderCreated`) and can be automatically deserialized back to the Java class.

#### **Named Events**:
Use a logical name string (e.g., `OrderCreated`) without requiring a corresponding Java class.  
The event payload is stored and retrieved as raw JSON, giving you full control over serialization and deserialization.

#### When to Use Each Approach

| Scenario                                       | Recommended Approach |
|------------------------------------------------|---------------------|
| Domain events in your application              | **Typed Events** |
| Events from external systems (Kafka, webhooks) | **Named Events** |
| Schema evolution where Java classes change     | **Named Events** |
| Schema free                                    | **Named Events** |
| Events that don't need deserialization         | **Named Events** |
| Full type safety and IDE support               | **Typed Events** |

#### Typed Events Example

```java
// Define your event class
public record OrderCreated(OrderId orderId, CustomerId customerId, Amount totalAmount) {}

// PersistableEventMapper using Typed Events (default)
public class MyPersistableEventMapper implements PersistableEventMapper {
    @Override
    public PersistableEvent map(Object aggregateId, AggregateTypeConfiguration config,
                                Object event, EventOrder eventOrder) {
        return PersistableEvent.from(
                EventId.random(),                           // Unique event identifier
                configuration.aggregateType,                 // Aggregate type (e.g., "Orders")
                aggregateId,                                 // Aggregate instance ID
                EventTypeOrName.with(event.getClass()),     // Event type (FQCN for typed events)
                event,                                       // Event payload (will be serialized to JSON)
                eventOrder,                                  // Event order within aggregate
                EventRevision.of(1),                        // Event schema version
                new EventMetaData(),                        // Additional metadata (empty or populated)
                OffsetDateTime.now(ZoneOffset.UTC),         // Event timestamp (UTC)
                null,                                        // causedByEventId - leave null: CausationPersistableEventEnricher fills it
                CorrelationId.random(),                     // Correlation ID for tracking related events
                null                                         // tenant - multi-tenancy identifier (optional)
        );
    }
}

// Appending typed events
eventStore.unitOfWorkFactory().usingUnitOfWork(() -> {
    eventStore.appendToStream(orders, orderId,
        new OrderCreated(orderId, customerId, Amount.of("99.95")));
});

// Fetching and deserializing typed events
eventStore.fetchStream(orders, orderId).ifPresent(stream -> {
    stream.eventList().forEach(pe -> {
        Object event = pe.event().deserialize();  // Automatic deserialization
        if (event instanceof OrderCreated orderCreated) {
            System.out.println("Order created: " + orderCreated.orderId());
        }
    });
});
```

#### Named Events Example

Named Events are useful when you receive events from external systems, want to avoid tight coupling to Java classes, or need flexibility in schema evolution.

```java
// PersistableEventMapper using Named Events
public class NamedEventPersistableEventMapper implements PersistableEventMapper {
    private final ObjectMapper objectMapper;

    public NamedEventPersistableEventMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public PersistableEvent map(Object aggregateId, AggregateTypeConfiguration config,
                                Object event, EventOrder eventOrder) {
        // Event can be a Map, JsonNode, or any object you want to serialize as JSON
        String eventName = resolveEventName(event);

        return PersistableEvent.from(
            EventId.random(),
            config.aggregateType,
            aggregateId,
            EventTypeOrName.with(EventName.of(eventName)),  // Uses EventName (logical name)
            event,                                           // Will be serialized to JSON
            eventOrder,
            EventRevision.of(1),
            new EventMetaData(),
            OffsetDateTime.now(ZoneOffset.UTC),
            null, CorrelationId.random(), null
        );
    }

    private String resolveEventName(Object event) {
        // Option 1: Use simple class name
        // return event.getClass().getSimpleName();

        // Option 2: Use a naming convention or annotation
        // return event.getClass().getAnnotation(EventNamed.class).value();

        // Option 3: For Map/JsonNode, extract from a "type" field
        if (event instanceof Map<?, ?> map) {
            return (String) map.get("type");
        }
        return event.getClass().getSimpleName();
    }
}

// Appending named events using raw JSON
eventStore.unitOfWorkFactory().usingUnitOfWork(() -> {
    // Using a Map as the event payload
    Map<String, Object> externalEvent = Map.of(
        "type", "ExternalOrderReceived",
        "externalOrderId", "EXT-12345",
        "source", "partner-system",
        "payload", Map.of(
            "items", List.of("SKU-001", "SKU-002"),
            "total", 149.99
        )
    );
    eventStore.appendToStream(orders, orderId, externalEvent);
});

// Fetching named events - work with raw JSON
eventStore.fetchStream(orders, orderId).ifPresent(stream -> {
    stream.eventList().forEach(pe -> {
        // Check if this is a named event
        if (pe.event().getEventName().isPresent()) {
            String eventName = pe.event().getEventName().get().toString();
            String rawJson = pe.event().getJson();

            System.out.println("Named event: " + eventName);
            System.out.println("JSON payload: " + rawJson);

            // Manual deserialization if needed
            // JsonNode node = objectMapper.readTree(rawJson);
        }
    });
});
```

#### Handling Named Events in Subscriptions

The `PatternMatchingPersistedEventHandler` (as well as `PatternMatchingTransactionalPersistedEventHandler`) supports handling Named Events via `String` parameter handlers:

```java
public class MixedEventHandler extends PatternMatchingPersistedEventHandler {
    private final ObjectMapper objectMapper;

    public MixedEventHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // Handler for Typed Events - automatic deserialization
    @SubscriptionEventHandler
    public void handle(OrderCreated event, PersistedEvent metadata) {
        System.out.println("Typed event: " + event.orderId());
    }

    // Handler for Named Events - receives raw JSON
    @SubscriptionEventHandler
    public void handle(String json, PersistedEvent metadata) {
        // Called for events without a matching Java type handler
        String eventName = metadata.event().getEventName()
            .map(EventName::toString)
            .orElse("unknown");

        System.out.println("Named event '" + eventName + "': " + json);

        // Parse JSON manually if needed
        try {
            JsonNode node = objectMapper.readTree(json);
            // Process based on event name
            switch (eventName) {
                case "ExternalOrderReceived" -> processExternalOrder(node);
                case "LegacyOrderMigrated" -> processLegacyOrder(node);
                default -> log.warn("Unknown event type: {}", eventName);
            }
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to parse event JSON", e);
        }
    }
}
```

### PersistedEvent Structure

**Interface:** `PersistedEvent`
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream`

| Property | Type | Description |
|----------|------|-------------|
| `eventId()` | `EventId` | Unique event identifier |
| `eventOrder()` | `EventOrder` | Order within aggregate (0-based) |
| `globalEventOrder()` | `GlobalEventOrder` | Order within aggregate type (1-based) |
| `aggregateType()` | `AggregateType` | Aggregate type classification |
| `aggregateId()` | `Object` | Aggregate instance identifier |
| `event()` | `EventJSON` | Serialized event payload |
| `metaData()` | `EventMetaDataJSON` | Additional metadata |
| `timestamp()` | `OffsetDateTime` | Event timestamp (UTC) |
| `causedByEventId()` | `Optional<EventId>` | Causal event tracing |
| `correlationId()` | `Optional<CorrelationId>` | Correlation tracking |
| `tenant()` | `Optional<Tenant>` | Multi-tenancy support |
| `eventRevision()` | `EventRevision` | Event schema versioning |

---

## Setup

### 1. JDBI Configuration

```java
var jdbi = Jdbi.create(jdbcUrl, username, password);
jdbi.installPlugin(new PostgresPlugin());
jdbi.setSqlLogger(new SqlExecutionTimeLogger());
```

### 2. JSON Serializer Configuration

Events are serialized to JSON using the configured `JSONEventSerializer`. Essentials uses Jackson 3 (`tools.jackson`)
only. Create the serializer from the canonical Essentials mapper configuration — it is the persisted-format contract
(field-based access, ISO dates, and the Essentials Types/Immutable modules when `types-jackson3`/`immutable-jackson3`
are on the classpath):

```java
JSONEventSerializer jsonSerializer = EssentialsJSONEventSerializers.create();

// Or, when you need additional Jackson 3 modules on top of the canonical configuration:
JSONEventSerializer jsonSerializer = new Jackson3JSONEventSerializer(
    EssentialsObjectMappers.createJackson3ObjectMapper(myAdditionalModule));
```

Avoid hand-building an `ObjectMapper` for persistence: a configuration that drifts from `EssentialsObjectMappers`
silently changes the persisted JSON format.

### 3. PersistableEventMapper

Implement `PersistableEventMapper` to translate domain events, such as `OrderAccepted` object if you're using typed events (the default), to `PersistableEvent`:

**Interface:** `PersistableEventMapper`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence`

```java
public class MyPersistableEventMapper implements PersistableEventMapper {

    /**
     * Maps a domain event to a PersistableEvent ready for storage.
     *
     * @param aggregateId   The aggregate instance identifier (e.g., OrderId, CustomerId)
     * @param configuration The aggregate type configuration containing aggregateType and serialization settings
     * @param event         The domain event object to be persisted (e.g., OrderCreated, ProductAdded)
     * @param eventOrder    The event order for this event within the aggregate (0-based sequence)
     * @return PersistableEvent ready for persistence to the event store
     */
    @Override
    public PersistableEvent map(Object aggregateId,
                                AggregateTypeConfiguration configuration,
                                Object event,
                                EventOrder eventOrder) {
        return PersistableEvent.from(
            EventId.random(),                           // Unique event identifier
            configuration.aggregateType,                 // Aggregate type (e.g., "Orders")
            aggregateId,                                 // Aggregate instance ID
            EventTypeOrName.with(event.getClass()),     // Event type (FQCN for typed events)
            event,                                       // Event payload (will be serialized to JSON)
            eventOrder,                                  // Event order within aggregate
            EventRevision.of(1),                        // Event schema version
            new EventMetaData(),                        // Additional metadata (empty or populated)
            OffsetDateTime.now(ZoneOffset.UTC),         // Event timestamp (UTC)
            null,                                        // causedByEventId - causal event reference (optional)
            CorrelationId.random(),                     // Correlation ID for tracking related events
            null                                         // tenant - multi-tenancy identifier (optional)
        );
    }
}
```

### 4. EventStore Configuration

**Class:** `PostgresqlEventStore`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`

```java
var unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);
var jsonSerializer = EssentialsJSONEventSerializers.create();

// Persistence strategy: separate table per aggregate type (recommended)
var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(
    jdbi,
    unitOfWorkFactory,
    new MyPersistableEventMapper(),
    SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardSingleTenantConfiguration(
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB
    )
);

// Create EventStore
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setPersistenceStrategy(persistenceStrategy)
                                     // Optional: .setEventStoreEventBus(eventBus) for in-transaction event publishing
                                     .setEventStreamGapHandlerFactory(es -> new PostgresqlEventStreamGapHandler<>(unitOfWorkFactory))
                                     .build();

// Register aggregate types (this needs to happen before using the AggregateType for persistence)
eventStore.addAggregateEventStreamConfiguration(
    AggregateType.of("Orders"), OrderId.class);
eventStore.addAggregateEventStreamConfiguration(
    AggregateType.of("Customers"), CustomerId.class);
```

### `SeparateTablePerAggregateTypeEventStreamConfigurationFactory` Configuration Options

| Option | Description |
|--------|-------------|
| `IdentifierColumnType.UUID` | Use PostgreSQL UUID type for aggregate IDs |
| `IdentifierColumnType.TEXT` | Use TEXT type for string-based aggregate IDs |
| `JSONColumnType.JSONB` | Use JSONB for event JSON (recommended, better query performance) |
| `JSONColumnType.JSON` | Use JSON for event JSON |

---

## Event Causation

Every persisted event can record which event caused it (`PersistedEvent.causedByEventId()`), so "why did this happen?"
becomes a lookup instead of an investigation. The framework binds the cause - the event being delivered - around every
handler it calls (`EventProcessor`, `ViewEventProcessor`, `InTransactionEventProcessor`, async and in-transaction
subscriptions), carries it across durable queues and command buses, and `CausationPersistableEventEnricher` writes it
on every event appended inside that binding. A cause your own `PersistableEventMapper` sets is never overwritten.

With the Spring Boot starter it is on by default (`essentials.eventstore.causation.enabled`). Without Spring, register
the enricher yourself:

```java
SeparateTablePerAggregateTypePersistenceStrategy.builder()
        // ...
        .setPersistableEventEnrichers(List.of(new CausationPersistableEventEnricher()))
        .build();
```

Binding a cause the framework cannot see - a webhook answering an event it looked up, or a batch handler reacting per
event:

```java
CausationContext.where(causingEventId).run(() -> inbox.addMessageReceived(outcome));
```

Looking causes up (inside a UnitOfWork):

```java
Optional<PersistedEvent> event   = eventStore.findEvent(eventId);           // what caused this? - no extra index
List<PersistedEvent>     effects = eventStore.loadEventsCausedBy(eventId);   // what did this cause? - needs the index
```

`loadEventsCausedBy` requires the opt-in partial caused-by index (`essentials.eventstore.causation.index-enabled=true`,
or `enableCausationIndex()` on the persistence strategy) and refuses without it. On large existing tables build it
concurrently first, using `SeparateTablePerAggregateTypePersistenceStrategy.causationIndexStatement(configuration)`
with `CREATE INDEX CONCURRENTLY`.

Full rules - joins, batch subscriptions, explicit bindings, cost - in
[LLM-postgresql-event-store.md](../../LLM/LLM-postgresql-event-store.md#event-causation); design in
[docs/design/event-causation.md](../../docs/design/event-causation.md).

## Multitenancy

The Event Store supports multitenancy, allowing events to be associated with a `Tenant` and enabling tenant-scoped queries.  
Each event can optionally carry a `Tenant` value, and the Event Store provides methods to filter events by tenant.

### Tenant Types

**Interface:** `Tenant` (marker interface)
**Package:** `dk.trustworks.essentials.components.foundation.types`

The `Tenant` interface is a marker interface that you implement with your tenant identifier type.  
The built-in `TenantId` class provides a simple implementation:

```java
// Built-in TenantId implementation
TenantId tenant = TenantId.of("example-corp");

// Custom Tenant implementation (optional)
public class CompanyTenant extends CharSequenceType<CompanyTenant> implements Tenant {
    public CompanyTenant(CharSequence value) { super(value); }
    public CompanyTenant(String value) { super(value); }
    public static CompanyTenant of(CharSequence value) { return new CompanyTenant(value); }
}
```

### TenantSerializer Configuration

The `TenantSerializer` interface handles serialization/deserialization of tenant values to/from the database. A custom implementation must round-trip: tenant filtering compares tenants by their serialized form. Two implementations are provided:

| Serializer | Use Case |
|------------|----------|
| `TenantSerializer.TenantIdSerializer` | Multi-tenant applications using `TenantId` |
| `TenantSerializer.NoSupportForMultiTenancySerializer` | Single-tenant applications (default) |

#### Single-Tenant Configuration (Default)

For single-tenant applications, use `SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardSingleTenantConfiguration`:

```java
var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(
    jdbi,
    unitOfWorkFactory,
    new MyPersistableEventMapper(),
    SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardSingleTenantConfiguration(
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB
    )
);
```

#### Multi-Tenant Configuration

For multi-tenant applications, use `SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardConfiguration` with a `TenantSerializer`:

```java
var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(
    jdbi,
    unitOfWorkFactory,
    new MyPersistableEventMapper(),
    SeparateTablePerAggregateTypeEventStreamConfigurationFactory.standardConfiguration(
        aggregateType -> aggregateType + "_events",  // Table naming strategy (⚠️ see Security section)
        EventStreamTableColumnNames.defaultColumnNames(),
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB,
        new TenantSerializer.TenantIdSerializer()    // Enable multi-tenancy
    )
);
```

### Associating Events with Tenants

Associate events with a tenant via the `PersistableEventMapper`:

```java
public class MultiTenantPersistableEventMapper implements PersistableEventMapper {
    private final TenantResolver tenantResolver;  // Your tenant resolution strategy

    @Override
    public PersistableEvent map(Object aggregateId,
                                AggregateEventStreamConfiguration config,
                                Object event,
                                EventOrder eventOrder) {
        return PersistableEvent.from(
            EventId.random(),
            config.aggregateType,
            aggregateId,
            EventTypeOrName.with(event.getClass()),
            event,
            eventOrder,
            EventRevision.of(1),
            new EventMetaData(),
            OffsetDateTime.now(ZoneOffset.UTC),
            null,                           // causedByEventId
            CorrelationId.random(),
            tenantResolver.getCurrentTenant()  // Associate tenant with event
        );
    }
}
```

### Tenant-Scoped Queries

The Event Store provides overloaded methods for tenant-scoped operations:

#### Fetching Events by Tenant

```java
var orders = AggregateType.of("Orders");
var tenant = TenantId.of("example-corp");

// Fetch stream for a specific tenant
Optional<AggregateEventStream<OrderId>> stream = eventStore.fetchStream(
    orders, orderId, tenant);

// Fetch with event order range
Optional<AggregateEventStream<OrderId>> stream = eventStore.fetchStream(
    orders, orderId, LongRange.from(0), tenant);

// Check if stream exists for tenant
boolean exists = eventStore.hasEventStream(orders, orderId, tenant);
```

#### Loading Events by Global Order (with Tenant Filter)

```java
// Load events for a specific tenant
Stream<PersistedEvent> events = eventStore.loadEventsByGlobalOrder(
    orders,         // aggregate type
    LongRange.from(GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER.longValue()),
    List.of(),     // a list of additional global orders 
    tenant         // tenant filter
);
```

#### Polling Events by Tenant

```java
// Subscribe to events for a specific tenant
Flux<PersistedEvent> eventFlux = eventStore.pollEvents(
    orders,
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,
    Optional.of(10),                        // batch size
    Optional.of(Duration.ofMillis(100)),    // poll interval
    Optional.of(tenant),                    // tenant filter
    Optional.of(SubscriberId.of("my-sub")),
    Optional.empty()
);
```

### Reading Tenant from PersistedEvent

```java
eventStore.fetchStream(orders, orderId).ifPresent(stream -> {
    stream.eventList().forEach(event -> {
        Optional<? extends Tenant> tenant = event.tenant();
        tenant.ifPresent(t ->
            System.out.println("Event belongs to tenant: " + t));
    });
});
```

### Multitenancy Use Cases

| Scenario | Approach |
|----------|----------|
| **Shared database** | All tenants share tables; filter by `tenant` column |
| **Tenant isolation** | Events scoped to specific tenant for access control |
| **Cross-tenant analytics** | Fetch events without tenant filter for aggregation |
| **Tenant migration** | Re-associate events with different tenant |

See [`MultiTenantPostgresqlEventStoreIT`](src/test/java/dk/trustworks/essentials/components/eventsourced/eventstore/postgresql/MultiTenantPostgresqlEventStoreIT.java) for complete integration test examples.

---

## Event Operations

### Appending Events

```java
var orders = AggregateType.of("Orders");

eventStore.unitOfWorkFactory().usingUnitOfWork(unitOfWork -> {
    var orderId = OrderId.random();

    // Append first event (no previous events)
    eventStore.appendToStream(orders, orderId,
        new OrderAdded(orderId, CustomerId.random(), 1234));

    // Append more events (without concurrency control)
    eventStore.appendToStream(orders, orderId,
        new ProductAddedToOrder(orderId, productId, 5),
        new OrderAccepted(orderId));
});
```

### Optimistic Concurrency

To enhance performance and enable optimistic concurrency control when appending events, provide the `appendEventsAfterEventOrder` argument to `appendToStream`.  
This specifies the event order after which new events should be appended:

- Events appended will receive `EventOrder` = `appendEventsAfterEventOrder + 1`
  - For the very first event, use `EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED`
  - For subsequent events, specify the event order of the last event already persisted (e.g. from the `AggregateEventStream` returned from `fetchStream`)

The `EventStore` will throw an `OptimisticAppendToStreamException` if another transaction has already appended events after the specified event order.

```java
// For the very first event (no events exist yet)
eventStore.appendToStream(orders, 
                          orderId,
                          EventOrder.NO_EVENTS_PREVIOUSLY_PERSISTED, // appendEventsAfterEventOrder
                          new OrderCreated(orderId, customerId));

// Append after event order 0 (i.e., first event already exists with order 0)
// New events will start at order 1
eventStore.appendToStream(orders, 
                          orderId,
                          EventOrder.of(0),  // appendEventsAfterEventOrder: Append AFTER event order 0
                          new ProductAddedToOrder(orderId, productId, 5));

```

If another transaction has already appended events, an `OptimisticAppendToStreamException` is thrown:

```java
try {
    eventStore.appendToStream(orders, 
                              orderId,
                              2L,  // Append after event order 2 (both Long and EventOrder are supported)
                              newEvent);
} catch (OptimisticAppendToStreamException e) {
    // Conflict: events exist beyond order 2
    // Reload aggregate and retry
}
```

### Fetching Events

```java
// Fetch complete aggregate event stream
var eventStream = eventStore.unitOfWorkFactory().withUnitOfWork(unitOfWork -> {
    return eventStore.fetchStream(orders, orderId);
});

// Returns Optional<AggregateEventStream<Object>>
eventStream.ifPresent(stream -> {
    stream.aggregateId();     // The aggregate ID
    stream.eventList();       // List<PersistedEvent>
    stream.eventOrderOfLastEvent();  // EventOrder of last event
});

// Fetch from specific event order (useful for partial rehydration)
var partialStream = eventStore.fetchStream(orders, orderId, EventOrder.of(5));

// Load events by global order range (useful for subscriptions)
var globalEvents = eventStore.loadEventsByGlobalOrder(orders,
    GlobalEventOrder.of(100), GlobalEventOrder.of(200));
```

### AggregateEventStream

**Interface:** `AggregateEventStream`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream`

The `fetchStream` method returns an `Optional<AggregateEventStream>` containing all persisted events for an aggregate.  
Events are stored as JSON and wrapped in `PersistedEvent` objects.

The `AggregateEventStream` provides the following information:

| Method | Return Type | Description |
|--------|-------------|-------------|
| `aggregateId()` | `Object` | The aggregate instance identifier |
| `aggregateType()` | `AggregateType` | The aggregate type |
| `eventList()` | `List<PersistedEvent>` | All events in order (as `PersistedEvent` wrappers) |
| `eventOrderOfLastEvent()` | `Optional<EventOrder>` | Event order of the last event (for optimistic concurrency) |
| `isPartialStream()` | `boolean` | Whether this is a partial stream (fetched from specific event order) |

```java
Optional<AggregateEventStream<Object>> result = eventStore.fetchStream(orders, orderId);

result.ifPresent(stream -> {
    var aggregateId = stream.aggregateId();
    var lastEventOrder = stream.eventOrderOfLastEvent();  // Use for optimistic concurrency

    for (PersistedEvent pe : stream.eventList()) {
        // PersistedEvent contains metadata + serialized event
        EventId eventId = pe.eventId();
        EventOrder order = pe.eventOrder();
        OffsetDateTime timestamp = pe.timestamp();

        // The actual event payload requires deserialization (see below)
        EventJSON eventJson = pe.event();
    }
});
```

### Event Deserialization

When working with `PersistedEvent`, the `event()` method returns an `EventJSON` object containing the serialized event.  
If you're using Typed Events (the default), call `deserialize()` to get the actual Java event object:

```java
PersistedEvent persistedEvent = ...;
EventJSON eventJson = persistedEvent.event();
Object actualEvent = eventJson.deserialize();

// Cast to your event type
if (actualEvent instanceof OrderCreated orderCreated) {
    // Handle OrderCreated
}
```

For stream-based deserialization, use `EventStreamEvolver` utilities from [eventsourced-aggregates](../eventsourced-aggregates/README.md):

```java
// Extract all events as a typed list
List<OrderEvent> events = EventStreamEvolver.extractEventsAsList(
    eventStream.eventList(),
    OrderEvent.class // Base EventType (interface or class) for all events in stream
);

// Or as a Stream for lazy processing
Stream<OrderEvent> eventStream = EventStreamEvolver.extractEvents(
    eventStream.eventList(),
    OrderEvent.class
);
```

### EventBus for In-Transaction Event Publishing

If you have a shared `EventStoreEventBus` then you can provide it to the `PostgresqlEventStore` constructor. If left out, a default instance is created.  
>Note: When sharing the `EventStoreEventBus` then `PersistedEvents` are published together with events from other components, so subscribers need to take this into account.

Subscribe to events **within** the appending transaction using `EventStoreEventBus`:

```java
// Configure EventStore with EventBus
var eventBus = new EventStoreEventBus(unitOfWorkFactory);
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     ...
                                     .setEventStoreEventBus(eventBus)
                                     .build();

// Synchronous: runs in SAME transaction (before commit)
eventBus.addSyncSubscriber(PersistedEvent persistedEvent -> {
    persistedEvents.forEach(event -> updateProjection(event));
});

// Asynchronous: runs AFTER commit
eventBus.addAsyncSubscriber(PersistedEvent persistedEvent -> {
    persistedEvents.forEach(event -> sendNotification(event));
});
```

**How it works:** `EventStoreEventBus` internally registers a `PersistedEventsCommitLifecycleCallback` with the `EventStoreUnitOfWorkFactory`. This callback publishes `PersistedEvents` to the event bus at each `CommitStage` (`BeforeCommit`, `AfterCommit`, `AfterRollback`).

### PersistedEventsCommitLifecycleCallback

**Interface:** `PersistedEventsCommitLifecycleCallback`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction`

A callback interface for hooking into the event persistence lifecycle.  
Register callbacks via `EventStoreUnitOfWorkFactory.registerPersistedEventsCommitLifeCycleCallback()`.

#### Callback Methods

| Method | When Called | Use Case |
|--------|-------------|----------|
| `beforeCommit(EventStoreUnitOfWork, List<PersistedEvent>)` | Before transaction commits | Validation, in-transaction projections, sync event bus publishing |
| `afterCommit(EventStoreUnitOfWork, List<PersistedEvent>)` | After transaction commits | Notifications, async processing, external system integration |
| `afterRollback(EventStoreUnitOfWork, List<PersistedEvent>)` | After transaction rollback, and after a commit that failed (the database can still have committed it) | Cleanup, logging, compensating actions |

#### Framework Usage

`EventStoreEventBus` uses this callback to publish events at each commit stage:

```java
// From EventStoreEventBus.addUnitOfWorkLifeCycleCallback()
unitOfWorkFactory.registerPersistedEventsCommitLifeCycleCallback(new PersistedEventsCommitLifecycleCallback() {
    @Override
    public void beforeCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents) {
        eventBus.publish(new PersistedEvents(CommitStage.BeforeCommit, unitOfWork, persistedEvents));
    }

    @Override
    public void afterCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents) {
        eventBus.publish(new PersistedEvents(CommitStage.AfterCommit, unitOfWork, persistedEvents));
    }

    @Override
    public void afterRollback(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> persistedEvents) {
        eventBus.publish(new PersistedEvents(CommitStage.AfterRollback, unitOfWork, persistedEvents));
    }
});
```

#### Custom Callback Example

```java
unitOfWorkFactory.registerPersistedEventsCommitLifeCycleCallback(new PersistedEventsCommitLifecycleCallback() {
    @Override
    public void beforeCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> events) {
        // Called BEFORE commit - exception here causes rollback
        events.forEach(event -> log.debug("About to commit: {}", event.eventId()));
    }

    @Override
    public void afterCommit(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> events) {
        // Called AFTER commit - exceptions are logged but don't affect commit
        events.forEach(event -> metricsService.recordEventPersisted(event));
    }

    @Override
    public void afterRollback(EventStoreUnitOfWork unitOfWork, List<PersistedEvent> events) {
        // Called AFTER rollback, and after a commit that failed
        log.warn("Rolled back {} events", events.size());
    }
});
```

> **Note:** Exceptions in `beforeCommit` trigger a rollback. Exceptions in `afterCommit` and `afterRollback` are logged but don't affect the transaction outcome.

For Spring transaction integration, see [spring-postgresql-event-store: Event Lifecycle Callbacks](../spring-postgresql-event-store/README.md#event-lifecycle-callbacks).

### EventStoreInterceptor

**Interface:** `EventStoreInterceptor`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor`

Interceptors allow you to add cross-cutting behavior (logging, metrics, tracing, event modification) to EventStore operations.  
Each interceptor can perform **before**, **after**, or **around** logic for any operation.

#### Interceptable Operations

| Method | Operation | Description |
|--------|-----------|-------------|
| `intercept(AppendToStream, chain)` | `appendToStream()`, `startStream()` | Intercept event persistence |
| `intercept(FetchStream, chain)` | `fetchStream()` | Intercept stream loading |
| `intercept(LoadEvent, chain)` | `loadEvent()` | Intercept single event loading |
| `intercept(LoadEvents, chain)` | `loadEvents()` | Intercept multiple events loading |
| `intercept(LoadLastPersistedEventRelatedTo, chain)` | `loadLastPersistedEventRelatedTo()` | Intercept last event loading |
| `intercept(LoadEventsByGlobalOrder, chain)` | `loadEventsByGlobalOrder()` | Intercept global order loading |

#### Adding Interceptors

```java
// Add single interceptor
eventStore.addEventStoreInterceptor(new MyInterceptor());

// Add multiple interceptors
eventStore.addEventStoreInterceptors(List.of(
    new LoggingInterceptor(),
    new MetricsInterceptor()
));
```

#### Custom Interceptor Example

```java
public class LoggingEventStoreInterceptor implements EventStoreInterceptor {

    @Override
    public <ID> AggregateEventStream<ID> intercept(
            AppendToStream<ID> operation,
            EventStoreInterceptorChain<AppendToStream<ID>, AggregateEventStream<ID>> chain) {

        // Before
        log.info("Appending {} events to {}/{}",
            operation.getEventsToAppend().size(),
            operation.aggregateType,
            operation.aggregateId);

        // Proceed with the operation
        var result = chain.proceed();

        // After
        log.info("Persisted events with global orders: {}",
            result.eventList().stream()
                .map(e -> e.globalEventOrder().longValue())
                .toList());

        return result;
    }
}
```

#### Built-in Interceptors

| Interceptor | Package | Description                                                                       |
|-------------|---------|-----------------------------------------------------------------------------------|
| `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream` | `interceptor` | Flushes and Publishes events to EventBus immediately after append (before commit) |
| `MicrometerTracingEventStoreInterceptor` | `interceptor.micrometer` | Adds distributed tracing via Micrometer Observation API                           |
| `RecordExecutionTimeEventStoreInterceptor` | `interceptor.micrometer` | Records operation execution time metrics                                          |

### Flush Publishing

**Class:** `FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor`

This interceptor publishes `PersistedEvents` to the `EventBus` **immediately after** `appendToStream()` completes, using `CommitStage.Flush`.  
This enables in-transaction subscribers to react to events before the transaction commits.

#### Why Use This Interceptor

By default, `EventStoreEventBus` only publishes events at `CommitStage.BeforeCommit` and `CommitStage.AfterCommit`. This works for most use cases, but some scenarios require earlier notification:

| Scenario | Without Interceptor | With Interceptor                                                                        |
|----------|---------------------|-----------------------------------------------------------------------------------------|
| In-transaction projections | Events available at `BeforeCommit` | Events available immediately after `appendToStream()` - also known as `CommitStage.Flush` |
| Saga coordination | Must wait for all appends | Can react to each append                                                                |
| `subscribeToAggregateEventsInTransaction` | Receives events at `BeforeCommit` | Receives events at `Flush` (right after append)                                         |

#### Usage

```java
// Add the interceptor to the EventStore
eventStore.addEventStoreInterceptor(
    new FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream());

// Now subscribeToAggregateEventsInTransaction receives events immediately
subscriptionManager.subscribeToAggregateEventsInTransaction(
    SubscriberId.of("OrderProjection"),
    ORDERS,
    Optional.empty(),
    (event, unitOfWork) -> {
        // Called at CommitStage.Flush - right after appendToStream()
        updateProjection(event);
    }
);
```

#### How It Works

```java
// From FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream
public <ID> AggregateEventStream<ID> intercept(AppendToStream<ID> operation,
        EventStoreInterceptorChain<...> chain) {
    var eventsPersisted = chain.proceed();  // Append completes
    if (eventsPersisted.isNotEmpty()) {
        // Publish immediately with CommitStage.Flush
        eventStore.localEventBus().publish(
            new PersistedEvents(CommitStage.Flush, unitOfWork, eventsPersisted.eventList()));
    }
    return eventsPersisted;
}
```

#### CommitStage Ordering

With this interceptor, events are published at these stages:

1. **`Flush`** - Immediately after `appendToStream()` (from this interceptor)
2. **`BeforeCommit`** - Before transaction commits (from `EventStoreEventBus`)
3. **`AfterCommit`** - After transaction commits (from `EventStoreEventBus`)

> **Note:** Events published at `Flush` are still within the transaction: their rows, and the SQL an in-transaction subscriber writes while handling them, are rolled back if the transaction fails.
> The **publication itself cannot be recalled**, though. Every subscriber on the local event bus has already received the `Flush`-stage `PersistedEvents` - an asynchronous `EventBus` subscriber on another thread, and any side effect of a synchronous subscriber that is not part of the transaction (an in-memory cache, a call to another system) - for events that never commit.
> And when the work that appended them is retried - by a `SubscriptionErrorPolicy` retry, a `ViewEventProcessor` queue redelivery, or your own retry - the events are appended and published at `Flush` again.
> Only subscribe to `Flush` for work that rolls back with the transaction, or make the subscriber tolerate events that were never committed and events it has seen before.

---

## Subscriptions

The `EventStoreSubscriptionManager` provides durable subscriptions with resume points.

**Interface:** `EventStoreSubscriptionManager`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription`

### Subscription Manager Setup

```java
var subscriptionManager = EventStoreSubscriptionManager.builder()
    .setEventStore(eventStore)
    .setEventStorePollingBatchSize(10)
    .setEventStorePollingInterval(Duration.ofMillis(100))
    .setFencedLockManager(fencedLockManager)  // Required for exclusive subscriptions
    .setSnapshotResumePointsEvery(Duration.ofSeconds(10))
    .setDurableSubscriptionRepository(new PostgresqlDurableSubscriptionRepository(jdbi, eventStore))
    .build();

subscriptionManager.start();
```

> ⚠️ **Security:** The `PostgresqlDurableSubscriptionRepository` accepts a `durableSubscriptionsTableName` parameter used directly in SQL statements using String concatenation.  
> See [Security](#security) for sanitization requirements.

### Subscription Types

| Type | Transaction Context | Use Case |
|------|---------------------|----------|
| **Asynchronous** | Out-of-transaction (after commit) | External integrations, notifications, analytics |
| **Exclusive Asynchronous** | Out-of-transaction with FencedLock | Single processor per cluster (inventory, payments) |
| **In-Transaction** | Same transaction as event append | Transactionally consistent projections |
| **Exclusive In-Transaction** | Same transaction with FencedLock | Critical consistent projections |

### Subscription Resume Points

Asynchronous subscriptions track their progress using **resume points** - the `GlobalEventOrder` of the last successfully processed event (as of the snapshot).  
This enables:
- **Crash recovery** - After restart, processing continues from the last checkpoint
- **No duplicate processing** - Events before the resume point are skipped
- **Horizontal scaling** - Different instances can take over processing seamlessly

**How it works:**

1. The `DurableSubscriptionRepository` (e.g., `PostgresqlDurableSubscriptionRepository`) persists resume points to the database
2. The `EventStoreSubscriptionManager` periodically snapshots resume points (configured via `setSnapshotResumePointsEvery`). Only resume points that changed are written. To also save a busy subscriber's resume point once it has advanced a given number of global event orders, opt in with `setSnapshotResumePointsAfterEvents(n)`. Each save carries the resume point's reposition epoch, which a subscription reset increments, so a save that read the resume point before a reset can never overwrite the reset
3. On startup, the subscription queries its last persisted resume point and continues from there

**Exclusive subscriptions and the fence token:**

An exclusive subscription saves its resume point with the token of the fenced lock it holds, and `PostgresqlDurableSubscriptionRepository` stores the highest token written in the `fence_token` column of `durable_subscriptions`. A save with an older token - a late save of a previous lock holder - is refused, so it can never overwrite the progress of the current holder.

Lock tokens only grow while the lock's row in the fenced locks table exists. If that row is deleted (`DBFencedLockManager.deleteAllLocksInDB()`, a `DELETE` on the lock table) or the lock manager or its table is switched, the next acquire starts again at the initial token, below the stored `fence_token`. To keep such a holder from having every save refused, each time an exclusive subscription acquires its lock (once per acquisition, never per save or event) the repository overwrites a stored `fence_token` that is higher than the lock's token with that token - in one statement that first verifies that the lock row in the `PostgresqlFencedLockManager`'s table has exactly that token and is held by this lock manager instance. A stale holder whose lock was taken over (the lock row's token is now higher than its own) therefore cannot take the row back. The overwrite is logged at WARN.

This needs the lock table to be a `PostgresqlFencedLockManager`'s, in the same database as `durable_subscriptions`. With any other `FencedLockManager` the token is not overwritten: the repository logs a WARN when the stored token is higher than the acquired lock's, and you clear it yourself, with the subscription stopped on every node:

```sql
UPDATE durable_subscriptions SET fence_token = NULL WHERE subscriber_id = '<subscriber id>' AND aggregate_type = '<aggregate type>';
```

**First subscription behavior:**

The `onFirstSubscriptionSubscribeFromAndIncluding` parameter only applies when a subscription is **first created** (no existing resume point):
- `GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER` - Start from the very first event (replay all history)
- `GlobalEventOrder.of(N)` - Start from a specific global event order

On subsequent restarts, this parameter is ignored - the subscription resumes from its persisted resume point.

> **In-transaction subscriptions don't use resume points** because they process events synchronously within the same database transaction that persists the events. There's no gap between event persistence and processing - if the transaction commits, the event was processed; if it rolls back, neither happened. This eliminates the need for separate progress tracking.

### Asynchronous Subscription

Events processed **after** commit (out-of-transaction).

```java
subscriptionManager.subscribeToAggregateEventsAsynchronously(
    SubscriberId.of("OrderEmailNotifier"),
    AggregateType.of("Orders"),
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER,  // onFirstSubscriptionSubscribeFromAndIncluding: Start from beginning on first subscription
    Optional.empty(),  // No tenant filter
    new PatternMatchingPersistedEventHandler() {
        @SubscriptionEventHandler
        private void handle(OrderAdded event, PersistedEvent metadata) {
            sendWelcomeEmail(event.orderingCustomerId);
        }
    }
);
```

### Exclusive Asynchronous Subscription

Uses [FencedLockManager](../foundation/README.md#fencedlock-distributed-locking) to ensure only **one subscriber per cluster**:

```java
subscriptionManager.exclusivelySubscribeToAggregateEventsAsynchronously(
    SubscriberId.of("InventoryManager"),
    AggregateType.of("Orders"),
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER, // onFirstSubscriptionSubscribeFromAndIncluding: Start from beginning on first subscription
    Optional.empty(), // No tenant filter
    new FencedLockAwareSubscriber() {
        @Override
        public void onLockAcquired(FencedLock lock, SubscriptionResumePoint resumePoint) {
            log.info("Acquired exclusive lock, resuming from {}", resumePoint);
        }

        @Override
        public void onLockReleased(FencedLock lock) {
            log.info("Released exclusive lock");
        }
    },
    new InventoryEventHandler() // PersistedEventHandler
);
```

### Pattern Matching `PersistedEventHandler`

**Class:** `PatternMatchingPersistedEventHandler`
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription`

Automatic routing based on event type:

```java
public class OrderEventHandler extends PatternMatchingPersistedEventHandler {

    @Override
    public void onResetFrom(EventStoreSubscription subscription, GlobalEventOrder globalEventOrder) {
        // Called when subscription is reset - clear relevant projections
    }

    @SubscriptionEventHandler
    public void handle(OrderAdded event) {
        // Event-only handler
    }

    @SubscriptionEventHandler
    private void handle(ProductAddedToOrder event, PersistedEvent metadata) {
        // Event + metadata handler - access eventId, timestamp, etc.
    }

    @SubscriptionEventHandler
    private void handle(String json, PersistedEvent metadata) {
        // Raw JSON handler for named events without Java class
    }
}
```

**Method signature options:**
| Parameters | Description |
|------------|-------------|
| `(Event)` | Event object only |
| `(Event, PersistedEvent)` | Event + full metadata (eventId, timestamp, etc.) |
| `(String, PersistedEvent)` | Raw JSON for named events without Java class |

**Unmatched event handling:**
- By default, unmatched events throw `IllegalArgumentException`
- Call `allowUnmatchedEvents()` to silently ignore unmatched events
- Override `handleUnmatchedEvent(PersistedEvent)` for custom handling

### In-Transaction Subscriptions

In-transaction subscriptions process events **within the same database transaction** that appends the events. This provides strong consistency guarantees:

- **Atomic processing** - Event persistence and handler execution succeed or fail together
- **No eventual consistency** - Projections are immediately consistent with the event store
- **Exception rollback** - Any exception thrown from the handler triggers a full transaction rollback, preventing both the event from being persisted and any side effects from the handler

> **Note:** In-transaction subscriptions do **not** support replay since they process events synchronously as they're appended. Use asynchronous subscriptions if you need replay capability.

**Non-exclusive subscription** (all instances process events):

```java
subscriptionManager.subscribeToAggregateEventsInTransaction(
    SubscriberId.of("OrderProjection"),
    AggregateType.of("Orders"),
    Optional.empty(),  // No tenant filter
    new TransactionalPersistedEventHandler() {
        @Override
        public void handle(PersistedEvent event, UnitOfWork unitOfWork) {
            // Runs in SAME transaction as event append
            // Exception here rolls back the entire transaction
            updateProjection(event, unitOfWork);
        }
    }
);
```

**Exclusive subscription** (only one instance per cluster processes events, using [FencedLockManager](../foundation/README.md#fencedlock-distributed-locking)):

```java
subscriptionManager.exclusivelySubscribeToAggregateEventsInTransaction(
    SubscriberId.of("CriticalOrderProjection"),
    AggregateType.of("Orders"),
    Optional.empty(),  // No tenant filter
    new FencedLockAwareSubscriber() {
        @Override
        public void onLockAcquired(FencedLock lock, SubscriptionResumePoint resumePoint) {
            log.info("Acquired exclusive in-transaction lock");
        }

        @Override
        public void onLockReleased(FencedLock lock) {
            log.info("Released exclusive in-transaction lock");
        }
    },
    new TransactionalPersistedEventHandler() {
        @Override
        public void handle(PersistedEvent event, UnitOfWork unitOfWork) {
            updateCriticalProjection(event, unitOfWork);
        }
    }
);
```

### Pattern Matching `TransactionalPersistedEventHandler`

**Class:** `PatternMatchingTransactionalPersistedEventHandler`
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription`

Similar to `PatternMatchingPersistedEventHandler`, but for in-transaction subscriptions. Methods receive the `UnitOfWork` as the 2nd parameter:

```java
public class OrderProjectionHandler extends PatternMatchingTransactionalPersistedEventHandler {

    @SubscriptionEventHandler
    public void handle(OrderAdded event, UnitOfWork unitOfWork) {
        // Event + UnitOfWork - use unitOfWork for transactional operations
    }

    @SubscriptionEventHandler
    private void handle(ProductAddedToOrder event, UnitOfWork unitOfWork, PersistedEvent metadata) {
        // Event + UnitOfWork + metadata
    }

    @SubscriptionEventHandler
    private void handle(String json, UnitOfWork unitOfWork, PersistedEvent metadata) {
        // Raw JSON handler for named events
    }
}
```

**Method signature options:**

| Parameters | Description |
|------------|-------------|
| `(Event, UnitOfWork)` | Event object + transaction context |
| `(Event, UnitOfWork, PersistedEvent)` | Event + transaction + full metadata |
| `(String, UnitOfWork, PersistedEvent)` | Raw JSON for named events |

**Unmatched event handling:**
- By default, unmatched events throw `IllegalArgumentException`
- Call `allowUnmatchedEvents()` to silently ignore unmatched events
- Override `handleUnmatchedEvent(PersistedEvent, UnitOfWork)` for custom handling

### Batched Subscription

For high-throughput scenarios:

```java
subscriptionManager.batchSubscribeToAggregateEventsAsynchronously(
    SubscriberId.of("OrderAnalytics"),
    AggregateType.of("Orders"),
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER, // onFirstSubscriptionSubscribeFromAndIncluding: Start from beginning on first subscription
    Optional.empty(), // No tenant filter
    100,                          // Max batch size
    Duration.ofSeconds(5),        // Max latency before processing partial batch
    new BatchedPersistedEventHandler() {
        @Override
        public int handleBatch(List<PersistedEvent> events) {
            // Process batch of events
            analyticsService.processBatch(events);
            return 100; // The most events to request next (0 or negative counts as 1) - return the max batch size to keep getting full batches
        }
    }
);
```

### Subscription Error Policy

**Class:** `SubscriptionErrorPolicy`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription`

When the `PersistedEventHandler` or `BatchedPersistedEventHandler` of an **asynchronous** subscription throws, the subscription has to decide what becomes of the event.
I/O and connection errors are outside this decision: they are always retried with backoff, whatever the policy says.
Every other exception is handled according to the `SubscriptionErrorPolicy` configured on the `EventStoreSubscriptionManager`:

| Policy | What happens to an event whose handler throws a non-I/O exception |
|--------|--------------------------------------------------------------------|
| `SubscriptionErrorPolicy.defaultPolicy()` (default) | `retryThenStop(3)` (`DEFAULT_MAX_RETRIES`) with automatic resume: the event is retried, then the subscription stops at it and resumes by itself until the event succeeds - see [A stopped subscription resumes by itself](#a-stopped-subscription-resumes-by-itself). No event is skipped and no subscription stays halted. |
| `SubscriptionErrorPolicy.skip()` | The failure is logged at ERROR ("Skipping ... event because of error"), the resume point advances past the event, and the subscription continues with the next event. The event is **not** redelivered - not even after a restart. This was the only behaviour before 0.60. |
| `SubscriptionErrorPolicy.retryThenSkip(maxRetries)`<br>`SubscriptionErrorPolicy.retryThenSkip(maxRetries, initialBackoff, maxBackoff)` | The handler is called again up to `maxRetries` times, each attempt in a new `UnitOfWork`, with an exponential backoff between attempts (by default 100 ms, doubling up to 1 s). If every retry fails, the event is skipped exactly as with `skip()`. |
| `SubscriptionErrorPolicy.stop()` | On the **first** failure the failure is logged at ERROR and the subscription stops at the failed event: its resume point is not advanced past it, and it handles no further events until it is resumed - by itself (see [A stopped subscription resumes by itself](#a-stopped-subscription-resumes-by-itself)) or by hand (see [Resuming a stopped subscription](#resuming-a-stopped-subscription)) - or started again (application restart, fenced-lock hand-over, `resetFrom(...)`, or unsubscribe and subscribe). A resumed or restarted subscription continues *at* the failed event, so nothing is skipped; if the failure is permanent, it stops at the same event again. An exclusive subscription keeps its fenced lock while stopped, so the event does not flap to another node that would fail the same way. |
| `SubscriptionErrorPolicy.retryThenStop(maxRetries)`<br>`SubscriptionErrorPolicy.retryThenStop(maxRetries, initialBackoff, maxBackoff)` | Retries exactly as `retryThenSkip(...)`; if every retry fails, stops exactly as `stop()`. The mode of the default policy. |

The default never skips an event: a missed event in a projection is silent and permanent, whereas a stopped subscription is reported, alertable and - with automatic resume - never left halted until someone notices.
The price is that an event that can never succeed (a poison event) holds up every later event of its subscription until it is fixed.
Choose `skip()` or `retryThenSkip(...)` for a subscriber where an occasional missed event is acceptable, for example one that only triggers a best-effort side effect.
`stop()` gives up on the first failure, and many failures are transient without being I/O errors - a serialization failure or deadlock (PostgreSQL `40001`/`40P01`), a lock that is not available (`55P03`), an optimistic-concurrency conflict - so under `stop()` each of them halts the subscription until it is resumed; `retryThenStop(...)` retries them away first.

> **Upgrading from 0.50:** 0.50 skipped every event whose handler failed with a non-I/O error. With the 0.60 default the event is retried, then the subscription stops at it and keeps resuming. An application that relied on skipping sets `SubscriptionErrorPolicy.skip()` (Spring Boot: `essentials.eventstore.subscription-manager.error-policy.mode=skip`).

The policy is configured per `EventStoreSubscriptionManager` and carried to every asynchronous subscription it creates:

```java
var subscriptionManager = EventStoreSubscriptionManager.builder()
    .setEventStore(eventStore)
    .setFencedLockManager(fencedLockManager)
    .setDurableSubscriptionRepository(new PostgresqlDurableSubscriptionRepository(jdbi, eventStore))
    // ...
    .setSubscriptionErrorPolicy(SubscriptionErrorPolicy.retryThenSkip(5, Duration.ofMillis(200), Duration.ofSeconds(5)))
    .build();
```

`PersistedEventSubscriberBuilder` and `BatchedPersistedEventSubscriberBuilder` offer the same `setSubscriptionErrorPolicy(...)` for a subscriber that is built directly rather than through the manager. Their default stays `skip()`: a subscriber built directly has no subscription to resume it, so a stopping policy would leave it stopped for good.

The manager's policy applies to every subscription whose event handler has none of its own. A `PersistedEventHandler` or `BatchedPersistedEventHandler` that returns a policy from `subscriptionErrorPolicy()` (default `Optional.empty()`) overrides it for its own subscription, so one manager can serve a projection that must stop at a failed event and a side-effect subscriber that skips it. A `ViewEventProcessor` or `EventProcessor` sets it by overriding `getSubscriptionErrorPolicy()`:

```java
@Override
protected Optional<SubscriptionErrorPolicy> getSubscriptionErrorPolicy() {
    return Optional.of(SubscriptionErrorPolicy.retryThenStop(5));
}
```

With the Spring Boot starter (`spring-boot-starter-postgresql-event-store`) the policy is configured through properties:

```properties
# retry-n-then-stop (default) | stop | skip | retry-n-then-skip
essentials.eventstore.subscription-manager.error-policy.mode=retry-n-then-stop
# Only used by retry-n-then-skip and retry-n-then-stop (stop never retries); must be at least 1. Default 3
essentials.eventstore.subscription-manager.error-policy.max-retries=5
# The wait before the first retry, doubled for each later retry. Default 100ms
essentials.eventstore.subscription-manager.error-policy.initial-backoff=200ms
# The longest wait between two retries. Default 1s
essentials.eventstore.subscription-manager.error-policy.max-backoff=5s
# stop / retry-n-then-stop only: resume a stopped subscription by itself. Default true
essentials.eventstore.subscription-manager.error-policy.auto-resume.enabled=true
# The wait before the first resume at an event, doubled for each later resume at the same event. Default 10s
essentials.eventstore.subscription-manager.error-policy.auto-resume.initial-delay=10s
# The longest wait between two resumes. Default 5m
essentials.eventstore.subscription-manager.error-policy.auto-resume.max-delay=5m
# Resumes at the same event before the next failure skips it instead of stopping. Default 0 = unlimited, never skip
essentials.eventstore.subscription-manager.error-policy.auto-resume.max-attempts=0
```

**Scope:**
- A batched subscription applies the policy to the batch as a whole: the whole batch is retried, skipped, or stopped at (the resume point then stays at the batch's first event).
- In-transaction subscriptions are not governed by the policy: a handler exception propagates and rolls back the `UnitOfWork` that appended the events.
- For a subscription that forwards events to an `Inbox` (as `EventProcessor` does) the policy governs only the forwarding itself - deserializing the event and adding it to the `Inbox`; the handling of the message is governed by the Inbox's `RedeliveryPolicy`. When you need durable per-event retry with dead-lettering, use an `EventProcessor` instead of a direct subscription.

#### A stopped subscription resumes by itself

When `stop()` or `retryThenStop(...)` stops a subscription, the subscription resumes itself at the failed event after a delay, as the policy's `autoResume()` - a `SubscriptionErrorPolicy.AutoResume(enabled, initialDelay, maxDelay, maxAttempts)` - prescribes.
The delay doubles with every resume at the same event and starts over when the subscription stops at another event.

| `AutoResume` | Behaviour |
|--------------|-----------|
| `AutoResume.defaults()` (default) | Resume after 10 s (`DEFAULT_INITIAL_DELAY`), doubling up to 5 min (`DEFAULT_MAX_DELAY`), for as long as the event keeps failing. `maxAttempts` is `UNLIMITED_ATTEMPTS` (`0`): the event is never skipped. |
| `AutoResume.unlimited(initialDelay, maxDelay)` | The same, with your own delays. |
| `AutoResume.skippingAfter(maxAttempts, initialDelay, maxDelay)` | Once the subscription has been resumed `maxAttempts` times at the same event, the next give-up **skips** the event instead of stopping: it is logged at ERROR, reported to `EventStoreSubscriptionObserver#subscriptionSkippedEventAfterAutoResumes(skippedGlobalEventOrder, autoResumes, cause, subscription)` and counted in `essentials.eventstore.subscription.skipped_after_auto_resumes`. The resume point moves past the event and it is not redelivered. The count is kept in memory by the instance running the subscription: a restart, a redeploy, a fenced-lock hand-over or unsubscribe + subscribe starts it over, so an instance that restarts more often than the resumes take never reaches the skip. A resume that throws (e.g. the database is unreachable) does not count. |
| `AutoResume.disabled()` | A stopped subscription stays stopped until it is resumed by hand or started again. |

```java
SubscriptionErrorPolicy.retryThenStop(5)
                       .withAutoResume(SubscriptionErrorPolicy.AutoResume.unlimited(Duration.ofSeconds(30), Duration.ofMinutes(10)));
SubscriptionErrorPolicy.stop().withoutAutoResume();   // stays stopped until resumed by hand
```

Every factory and the 4-argument constructor carry `AutoResume.defaults()`; `resumesAutomatically()` tells whether a policy resumes by itself.
Every stop is still reported - the ERROR log, `subscriptionStoppedByErrorPolicy`, the `stopped_by_error_policy` counter - and `isStoppedByErrorPolicy()` stays `true` between attempts, so a subscription stuck on a poison event remains visible on the `essentials.eventstore.subscription.stopped` gauge (see [Observing a stopped subscription](#observing-a-stopped-subscription)).
A pending resume is cancelled when the subscription is stopped or unsubscribed, when `resetFrom(...)` moves it (which also forgets the count of resumes), when it loses its fenced lock, and once the application starts shutting down. A manual resume still works at any time and cancels the pending automatic one.
Only the subscriptions an `EventStoreSubscriptionManager` creates resume by themselves.

Skipping after a number of resumes is opt-in rather than the default because a skip is easy to lose track of. For an `EventProcessor` the policy only governs the forward step, so a skip there drops the event *before* it reaches the `Inbox` - its dead-letter queue, and any monitoring of it, never sees the event. A direct `PersistedEventHandler` has no dead-letter queue at all.
(`ViewEventProcessor` hands its business failures off to its durable queue, so its policy rarely gives up.) Opt in only where keeping the subscription moving matters more than the event, and alert on the skip counter.

#### Retries run on the subscription's own thread

Retries are synchronous: the handler is called again on the subscription's delivery thread, and the subscription handles no later event until the retries have succeeded or given up. That is what keeps the events in order, and what lets `stop()` halt at exactly the failed event.

Every asynchronous subscription has a delivery thread of its own, whichever way it is fed, so a subscription that is backing off holds up only itself:

| Path | Delivery thread |
|------|-----------------|
| Polling | `Publish-<subscriberId>-<aggregateType>` |
| [Hybrid CDC](#hybrid-cdc-logical-replication) | `Cdc-<subscriberId>-<aggregateType>` - the events are handed over from the shared CDC dispatcher thread, which is never held by a handler |
| Batched subscription | `BatchedEventSubscriber-<subscriberId>-<aggregateType>-Handler` |

Under CDC a subscription never back-pressures the shared CDC bus: the hand-over to its thread buffers one polling page (`eventStorePollingBatchSize`).
A subscription that falls further behind than that - for example because it has been retrying for a long time on a busy aggregate type - leaves the bus on its own, logs a WARN and counts `essentials.cdc.eventstore.live_source.overflow.count`, then catches up from the database and rejoins the bus, logging `Caught up after falling behind the CDC bus` at INFO.
Nothing is lost or delivered twice, and the other CDC subscriptions of the same `AggregateType` are not held up.
Size `eventStorePollingBatchSize` to absorb an ordinary burst; a larger one only costs the subscription a catch-up.

#### Stopping a subscription while it retries

If a subscription is stopped while a retry is under way - application shutdown, fenced-lock hand-over, `resetFrom(...)`, or unsubscribe - the retries are abandoned rather than used up.
The event is **not** skipped and is not reported as a failure: the resume point stays at the event, and the restarted subscription handles it again.

Stopping a subscription also interrupts a handler that is in progress - a single event on the polling path, and a whole batch for a batched subscription. The event (or the batch, from its first event) is likewise handled again when the subscription is started again.
Handlers must therefore tolerate being called again for an event whose earlier attempt was interrupted.

Only a real stop counts. Under CDC, a subscription that switches between polling and the CDC bus - at boot, and whenever replication drops or recovers - has its delivery thread interrupted as well, but the subscription keeps running: a retry backoff interrupted that way is waited out and the retries carry on.

#### Handing a failed event back to the handler

Before the policy gives up on an event - skips it, or stops at it - it offers the event back to the handler through `PersistedEventHandler#handOffFailedEvent(PersistedEvent event, Throwable failure)`.
The default returns `false`, so existing handlers are unaffected.
It is called on the delivery thread once the policy's retries are used up, after the `UnitOfWork` the event was handled in has been rolled back, so a handler that takes the event over must do so in a `UnitOfWork` of its own - typically by queueing it for redelivery:

```java
new PersistedEventHandler() {
    @Override
    public void handle(PersistedEvent event) { ... }

    @Override
    public boolean handOffFailedEvent(PersistedEvent event, Throwable failure) {
        unitOfWorkFactory.usingUnitOfWork(() -> durableQueues.queueMessage(queueName, Message.of(event.eventId())));
        return true;
    }
}
```

Returning `true` makes the subscription carry on as if the event had been handled: no skip, no stop, no `handleEventFailed` observer callback, and the resume point moves past the event - only after the method returned, so a crash before then redelivers the event.
Returning `false`, or throwing, lets the policy give up as usual (an exception is logged and added to the failure as suppressed).
It applies to single-event asynchronous subscriptions; batched and in-transaction subscriptions don't call it.
[`ViewEventProcessor`](#vieweventprocessor) uses it to queue a failure it could not queue in the subscription's `UnitOfWork`.

#### Observing a stopped subscription

A subscription stopped by its error policy otherwise looks exactly like a healthy subscription that has no new events, so surface the stop explicitly.
Automatic resume does not make that unnecessary: a subscription that keeps stopping at the same event is stuck on an event that needs a fix.

- `EventStoreSubscription#isStoppedByErrorPolicy()` returns `true` from the moment the policy stopped the subscription until it is resumed or started again - and again after every resume at an event that keeps failing.
- `EventStoreSubscriptionObserver#subscriptionStoppedByErrorPolicy(stoppedAtGlobalEventOrder, cause, eventStoreSubscription)` is called once per stop, so once more after every resume that fails again (see [EventStoreSubscriptionObserver](#eventstoresubscriptionobserver)).
- `SubscriptionStoppedMicrometerMonitor` publishes the Micrometer gauge `essentials.eventstore.subscription.stopped` - `1` while the subscription is stopped, and from a resume until it has got past the failed event (`EventStoreSubscription#isRecoveringFromErrorPolicyStop()`), `0` otherwise. A resumed subscription retries the failed event for a moment before an event that keeps failing stops it again, so the gauge stays at `1` through every automatic resume and an alert with a `for:` duration is not reset by them (tags `subscriber_id`, `aggregate_type` and the optional `Module` tag). **This is the signal to alert on**, e.g. `max by (subscriber_id, aggregate_type) (essentials_eventstore_subscription_stopped) == 1`. It is an `EventStoreSubscriptionMonitor`, run by the `EventStoreSubscriptionMonitorManager`: the gauge is registered within one monitoring interval of the subscription becoming active and is then read live on every scrape, so it drops to `0` as soon as the subscription is started again or unsubscribed. It reports per JVM - an exclusive subscription reads `1` only on the instance holding its fenced lock - so aggregate with `max`, not `sum`. The Spring Boot starter wires it whenever a `MeterRegistry` is present.
- `MeasurementEventStoreSubscriptionObserver` counts each stop in the Micrometer counter `essentials.eventstore.subscription.stopped_by_error_policy` (tags `subscriber_id`, `aggregate_type` and the optional `Module` tag). The counter records that a stop *happened*, not that the subscription is stopped *now*: `increase(...) > 0` resolves while the projection is still halted, and `> 0` keeps firing after it has been restarted - use it for history, and the gauge above for alerting.
- The admin API reports it per subscription as `ApiSubscription.stoppedByErrorPolicy`.

`EventStoreSubscription#isActive()` deliberately stays `true` after a stop. It answers "is the subscription running in this instance" - for an exclusive subscription "does it hold the fenced lock" - and a stopped subscription still is: it keeps its lock on purpose, and the subscription manager's periodic resume-point checkpoint only saves active subscriptions, which is what persists the resume point held at the failed event if the process later dies without a graceful shutdown.
Don't use `isActive()` to detect a stopped subscription.

#### Resuming a stopped subscription

Once the cause of the failure is fixed, a subscription stopped by its error policy is resumed without restarting the application - automatic resume does it on its own schedule, and resuming by hand does it at once and cancels the pending automatic resume:

- `EventStoreSubscription#resumeIfStoppedByErrorPolicy()`
- `EventStoreSubscriptionManager#resumeSubscriptionIfStoppedByErrorPolicy(subscriberId, aggregateType)`
- the admin API: `POST /event-store/subscriptions/{subscriberId}/aggregate-types/{aggregateType}/resume` (role `essentials_subscription_writer`), or the *Resume* button on the admin UI's subscriptions page

Delivery restarts at the resume point the stop held at the failed event (the first event of a failed batch), so that event is handled again first and nothing after it is skipped; if it fails again, the policy applies again and may stop the subscription at the same event. The resume point is saved before delivery restarts. It works the same for polling and CDC, and an exclusive subscription keeps its fenced lock throughout.
Each returns `true` if the subscription was stopped and has been resumed, and `false` - doing nothing - for a subscription that is not stopped, or not running in this instance: only the instance running it, for an exclusive subscription the one holding its fenced lock, can resume it.

---

## EventProcessor Framework

The `EventProcessor` framework provides high-level event and command handling with automatic subscription management, error handling, and redelivery.

### `@MessageHandler` Methods

All processor types use `@MessageHandler` annotated methods to handle events.  
The framework automatically routes deserialized events to matching methods based on the event type:

```java
@MessageHandler
void handle(OrderAdded event) {
    // Called when OrderAdded event is received
}

@MessageHandler
void handle(ProductAddedToOrder event, OrderedMessage message) {
    // Event + OrderedMessage metadata (aggregateId, order, etc.)
}
```

**Method signature options:**

| Parameters | Description |
|------------|-------------|
| `(Event)` | Event object only |
| `(Event, OrderedMessage)` | Event + message metadata (aggregateId, messageOrder, etc.) |

The `OrderedMessage` provides access to:
- `getAggregateId()` - The aggregate instance identifier
- `getOrder()` - Message order for this aggregate (for ordered processing)
- `getMetaData()` - Additional metadata from the event

### Choosing a Processor

| Characteristic | `EventProcessor`                                               | `InTransactionEventProcessor` | `ViewEventProcessor`                     |
|----------------|----------------------------------------------------------------|-------------------------------|------------------------------------------|
| **Best for** | External integrations, async workflows                         | Transactionally consistent projections | Low-latency view updates                 |
| **Processing** | Async Via [Inbox](../foundation/README.md#inbox-pattern) queue | Synchronous in-transaction | Async with Direct call, queue on failure |
| **Exclusive** | Yes (via FencedLock)                                           | Configurable (default: no) | Yes (via FencedLock)                     |
| **Latency** | Higher (queued)                                                | Lowest (same transaction) | Low (direct when healthy)                |
| **Consistency** | Eventual                                                       | Strong (atomic with event) | Eventual                                 |
| **Failure handling** | Automatic redelivery                                           | Transaction rollback | Queue for retry                          |
| **Replay support** | Yes                                                            | No | Yes                                      |
| **Throughput** | High (parallel workers)                                        | Limited by transaction | High (direct path)                       |

Two more processors run their handlers on **every instance** instead of one. Both need the shard-owned queue engine (`essentials.shard-owned-queue.durable-queues-enabled=true`) and refuse to start on a queue that does not keep key order across instances:

| Characteristic | `PartitionedEventProcessor` | `PartitionedViewEventProcessor` |
|----------------|-----------------------------|---------------------------------|
| **Best for** | Spreading `EventProcessor` handler work over the instances | View projections keyed by aggregate, spread over the instances |
| **Processing** | Async via Inbox, handled on every instance | Async via the processor's DurableQueue (no direct path), handled on every instance |
| **Exclusive** | Reader only (via FencedLock); handlers on every instance | Reader only (via FencedLock); handlers on every instance |
| **Latency** | Higher (queued) | Higher than `ViewEventProcessor` (queued; no direct path) |
| **Consistency** | Eventual, order kept per aggregate only | Eventual, order kept per aggregate only |
| **Failure handling** | Automatic redelivery | Automatic redelivery |
| **Replay support** | Yes, only while stopped on every instance | Yes, only while stopped on every instance |
| **Throughput** | High (every instance handles its share of the aggregates) | High (every instance handles its share of the aggregates) |

**When to use each:**

- **`EventProcessor`**: External system integrations (Kafka, email, webhooks), long-running operations, operations that may fail and need retry. Events are queued to an Inbox and processed by background workers with configurable parallelism and redelivery policies. Higher latency but maximum reliability.

- **`InTransactionEventProcessor`**: View projections that must be atomically consistent with events. Processing happens synchronously within the same database transaction that appends the event. If processing fails, the entire transaction (including the event) rolls back. Lowest latency but no replay capability.

- **`ViewEventProcessor`**: View projections where low latency is critical but occasional failures are acceptable. Events are handled directly (no queue) for minimal latency. On failure, events are queued to a [DurableQueue](../foundation/README.md#durablequeues-messaging) for retry - unless the failed handler appended events or changed an aggregate, in which case the failure goes to the subscription's [Subscription Error Policy](#subscription-error-policy) (see [Behavior](#behavior)). If the queue has pending messages for an aggregate, new events are also queued to maintain ordering. Best balance of latency and reliability for read models.

- **`PartitionedEventProcessor`**: An `EventProcessor` whose `@MessageHandler`s run on every instance, each handling its share of the aggregates; one instance reads the events and forwards them to the Inbox in batches (`getForwardBatchSize()`, default 100). One aggregate's events stay in order, but there is no order across aggregates. Not for a handler that keeps in-memory state across aggregates or calls something that accepts one caller only - keep those on `EventProcessor`. Handlers must be idempotent. See [Several instances: `PartitionedEventProcessor`](../../LLM/LLM-postgresql-event-store.md#several-instances-partitionedeventprocessor).

- **`PartitionedViewEventProcessor`**: The view counterpart: one instance reads and forwards the events in batches to the processor's DurableQueue (`<processorName>:queue`), and every instance handles its share of the aggregates, each message in a `UnitOfWork` of its own. There is no direct path, handlers must be idempotent, and `@MessageHandler(unitOfWork = UnitOfWorkMode.NONE)` handlers are refused at start. Not for a view that needs one aggregate's row before another's - keep those on `ViewEventProcessor`. See [Views on several instances: `PartitionedViewEventProcessor`](../../LLM/LLM-postgresql-event-store.md#views-on-several-instances-partitionedvieweventprocessor).

Both partitioned processors reset only while stopped on every instance: `resetAllSubscriptions()`/`resetSubscriptions(...)` throw `IllegalStateException` while it runs on any instance, and also while a departed (crashed, or stopped mid-handler) instance still holds part of its queue - unlike an `EventProcessor`, whose reset runs live on the reading instance. `resetAllSubscriptionsIgnoringDepartedInstances()` skips only the departed-instance check, for use once the old process is known to be gone. See [Resetting a partitioned processor](../../LLM/LLM-postgresql-event-store.md#resetting-a-partitioned-processor).

### EventProcessor

**Class:** `EventProcessor`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor`

Uses an [Inbox](../foundation/README.md#inbox-pattern) for reliable event processing with redelivery:

```java
@Service
public class ShippingEventKafkaPublisher extends EventProcessor {
    private final KafkaTemplate<String, Object> kafkaTemplate;

    public ShippingEventKafkaPublisher(EventProcessorDependencies dependencies,
                                       KafkaTemplate<String, Object> kafkaTemplate) {
        super(dependencies);
        this.kafkaTemplate = kafkaTemplate;
    }

    @Override
    public String getProcessorName() {
        return "ShippingEventsKafkaPublisher";
    }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("ShippingOrders"));
    }

    // UnitOfWorkMode.NONE: no database connection is held during the wait
    @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
    void handle(OrderShipped event) throws Exception {
        kafkaTemplate.send("shipping-events", event.orderId().toString(),
                           new ExternalOrderShipped(event.orderId()))
                     .get(12, TimeUnit.SECONDS); // wait until the broker has accepted the record
    }

    @Override
    protected RedeliveryPolicy getInboxRedeliveryPolicy() {
        return RedeliveryPolicy.exponentialBackoff(
            Duration.ofMillis(200), // initialRedeliveryDelay
            Duration.ofMillis(200), // followupRedeliveryDelay
            1.1d,                   // followupRedeliveryDelayMultiplier
            Duration.ofSeconds(3),  // maximumFollowupRedeliveryDelayThreshold
            20);                    // maximumNumberOfRedeliveries
    }
}
```

The handler waits because `KafkaTemplate.send` returns before the broker has the record, and the Inbox deletes its message when the handler returns. Without the wait, a failed send goes unnoticed and the event is lost. With it, a failed send throws and the `RedeliveryPolicy` applies. Set the producer's timeouts to fit the wait:

- `max.block.ms` (how long `send` itself can block) plus the wait must stay below the queue's `message-handling-timeout` (30 seconds by default), and `delivery.timeout.ms` below the wait. For the 12-second wait above, use 10 seconds for each.
- `request.timeout.ms` must be lowered too, for example to 4 seconds. With its default of 30 seconds the producer refuses to start when `delivery.timeout.ms` is set to 10 seconds, because that must be at least `linger.ms` plus `request.timeout.ms`.

The record can be sent more than once, so its consumers must tolerate duplicates. See [Blocking I/O in a handler](../../LLM/LLM-postgresql-event-store.md#blocking-io-in-a-handler-unitofworkmodenone).

#### Key Features

- **Exclusive Subscription**: Only one instance per cluster processes events (via FencedLock)
- **Ordered Processing**: Events for same aggregate processed in order (via [OrderedMessage](../foundation/README.md#ordered-message-processing))
- **Redelivery**: Failed events are retried per `RedeliveryPolicy`. The default `getInboxRedeliveryPolicy()` retries 20 times, from 200 ms growing ×1.1 to 3 s (about 10 s). A handler that waits for another processor's work can dead-letter with that budget during a failover; such a processor overrides the getter with `failoverRedeliveryPolicy(inboxes.maxUnservedAfterInstanceLoss()).policy()` (`FailoverRedeliveryPolicy`): quick first retries (200 ms, doubling to 10 s) for 4 × (fenced-lock timeout + the queue's `maxUnservedAfterInstanceLoss()`, twice the `message-handling-timeout` on `PostgresqlDurableQueues`) - about 5 minutes with the PostgreSQL starter's defaults. `start()` logs which budget is in use. See [Handler failures](../../LLM/LLM-postgresql-event-store.md#handler-failures)
- **Batched forward**: `getForwardBatchSize()` (default 1, event by event) above 1 forwards each batch of events to the Inbox in one unit of work, together with the resume point; `getForwardMaxLatency()` (default 20 ms) bounds how long a partial batch waits. The `SubscriptionErrorPolicy` then retries and stops at a batch as a whole; a policy that skips first forwards the failed batch's events again one per unit of work, so the skip loses only the events that cannot be forwarded on their own either. Batching pays only together with more Inbox consumers (`getNumberOfParallelInboxMessageConsumers()`); see [Throughput: inbox consumers and the batched forward](../../LLM/LLM-postgresql-event-store.md#throughput-inbox-consumers-and-the-batched-forward)
- **Command Handling**: `@CmdHandler` methods handle commands via `DurableLocalCommandBus`

#### `@CmdHandler` and Delayed Messages

`EventProcessor` supports `@CmdHandler` annotated methods for handling commands, enabling **delayed message/command scheduling** via the `DurableLocalCommandBus`:

```java
@Service
public class OrderFulfillmentProcessor extends EventProcessor {

    // Handle events
    @MessageHandler
    void on(OrderConfirmed event, OrderedMessage message) {
        // Schedule a delayed command for grace period check
        getCommandBus().sendAndDontWait(
            new CheckGracePeriodExpired(event.orderId()),
            Duration.ofMinutes(15)  // Delivery delay
        );
    }

    // Handle commands (delivered after delay via DurableLocalCommandBus)
    @CmdHandler
    void handle(CheckGracePeriodExpired cmd) {
        // Called after 15 minutes - check if order was cancelled
        var todo = todoRepository.findById(cmd.orderId());
        if (todo != null && todo.getStatus() == Status.AWAITING_GRACE_PERIOD) {
            // Grace period expired, proceed with next step
            getCommandBus().sendAndDontWait(new InitiatePayment(cmd.orderId()));
        }
    }
}

// Command for delayed check
public record CheckGracePeriodExpired(OrderId orderId) {}
```

**Use cases for delayed commands:**
- **Grace periods**: Wait before initiating actions (e.g., allow cancellation window)
- **Timeout checks**: Verify conditions after a delay
- **Scheduled retries**: Retry failed operations after a backoff period

**Key behaviors:**
- Commands are persisted in `DurableLocalCommandBus`'s durable queue and delivered after the specified delay
- If the service restarts, delayed commands are still delivered
- Handlers must be idempotent - check state before acting

### InTransactionEventProcessor

**Class:** `InTransactionEventProcessor`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor`

For view projections requiring transactional consistency:

```java
@Service
public class OrderViewProcessor extends InTransactionEventProcessor {

    public OrderViewProcessor(EventProcessorDependencies dependencies) {
        super(dependencies, true);  // true = use exclusive subscriptions
    }

    @Override
    public String getProcessorName() {
        return "OrderViewProcessor";
    }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("Orders"));
    }

    @MessageHandler
    private void handle(OrderAdded event, OrderedMessage message) {
        // Runs within SAME transaction as event append
        var orderView = new OrderView(event.orderId(), event.customerId());
        orderViewRepository.save(orderView);
    }

    @MessageHandler
    private void handle(ProductAddedToOrder event, OrderedMessage message) {
        var orderView = orderViewRepository.findById(event.orderId());
        orderView.addProduct(event.productId(), event.quantity());
        orderViewRepository.save(orderView);
    }
}
```

#### Constructor Options

| Constructor | Behavior |
|-------------|----------|
| `super(dependencies)` | Non-exclusive subscriptions |
| `super(dependencies, true)` | Exclusive subscriptions (one instance per cluster) |
| `super(dependencies, false)` | Explicitly non-exclusive |

### ViewEventProcessor

**Class:** `ViewEventProcessor`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.processor`

Optimized for view projections with direct handling and fallback to durable queue on errors:

```java
@Service
public class OrderDashboardProcessor extends ViewEventProcessor {

    public OrderDashboardProcessor(ViewEventProcessorDependencies dependencies) {
        super(dependencies);
    }

    @Override
    public String getProcessorName() {
        return "OrderDashboardProcessor";
    }

    @Override
    protected List<AggregateType> reactsToEventsRelatedToAggregateTypes() {
        return List.of(AggregateType.of("Orders"));
    }

    @MessageHandler
    private void handle(OrderAdded event, OrderedMessage message) {
        // Direct handling - low latency
        // On failure, event is queued for retry
        dashboardService.addOrder(event);
    }
}
```

#### Behavior

1. Events are handled **directly** for low latency
2. On **error**, the event is queued to a [DurableQueue](../foundation/README.md#durablequeues-messaging) for retry
3. If queue already has messages for that aggregate ID, new events are queued to maintain order

The queue's default `getDurableQueueRedeliveryPolicy()` is the same failover-derived budget as `EventProcessor`'s default Inbox policy (see [Key Features](#key-features)), sized with this view's queue.

The direct handler runs under a savepoint in the subscription's transaction, so a handler that fails - for example on a constraint violation - has only its own SQL writes rolled back, and the event is queued in the same transaction.
A savepoint only undoes SQL, however. If the failed handler left state in the `UnitOfWork` that a savepoint cannot undo, committing the `UnitOfWork` to queue the event would act on that state although the handler failed. So in these cases the event is **not** queued in that `UnitOfWork`:

- the handler appended events through the `EventStore` - committing would publish them although their rows were rolled back, and a queued retry would append them again
- a resource registered in the `UnitOfWork` for commit-time processing has **pending changes** - for example an aggregate the handler applied an event to, whose uncommitted events the repository would persist at commit. Every registered resource is asked through its `UnitOfWorkLifecycleCallback.hasPendingChanges(resource)`, not only one the handler registered itself, because a repository hands out the instance already registered in the `UnitOfWork`
- the handler marked the `UnitOfWork` rollback-only - e.g. a failure inside a joined `usingUnitOfWork`/`withUnitOfWork` - so nothing written in it can commit

Instead the whole `UnitOfWork` is rolled back, so nothing the failed handler did is persisted or published, and the subscription's [Subscription Error Policy](#subscription-error-policy) retries the handler as it would any failure.
When the policy would give up - skip the event, or stop at it - the processor takes the event over instead ([Handing a failed event back to the handler](#handing-a-failed-event-back-to-the-handler)) and queues it in a `UnitOfWork` of its own, logging one WARN line.
From there the queue's `RedeliveryPolicy` and dead-letter handling apply, as for any other failed event, and later events for the same aggregate are queued behind it.
Only if that queueing fails as well does the policy give up on the event.

A handler that only **loaded** an aggregate leaves nothing pending, so its failure is queued as before: the stateful, flex and decider repository callbacks report pending changes only while the aggregate has uncommitted events.
`hasPendingChanges` defaults to `true`, the safe answer, so a resource registered with a custom `UnitOfWorkLifecycleCallback` forces the full rollback (and the policy's retries) before the event is queued, unless that callback overrides `hasPendingChanges` to report when its resource is unchanged.

> Under every `SubscriptionErrorPolicy` such an event therefore ends up in the view or in the queue.
> The policy shapes only what happens first: a retrying policy - `retryThenStop(...)`, the default, or `retryThenSkip(...)` - retries the direct handler in place before the event is queued, and a stopping policy does not stop the subscription for it.

#### Version = EventOrder Pattern for View Entities

When building view projections with JDBI or other persistence, set the view entity's `version` field to the event's `EventOrder` (obtained via `message.getOrder()`). This enables:
- **Idempotency**: Replaying the same event produces the same version
- **Optimistic locking**: Concurrent updates are detected
- **Gap detection**: Missing events can be identified

**JDBI View Entity Example:**

```java
// View entity with version = EventOrder
public record OrderListView(
    OrderId orderId,
    CustomerId customerId,
    OrderStatus status,
    Money totalAmount,
    long version,        // = EventOrder of last processed event
    OffsetDateTime lastUpdated
) {
    public OrderListView withStatus(OrderStatus newStatus, long eventOrder) {
        return new OrderListView(orderId, customerId, newStatus, totalAmount,
                                 eventOrder, OffsetDateTime.now(UTC));
    }
}

// JDBI Repository with optimistic locking
@RegisterConstructorMapper(OrderListView.class)
public interface OrderListViewRepository {
    @SqlUpdate("""
        UPDATE order_list_view
        SET status = :status, version = :version, last_updated = NOW()
        WHERE order_id = :orderId AND version = :expectedVersion
        """)
    int update(@BindMethods OrderListView view, @Bind("expectedVersion") long expectedVersion);
}

// Projector setting version = EventOrder
@Service
public class OrderListProjector extends ViewEventProcessor {
    @MessageHandler
    void on(OrderConfirmed event, OrderedMessage message) {
        var view = repository.getById(event.orderId());
        long loadedVersion = view.version();  // Previous EventOrder
        var updated = view.withStatus(OrderStatus.CONFIRMED, message.getOrder());

        int rowsUpdated = repository.update(updated, loadedVersion);
        if (rowsUpdated == 0) {
            throw new OptimisticLockingException("OrderListView", event.orderId());
        }
    }
}
```

### Processor Lifecycle

All processors implement `Lifecycle`

---

## In-Memory Projections

Reconstruct aggregate state from events without persistence of changes to the projections (i.e. a change to a projection does not trigger a new event to be appended to the event store).

**Interface:** `InMemoryProjector`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql`

### Registering Projectors

```java
// Register custom projector
eventStore.addGenericInMemoryProjector(new OrderSummaryProjector());

// Project events to state
Optional<OrderSummary> summary = eventStore.inMemoryProjection(
    AggregateType.of("Orders"), orderId, OrderSummary.class);
```

### Custom Projector

```java
public class OrderSummaryProjector implements InMemoryProjector {

    @Override
    public boolean supports(Class<?> projectionType) {
        return OrderSummary.class.equals(projectionType);
    }

    @Override
    public <ID, PROJECTION> Optional<PROJECTION> projectEvents(
            AggregateType aggregateType,
            ID aggregateId,
            Class<PROJECTION> projectionType,
            EventStore eventStore) {

        return eventStore.fetchStream(aggregateType, aggregateId)
            .map(stream -> {
                var summary = new OrderSummary();
                // You can also use EventStreamEvolver.extractEvents(stream.eventList(), OrderEvent.class) to deserialize events
                stream.eventList().forEach(pe -> {
                    switch (pe.event().deserialize()) {
                        case OrderCreated e -> {
                            summary.orderId = e.orderId();
                            summary.createdAt = e.timestamp();
                        }
                        case ProductAdded e -> {
                            summary.itemCount++;
                            summary.total = summary.total.add(e.price());
                        }
                        default -> {}
                    }
                });
                return (PROJECTION) summary;
            });
    }
}
```

### AnnotationBasedInMemoryProjector

For annotation-driven projections using `@EventHandler` methods on POJOs, see [eventsourced-aggregates: In-Memory Projections](../eventsourced-aggregates/README.md#in-memory-projections).

### EventStreamEvolver

For functional state reconstruction patterns using immutable records, see [eventsourced-aggregates: EventStreamEvolver](../eventsourced-aggregates/README.md#eventstreamevolver).

---

## Gap Handling

The `EventStreamGapHandler` tracks transient and permanent gaps in event streams.

**Class:** `PostgresqlEventStreamGapHandler`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.gap`

### What Are Gaps?

A **gap** occurs when there's a missing `GlobalEventOrder` in the event stream for an `AggregateType`.  
This happens because PostgreSQL assigns `GlobalEventOrder` values (via a sequence) when events are **inserted**, but values only become visible to other transactions when the inserting transaction **commits**.

**Example: How gaps form with concurrent transactions**

```
Time →

TX1: [Insert event] ──────────────────────────────────────── [Commit]
     GlobalEventOrder = 1                                      ↓
                                                          Event 1 visible

TX2:        [Insert event] ── [Commit]
            GlobalEventOrder = 2    ↓
                               Event 2 visible

TX3:             [Insert event] ────── [Commit]
                 GlobalEventOrder = 3     ↓
                                     Event 3 visible

Subscription polling at this moment sees: 2, 3 (Gap at 1!)

Later, TX1 commits → Gap resolves: 1, 2, 3
```

In this scenario:
1. TX1 starts first, the Inserted Event gets `GlobalEventOrder = 1`, but takes longer to complete
2. TX2 and TX3 start later, get orders 2 and 3, and commit faster
3. A subscription polling during this window sees events 2 and 3, but event 1 is missing (gap)
4. When TX1 finally commits, the gap resolves naturally

### Out-of-Order Delivery Is Expected

Due to gaps, event handlers/consumers may receive events **out of `GlobalEventOrder` sequence**. This is normal and acceptable because:

**The consistency boundary is per-aggregate, not global:**

| Order Type | Guarantee | Why It Matters                                                                  |
|------------|-----------|---------------------------------------------------------------------------------|
| `EventOrder` | **Strict ordering per aggregate** | Events for `Order-123` are always processed in sequence (0, 1, 2, ...)          |
| `GlobalEventOrder` | **No strict ordering guarantee** | Events across different aggregates may arrive out of sequence and can have gaps |

```
Example: Consumer receives events in this order:

GlobalEventOrder  AggregateId   EventOrder
      2           Order-456        0        ✓ First event for Order-456
      3           Order-789        0        ✓ First event for Order-789
      1           Order-123        0        ✓ First event for Order-123 (arrived late due to gap)
      4           Order-456        1        ✓ Second event for Order-456

GlobalEventOrder is out of sequence (2, 3, 1, 4), but per-aggregate ordering is always preserved.
```

The same holds under [Hybrid CDC](#hybrid-cdc-logical-replication), where it is more frequent: the CDC bus delivers events in the order their transactions commit, so the event of a transaction that took a lower `GlobalEventOrder` but committed later arrives after the higher ones.
Each event is still delivered once. The gap a CDC event opens is recorded with the subscriber's gap handler, so a restart before the late event arrives does not lose it, and it is waited for as long as the gap handler's promotion threshold (`thresholdBased(seconds)`; 120 seconds by default, and for a gap handler or promotion strategy that states no threshold).
Never deduplicate in a handler by "the highest `GlobalEventOrder` seen so far" - that drops exactly these events.

**Why per-aggregate ordering is guaranteed:**

Within a single aggregate, events are **always** committed in strict `EventOrder` sequence. This is enforced by the database schema and PostgreSQL's concurrency model:

1. **Unique constraint on `(aggregate_id, event_order)`** prevents duplicate event orders
2. **Read-committed isolation** means TX2 cannot see TX1's uncommitted events
3. **Optimistic concurrency** validates expected event order before appending

Consider two concurrent transactions both trying to append to `Order-123`:

```
TX1: Reads max EventOrder = -1 (no events) → Calculates next = 0 → Inserts EventOrder = 0
TX2: Reads max EventOrder = -1 (can't see TX1's uncommitted insert) → Also calculates next = 0

TX1: Commits successfully (EventOrder = 0 now visible)
TX2: Tries to commit → UNIQUE CONSTRAINT VIOLATION (EventOrder = 0 already exists)
```

TX2 must retry: read the now-visible `EventOrder = 0`, calculate `next = 1`, and append. This guarantees `EventOrder = 1` can only be committed **after** `EventOrder = 0` exists.

**Gaps only affect `GlobalEventOrder` across different aggregates** - never the `EventOrder` sequence within an aggregate.

This design reflects Domain-Driven Design principles: an aggregate is the consistency boundary, and events within an aggregate must be processed in order.  
Events across different aggregates are independent and don't require global ordering.

### Permanent Gaps from Transaction Rollbacks

A **permanent gap** occurs when a transaction that reserved a `GlobalEventOrder` is rolled back, leaving that sequence number permanently unused.

**Common causes:**

1. **In-transaction subscriber throws exception**: The EventStore flushes events before notifying in-transaction subscribers. If a subscriber throws an exception, the entire transaction rolls back—including the persisted event—leaving a gap.

2. **Database I/O errors**: Network issues, connection timeouts, or constraint violations can cause transaction rollbacks after sequence numbers are assigned.

3. **Application errors**: Any unhandled exception within the `UnitOfWork` causes a rollback.

```
Example: Permanent gap from in-transaction subscriber failure

TX1: [Insert event] → [Flush to DB] → [Notify subscriber] → [Subscriber throws!] → [Rollback]
     GlobalEventOrder = 5 assigned     Event visible        Exception!            Event removed
                                       momentarily                                Gap at 5 is permanent
```

The gap handler detects this by tracking how long a gap persists. If a gap exceeds the configured transaction timeout, it's marked **permanent** and excluded from queries to prevent subscriptions from blocking indefinitely.

### Configuration

```java
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setPersistenceStrategy(persistenceStrategy)
                                     .setEventStreamGapHandlerFactory(es -> new PostgresqlEventStreamGapHandler<>(unitOfWorkFactory))
                                     .build();
```

### Gap Types

| Gap Type | Description | Resolution |
|----------|-------------|------------|
| **Transient** | Missing `GlobalEventOrder` that may appear when its transaction commits | Subscription waits and retries during polling |
| **Permanent** | Gap that exceeds the configured transaction timeout (transaction likely rolled back) | Marked permanent and excluded from queries |

### Behavior

- **Transient gaps** are expected during normal operation with concurrent writes
- The subscription manager tracks gaps and retries fetching missing events
- After a configurable timeout (typically longer than max transaction duration), transient gaps become **permanent**
- Permanent gaps indicate the inserting transaction was rolled back or failed
- Permanent gaps are excluded from `loadEventsByGlobalOrder` calls to prevent blocking subscriptions indefinitely
- Each poll asks again for the subscription's open transient gaps: with the default `PostgresqlEventStreamGapHandler` constructors, every open gap up to 50, and beyond that the 20 highest (where a late commit lands), the 10 lowest (the next to become permanent) and a rotating window of 20 in between, so a poll never carries more than 50 gap orders. Pass your own `ResolveTransientGapsToIncludeInQueryStrategy` to the longer constructors to choose differently; `ResolveTransientGapsToIncludeInQueryStrategy.defaultSelection()` gives you the default to compose in your own (each subscription keeps its own rotating window per `defaultSelection()` instance, also when the default is wrapped by a decorator or called from your strategy, so a strategy composing two instances keeps a window for each). An instance advances its window on every call, so call each instance once per ask. The per-subscription window holds only while the selection is called on the thread the gap handler asks on; called from an executor or a `CompletableFuture`, or directly outside the gap handler, an instance rotates with its own window, shared by every subscription that reaches it that way
- A transient gap is promoted to permanent only when a poll asked for it and its event was not there. Each poll therefore also asks for the gaps that are old enough to be promoted, whatever the include strategy returned (at most 50 more, lowest first), so a gap whose event exists is never promoted by a reconciler that happened not to look for it
- Build a `PostgresqlEventStreamGapHandler` on the event store's `EventStoreUnitOfWorkFactory`. On a different factory it logs a one-time WARN and resolves and records gaps in a unit of work of its own, which commits independently of the subscriber's
- A transient gap is resolved only once the event that fills it has been handled. Subscriptions created by the `EventStoreSubscriptionManager` acknowledge each event through a `SubscriberAcknowledgement`, and the event store resolves a gap fill's gap inside the handler's own unit of work; a rolled-back handler leaves the gap open. A subscription that stops or crashes before then - a fill still waiting for its batch, for an I/O retry or for demand - gets the event again after the restart instead of losing it. Handlers must tolerate the repeat
- Polling the event store yourself: pass a `SubscriberAcknowledgement` (`SubscriberAcknowledgement.create()`, one per subscription - an instance serves exactly one subscription, and a registration while another one is still active logs a WARN once) to the `pollEvents(...)`/`unboundedPollForEvents(...)` overload that takes one, and to `PersistedEventSubscriberBuilder`/`BatchedPersistedEventSubscriberBuilder.setSubscriberAcknowledgement(..)` if you use them, then `acknowledge(...)` every event you handled or gave up on - never one you skipped because you stopped. Without one, the gap is resolved once the event is handed on, and a stopped batched subscriber keeps its resume point at the lowest gap fill it had queued, so the events after that fill are delivered again as well. Subscribing the returned flux again once the previous subscribe ended (`retry()`, `repeat()`) is the same subscription: the event store disposes the previous subscribe's registration before registering the next, and a gap fill the previous subscribe handed on and that was not acknowledged by then keeps its gap, so the next subscribe hands it on again
- Under [Hybrid CDC](#hybrid-cdc-logical-replication), a subscription that gives up waiting for a gap's event (after the handler's `transientGapGiveUpThreshold()`) records that through `SubscriptionGapHandler#giveUpTransientGaps(AggregateType, List<GlobalEventOrder>)`, in a unit of work of its own - with the next event delivered and when the subscription ends (unless a unit of work is current on the thread that stops it), trying a failed write again. A give-up promotes the gap to a permanent gap of the whole aggregate type, as a polling promotion does, which every other subscriber of the aggregate type then skips, so only gaps waited for the full threshold are given up this way: a gap the subscription stops waiting for because more than 10,000 gaps were waited for at once stays a transient gap, and a restarted subscription waits for it again. A custom caller of `giveUpTransientGaps` must likewise have waited at least `transientGapGiveUpThreshold()` for each gap it passes. The default reconciles it as a query that asked for exactly those gaps and found none; `PostgresqlEventStreamGapHandler` promotes each given-up gap that is still transient immediately at the give-up when the promotion strategy states a threshold (`thresholdBased(n)` / `permanentGapThreshold()`), otherwise only those the strategy deems ready, deleting at most 1,000 global orders per statement so a wide give-up never exceeds PostgreSQL's bind-parameter limit; a custom `SubscriptionGapHandler` may override the default. CDC records a gap a bus event opens without claiming any transient gap was queried, so on the CDC path promotion happens only through queries on the polling/back-fill leg and the give-up. The give-up is therefore durable: a late-committing event for a given-up gap is dropped by the running subscription and after a restart. Every event the CDC delivery gate drops as a duplicate is acknowledged to the polling leg (except a gap fill the subscriber has not handled yet), so a dropped gap fill does not leave its gap open. For a subscriber that passes no `SubscriberAcknowledgement`, a failure to resolve a gap fill's gap once the fill was handed on is logged rather than ending the subscription; the gap stays open, so a later subscription delivers the event again
- A custom `SubscriptionGapHandler` gets `resolveFilledGaps(AggregateType, List<PersistedEvent>)` (default: `reconcileGapsAndReport(...)`; `PostgresqlEventStreamGapHandler` deletes the gaps), its calls are serialized per subscription, and it must not promote a gap whose event is among the events it is given
- A tenant-filtered subscription (`onlyIncludeEventIfItBelongsToTenant`) loads every tenant's events in the polled range and filters by tenant in memory (polling and the CDC event store alike), comparing tenants by `TenantSerializer.serialize(...)` under the aggregate type's `TenantSerializer`, so other tenants' global orders are never mistaken for gaps. The CDC event store looks the serializer up when the first event with a tenant arrives, so it picks up an aggregate type configured after the subscription started; until then it compares the tenants' `toString()` and logs one WARN naming the aggregate type, where polling fails. It reads more rows per poll than an unfiltered one would need to deliver, but other tenants' payloads and metadata are not read from the table, transferred or deserialized
- Reset permanent gaps using `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.gap.EventStreamGapHandler.resetPermanentGapsFor(AggregateType)` if needed (e.g., after data recovery)

### Disabling Gap Handling

```java
// NoEventStreamGapHandler - no gap tracking - is the builder's default
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setPersistenceStrategy(persistenceStrategy)
                                     .build();
```

---

## Event Polling

The Event Store provides low-level polling methods for consuming events. These are the building blocks that the [Subscription Manager](#subscriptions) uses internally. For most use cases, prefer the higher-level subscription APIs.

### When to Use Direct Polling

| Use Case | Recommended Approach |
|----------|---------------------|
| **Standard event consumption** | Use `EventStoreSubscriptionManager` ([Subscriptions](#subscriptions)) |
| **Custom subscription logic** | Use `pollEvents()` or `unboundedPollForEvents()` |
| **One-time event loading** | Use `loadEventsByGlobalOrder()` |
| **Integration with external systems** | Use `pollEvents()` with custom processing |

### loadEventsByGlobalOrder

Loads events synchronously within a single database query. Use for batch processing or one-time event loading.

```java
// Load all events in a range
Stream<PersistedEvent> events = eventStore.loadEventsByGlobalOrder(
    aggregateType,
    LongRange.from(1, 1000)  // GlobalEventOrder range
);

// Load with tenant filter
Stream<PersistedEvent> tenantEvents = eventStore.loadEventsByGlobalOrder(
    aggregateType,
    LongRange.from(1),
    null,                    // includeAdditionalGlobalOrders
    Optional.of(tenant)      // tenant filter
);

// Load with additional specific global orders (e.g., for gap handling)
List<GlobalEventOrder> additionalOrders = List.of(
    GlobalEventOrder.of(50), GlobalEventOrder.of(75)
);
Stream<PersistedEvent> events = eventStore.loadEventsByGlobalOrder(
    aggregateType,
    LongRange.from(100, 200),
    additionalOrders,        // Include these even if outside range
    Optional.empty()
);
```

### pollEvents (with Backpressure)

Returns a reactive `Flux` that continuously polls for new events. Supports backpressure via `Flux.limitRate()`.

```java
// Basic polling with defaults
Flux<PersistedEvent> eventFlux = eventStore.pollEvents(
    aggregateType,
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER // Poll events starting from and including this GlobalEventOrder
);

// Full configuration
Flux<PersistedEvent> eventFlux = eventStore.pollEvents(
    aggregateType,
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER, // Poll events starting from and including this GlobalEventOrder
    Optional.of(100),                        // batch size (default: 100)
    Optional.of(Duration.ofMillis(500)),     // polling interval (default: 500ms)
    Optional.of(tenant),                     // tenant filter
    Optional.of(SubscriberId.of("my-sub")),  // subscriber ID for logging
    Optional.of(logName ->                   // polling optimizer factory
        EventStorePollingOptimizer.simpleJitterAndBackoff(logName))
);

// Apply backpressure
eventFlux
    .limitRate(10)  // Process max 10 events at a time
    .subscribe(event -> processEvent(event));
```

### unboundedPollForEvents (No Backpressure)

Similar to `pollEvents` but does **not** support backpressure. Use when you need to process events as fast as possible without flow control.

```java
Flux<PersistedEvent> eventFlux = eventStore.unboundedPollForEvents(
    aggregateType,
    GlobalEventOrder.FIRST_GLOBAL_EVENT_ORDER, // Poll events starting from and including this GlobalEventOrder
    Optional.of(100),                        // batch size
    Optional.of(Duration.ofMillis(200)),     // polling interval
    Optional.empty(),                        // no tenant filter
    Optional.of(SubscriberId.of("fast-sub"))
);
```

### Polling Parameters

| Parameter | Type | Default | Description                                                        |
|-----------|------|---------|--------------------------------------------------------------------|
| `aggregateType` | `AggregateType` | Required | The aggregate type to poll events for                              |
| `fromInclusiveGlobalOrder` | `GlobalEventOrder` / `long` | Required | `GlobalEventOrder` starting point for polling (from and including) |
| `loadEventsByGlobalOrderBatchSize` | `Optional<Integer>` | 100 | Max events to include per database query                           |
| `pollingInterval` | `Optional<Duration>` | 500ms | Time between poll attempts when no events found                    |
| `onlyIncludeEventIfItBelongsToTenant` | `Optional<Tenant>` | Empty | Filter events by tenant                                            |
| `subscriptionId` | `Optional<SubscriberId>` | Random UUID | Subscriber Identifier for logging                                  |
| `eventStorePollingOptimizerFactory` | `Optional<Function<String, EventStorePollingOptimizer>>` | None | Factory for polling optimization                                   |

### EventStorePollingOptimizer

The `EventStorePollingOptimizer` provides adaptive polling behavior to reduce database load during idle periods:

```java
// No optimizer-driven skipping or delay. The polling worker still waits the polling interval
// after a poll that returned no events (otherwise it would poll again at once, in a busy loop)
EventStorePollingOptimizer.None()

// Linear backoff while idle: base interval 100ms, +100ms per empty poll, at most 2s
new SimpleEventStorePollingOptimizer("orders-subscriber", 100, 100, 2000)

// Linear backoff with +/-20% jitter, so that many pollers don't hit the database in lockstep
new JitteredEventStorePollingOptimizer("orders-subscriber", 100, 100, 2000, 0.20)

// Custom optimizer: back off by 100ms per empty poll (max 2s), reset as soon as events are found
new EventStorePollingOptimizer() {
    private final AtomicLong delayMs = new AtomicLong();

    @Override
    public void eventStorePollingReturnedNoEvents() {
        delayMs.updateAndGet(current -> Math.min(2000, current + 100));
    }

    @Override
    public void eventStorePollingReturnedEvents() {
        delayMs.set(0);
    }

    @Override
    public boolean shouldSkipPolling() {   // deprecated, kept for compatibility
        return false;
    }

    @Override
    public long currentDelayMs() {
        return delayMs.get();
    }
}
```

After an empty poll the polling worker waits the polling interval whenever `currentDelayMs()` is 0, so a decorated `None()` or a custom optimizer never busy-loops. An optimizer that returns zero on purpose (the `NotifyAwareEventStorePollingOptimizer` does when a NOTIFY has landed) overrides `mayRepollImmediatelyAfterAnEmptyPoll()` to return `true`; the default is `false`. The polling worker also stops when its thread is interrupted; unless the subscription was cancelled, it then ends the flux with an `InterruptedException` and logs a WARN. Event handling on the polling thread must not interrupt it, nor restore an interrupt.

### Polling vs Subscriptions

For production use, prefer `EventStoreSubscriptionManager` which provides:

- **Resume points** - Automatically tracks last processed `GlobalEventOrder`
- **Durable subscriptions** - Survives application restarts
- **Exclusive subscriptions** - Only one instance processes events (uses `FencedLock`)
- **Gap handling** - Automatically handles transient and permanent gaps
- **Error handling** - Configurable retry and error strategies

See [Subscriptions](#subscriptions) and [EventProcessor Framework](#eventprocessor-framework) for higher-level event processing.

---

## EventStoreSubscriptionObserver

The `EventStoreSubscriptionObserver` provides observability into EventStore operations and subscription lifecycle events.  
It enables tracking of polling, event handling, lock acquisition, and performance metrics.

**Interface:** `EventStoreSubscriptionObserver`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability`

### Purpose

The observer tracks:
- **Subscription lifecycle** - Starting, stopping, lock acquisition/release
- **Event polling** - Batch sizes, poll durations, gap reconciliation
- **Event handling** - Processing times, failures, backpressure
- **Resume points** - Subscription checkpoint resolution
- **Error policy outcomes** - Events and batches the [Subscription Error Policy](#subscription-error-policy) gave up on, and subscriptions it stopped

Failures are reported through a callback per handler kind:

| Callback | Called when |
|----------|-------------|
| `handleEventFailed(event, PersistedEventHandler, cause, subscription)` | An asynchronous subscription's `PersistedEventHandler` failed and the `SubscriptionErrorPolicy` gave up on the event - it is about to be skipped, or the subscription stops at it |
| `handleEventBatchFailed(events, BatchedPersistedEventHandler, cause, subscription)` | The same for a batched subscription: `handleBatch(...)` failed and the policy gave up on the batch. The events arrive in `GlobalEventOrder` order. Default no-op |
| `handleEventFailed(event, TransactionalPersistedEventHandler, cause, subscription)` | An in-transaction subscription's handler failed (the exception then rolls back the caller's `UnitOfWork`) |
| `subscriptionStoppedByErrorPolicy(stoppedAtGlobalEventOrder, cause, subscription)` | An asynchronous subscription stopped because its policy stops (`stop()`, `retryThenStop(...)`). Called once per stop - again after every automatic resume that fails at the event again - right after `handleEventFailed`/`handleEventBatchFailed` reported the failure, when `subscription.isStoppedByErrorPolicy()` already returns `true`. For a batched subscription `stoppedAtGlobalEventOrder` is the first event of the failed batch. Default no-op |
| `subscriptionSkippedEventAfterAutoResumes(skippedGlobalEventOrder, autoResumes, cause, subscription)` | Only with `AutoResume.skippingAfter(...)`: the subscription had been resumed `autoResumes` times at the event, failed again and skipped it instead of stopping. Called right after `handleEventFailed`/`handleEventBatchFailed`. The resume point moves past the event and it is not redelivered. For a batched subscription the first event of the skipped batch. Default no-op |

Neither failure callback fires for an event whose retries were abandoned because the subscription was being stopped - that event is handled again when the subscription is started again.
The failure callbacks fire for every event the policy gives up on, skipped ones included; `subscriptionStoppedByErrorPolicy` marks a subscription that has halted until it is resumed or started again, and `subscriptionSkippedEventAfterAutoResumes` an event the subscription gave up on for good - the two to alert on.

### Built-in Implementations

| Implementation | Purpose | Use Case |
|----------------|---------|----------|
| `NoOpEventStoreSubscriptionObserver` | No-op implementation (does nothing) | Default - no observability needed |
| `MeasurementEventStoreSubscriptionObserver` | Micrometer metrics integration | Production monitoring with Micrometer |
| `StatisticsCollectingEventStoreSubscriptionObserver` | Decorator - records per-subscription statistics for the admin API, then forwards every callback to a delegate | Admin API subscription statistics (wired by default by the Spring Boot starter) |

### Configuration

```java
// No observability (the builder's default is NoOpEventStoreSubscriptionObserver)
var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setPersistenceStrategy(persistenceStrategy)
                                     .setEventStreamGapHandlerFactory(es -> new PostgresqlEventStreamGapHandler<>(unitOfWorkFactory))
                                     .build();

// With Micrometer metrics
var observer = new MeasurementEventStoreSubscriptionObserver(
    MeasurementTaker.builder()
                    .setLoggingRecorder(MeasurementEventStoreSubscriptionObserver.class,
                                        LogThresholds.defaultThresholds())   // Log slow operations
                    .setMeterRegistry(meterRegistry)                         // MeterRegistry for metrics
                    .build(),
    null);                                                                   // Optional module tag

var eventStore = PostgresqlEventStore.<SeparateTablePerAggregateEventStreamConfiguration>builder()
                                     .setUnitOfWorkFactory(unitOfWorkFactory)
                                     .setPersistenceStrategy(persistenceStrategy)
                                     .setEventStreamGapHandlerFactory(es -> new PostgresqlEventStreamGapHandler<>(unitOfWorkFactory))
                                     .setEventStoreSubscriptionObserver(observer)
                                     .build();
```

### Custom Observer

Implement `EventStoreSubscriptionObserver` to collect custom metrics or integrate with other observability platforms:

```java
public class CustomObserver implements EventStoreSubscriptionObserver {
    @Override
    public void handleEvent(PersistedEvent event,
                           PersistedEventHandler eventHandler,
                           EventStoreSubscription subscription,
                           Duration duration) {
        // Track event processing time
        metricsService.recordEventProcessing(
            subscription.subscriberId(),
            event.aggregateType(),
            duration
        );
    }

    @Override
    public void handleEventFailed(PersistedEvent event,
                                 PersistedEventHandler eventHandler,
                                 Throwable cause,
                                 EventStoreSubscription subscription) {
        // Log failures
        log.error("Event handling failed for {}: {}",
            event.eventId(), cause.getMessage());
        alertService.notifyFailure(subscription.subscriberId(), cause);
    }

    @Override
    public void handleEventBatchFailed(List<PersistedEvent> events,
                                       BatchedPersistedEventHandler eventHandler,
                                       Throwable cause,
                                       EventStoreSubscription subscription) {
        // Failures of a BatchedPersistedEventHandler arrive here - not in handleEventFailed
        log.error("Batch of {} events [#{} - #{}] failed: {}",
            events.size(), events.getFirst().globalEventOrder(), events.getLast().globalEventOrder(), cause.getMessage());
        alertService.notifyFailure(subscription.subscriberId(), cause);
    }

    @Override
    public void subscriptionStoppedByErrorPolicy(GlobalEventOrder stoppedAtGlobalEventOrder,
                                                 Throwable cause,
                                                 EventStoreSubscription subscription) {
        // The subscription handles no further events until it is resumed (by default by itself, after a delay) or started again
        alertService.notifySubscriptionStopped(subscription.subscriberId(),
                                               subscription.aggregateType(),
                                               stoppedAtGlobalEventOrder,
                                               cause);
    }

    @Override
    public void eventStorePolled(SubscriberId subscriberId,
                                AggregateType aggregateType,
                                LongRange globalOrderRange,
                                List<GlobalEventOrder> transientGapsToInclude,
                                Optional<Tenant> tenant,
                                List<PersistedEvent> events,
                                Duration pollDuration) {
        // Track polling performance
        metricsService.recordPoll(subscriberId, events.size(), pollDuration);
    }

    // Implement remaining interface methods...
}
```

### MeasurementEventStoreSubscriptionObserver

**Class:** `MeasurementEventStoreSubscriptionObserver`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.micrometer`

Provides Micrometer-based metrics for EventStore and subscription operations:

**Metrics tracked:**
- Event handling duration (timers)
- Event handling failures (counters, see below)
- Subscriptions stopped by the `SubscriptionErrorPolicy` (gauge and counter, see below)
- Polling batch sizes and durations
- Gap reconciliation times
- Lock acquisition/release events
- Resume point resolution times

**Configuration:**

```java
var observer = new MeasurementEventStoreSubscriptionObserver(
    MeasurementTaker.builder()
                    .setLoggingRecorder(MeasurementEventStoreSubscriptionObserver.class,   // Enable slow operation logging
                                        new LogThresholds(
                                            Duration.ofMillis(100),   // Warn on slow event handling
                                            Duration.ofMillis(500),   // Warn on slow polling
                                            Duration.ofMillis(50)))   // Warn on slow gap reconciliation
                    .setMeterRegistry(meterRegistry)                   // Micrometer registry
                    .build(),
    "OrderService",                                                    // Optional module tag, or null
    meterRegistry);                                                    // Enables the counters below - omit (2-arg constructor) or null to record none
```

**Counters** - recorded only when a `MeterRegistry` is passed as the third constructor argument (the Spring Boot starter always passes it), and whether or not the `MeasurementTaker` records timings:

| Counter | Counts | Tags |
|---------|--------|------|
| `essentials.eventstore.subscription.handle_event_failed` | Events an asynchronous subscription gave up on - skipped, or stopped at. A failed batch counts each of its events | `subscriber_id`, `aggregate_type`, `event_handler`, `event_type`, optional `Module` |
| `essentials.eventstore.subscription.handle_event_transactional_failed` | Events an in-transaction subscription's handler failed to handle | `subscriber_id`, `aggregate_type`, `event_handler`, `event_type`, optional `Module` |
| `essentials.eventstore.subscription.stopped_by_error_policy` | Asynchronous subscriptions stopped by a stopping policy (`stop()`, `retryThenStop(...)`) - one per stop, so one more for every automatic resume that fails again. Records that a stop happened, not whether the subscription is still stopped - alert on the `essentials.eventstore.subscription.stopped` gauge instead, see [Observing a stopped subscription](#observing-a-stopped-subscription) | `subscriber_id`, `aggregate_type`, optional `Module` |
| `essentials.eventstore.subscription.skipped_after_auto_resumes` | Events (or batches) skipped by `AutoResume.skippingAfter(...)` after the subscription had been resumed at them the maximum number of times. Each increment is an event the subscription gave up on and will not redeliver - alert on `increase(...) > 0` | `subscriber_id`, `aggregate_type`, optional `Module` |

**Integration with monitoring systems:**
- Prometheus (via Micrometer)
- Datadog
- New Relic
- CloudWatch
- Any Micrometer-supported backend

---

## Hybrid CDC (Logical Replication)

Hybrid CDC is available through the CDC package and Spring Boot starter integration.

What it adds:

- low-latency live ingestion from PostgreSQL logical replication (`pgoutput` by default, `wal2json` optional)
- configurable delivery pipeline:
  - `INBOX` (default): durable inbox/dispatcher with poison handling and permanent gap registration
  - `DIRECT`: tailer converts and publishes directly to CDC bus (no inbox persistence, no dispatcher)
- ordered `backfill + live` merge (`BackfillThenLiveOrdered`)
- automatic fallback to classic polling when CDC is unavailable in `auto` mode

Startup semantics:

- `cdc.enabled` controls whether tailer/dispatcher are started
- `cdc.mode=require` fails startup if CDC cannot become active
- `cdc.mode=auto` marks CDC as failed/inactive and continues with polling fallback
- `cdc.delivery-mode=inbox|direct` controls whether CDC uses durable inbox or direct publish mode
- `cdc.cdc-dispatcher.dispatched-row-policy=delete|mark-dispatched` controls whether dispatched inbox rows are deleted immediately (default `delete`) or retained for TTL cleanup
- CDC conversion only processes configured aggregate event stream inserts
  - `wal2json`: `kind=insert` rows on configured event tables
  - `pgoutput`: only insert messages for configured event tables; non-insert messages are ignored

Slot ownership and safety:

- one active tailer per slot is coordinated with PostgreSQL advisory lock
- slot validation includes slot type/plugin/database compatibility (`PgSlotMode` governs lifecycle)
- `slotLockAcquired` and CDC availability are exposed via status/metrics

Design details:

- [Hybrid CDC design](../../docs/design/cdc.md)

Operational API:

- `CdcApi#getStatus(principal)` exposes CDC availability, effective configuration, replication slot state, tailer status, and dispatcher status for admin/support tooling.

Recommended defaults:

```properties
essentials.eventstore.cdc.enabled=true
essentials.eventstore.cdc.mode=auto
essentials.eventstore.cdc.delivery-mode=inbox
essentials.eventstore.cdc.wal-parser-mode=bytes
```

Tuning baseline (good starting point from perf-lab runs):

```properties
essentials.eventstore.cdc.cdc-event-store-backfill-batch-size=1000
essentials.eventstore.cdc.cdc-dispatcher.batch-size=200
essentials.eventstore.cdc.cdc-dispatcher.poll-interval=PT0.05S
essentials.eventstore.cdc.wal2-json-tailer.poll-interval=PT0.025S
```

Direct CDC bus tuning:

```properties
essentials.eventstore.cdc.event-bus.backpressure-buffer-size=8192
essentials.eventstore.cdc.event-bus.non-serialized-max-retries=16
essentials.eventstore.cdc.event-bus.overflow-max-retries=20
essentials.eventstore.cdc.event-bus.overflow-policy=fail-fast
```

Notes:
- `queued-task-cap-factor` exists for parity with `LocalEventBus` settings but is currently informational for `CdcEventBus`.

---

## Advanced Configuration

### SeparateTablePerAggregateTypePersistenceStrategy

The `SeparateTablePerAggregateTypePersistenceStrategy` is the primary persistence strategy for the Event Store.  
It creates a separate PostgreSQL table for each `AggregateType`, with all aggregate instances of that type sharing the same table and thereby providing Global ordering across 
instances of the same `AggregateType`.

**Class:** `SeparateTablePerAggregateTypePersistenceStrategy`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type`

#### Constructor Parameters

```java
var persistenceStrategy = new SeparateTablePerAggregateTypePersistenceStrategy(
    jdbi,                                    // JDBI instance
    unitOfWorkFactory,                       // EventStoreUnitOfWorkFactory
    eventMapper,                             // PersistableEventMapper
    configurationFactory,                    // AggregateEventStreamConfigurationFactory
    List.of(/* initial configurations */),   // Pre-registered configurations
    List.of(/* event enrichers */)           // PersistableEventEnricher list
);
```

| Parameter | Type | Description                                                     |
|-----------|------|-----------------------------------------------------------------|
| `jdbi` | `Jdbi` | The JDBI instance for database access                           |
| `unitOfWorkFactory` | `EventStoreUnitOfWorkFactory` | Factory for creating units of work                              |
| `eventMapper` | `PersistableEventMapper` | Maps domain events to `PersistableEvent`                        |
| `aggregateEventStreamConfigurationFactory` | `AggregateEventStreamConfigurationFactory` | Factory for creating aggreate stream persistence configurations |
| `aggregateTypeConfigurations` | `List<SeparateTablePerAggregateEventStreamConfiguration>` | Pre-registered aggregate configurations                         |
| `persistableEventEnrichers` | `List<PersistableEventEnricher>` | Enrichers called after event mapping                            |

#### Security Warning

> ⚠️ **WARNING:** Table names and column names are used directly in SQL statements via string concatenation.
>
> **You MUST sanitize all configuration values to prevent SQL injection.**
> See the [Security](#security) section for more details.

**Parameters requiring sanitization:**

| Parameter | Risk |
|-----------|------|
| `AggregateType` | Converted to table name |
| `eventStreamTableName` | Used directly in SQL |
| `eventStreamTableColumnNames` | All column names used in SQL |

### SeparateTablePerAggregateTypeEventStreamConfigurationFactory

When you register a new `AggregateType` with the Event Store (via `addAggregateEventStreamConfiguration`), the system needs to know how to persist events for that type: 
- which table to use
- what column names
- how to serialize JSON, etc. 
- 
- The `SeparateTablePerAggregateTypeEventStreamConfigurationFactory` provides these settings consistently across all your `AggregateType`s.

**Why use a factory?**

Rather than manually creating a `SeparateTablePerAggregateEventStreamConfiguration` for each aggregate type with identical settings (JSON serializer, column types, tenant serializer), the factory:

1. **Centralizes shared configuration** - Define JSON serialization, column types, and multitenancy once
2. **Generates table names automatically** - Derives table names from `AggregateType` (e.g., `Orders` → `orders_events` per default)
3. **Ensures consistency** - All aggregate types use the same serialization and storage settings
4. **Simplifies registration** - Just provide the `AggregateType` and ID class; the factory handles the rest

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                    EventStore Registration Flow                             │
├─────────────────────────────────────────────────────────────────────────────┤
│                                                                             │
│  eventStore.addAggregateEventStreamConfiguration(                           │
│      AggregateType.of("Orders"), OrderId.class)                             │
│                         │                                                   │
│                         ▼                                                   │
│  ┌─────────────────────────────────────────────────────────────────────┐    │
│  │  SeparateTablePerAggregateTypeEventStreamConfigurationFactory       │    │
│  │  ─────────────────────────────────────────────────────────────────  │    │
│  │  • resolveEventStreamTableName: "Orders" → "orders_events"          │    │
│  │  • jsonSerializer: Jackson3JSONEventSerializer                      │    │
│  │  • aggregateIdColumnType: UUID                                      │    │
│  │  • eventJsonColumnType: JSONB                                       │    │
│  │  • tenantSerializer: TenantIdSerializer                             │    │
│  └─────────────────────────────────────────────────────────────────────┘    │
│                         │                                                   │
│                         ▼                                                   │
│  ┌─────────────────────────────────────────────────────────────────────┐    │
│  │  SeparateTablePerAggregateEventStreamConfiguration (for Orders)     │    │
│  │  ─────────────────────────────────────────────────────────────────  │    │
│  │  • aggregateType: "Orders"                                          │    │
│  │  • eventStreamTableName: "orders_events"                            │    │
│  │  • aggregateIdSerializer: CharSequenceTypeIdSerializer<OrderId>     │    │
│  │  • (inherits all settings from factory)                             │    │
│  └─────────────────────────────────────────────────────────────────────┘    │
│                                                                             │
└─────────────────────────────────────────────────────────────────────────────┘
```

**Class:** `SeparateTablePerAggregateTypeEventStreamConfigurationFactory`  
**Package:** `dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type`

#### Factory Methods

**Single-Tenant (Default):**

```java
// Minimal configuration - uses defaults
var factory = SeparateTablePerAggregateTypeEventStreamConfigurationFactory
    .standardSingleTenantConfiguration(
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB
    );

// With custom table naming
var factory = SeparateTablePerAggregateTypeEventStreamConfigurationFactory
    .standardSingleTenantConfiguration(
        aggregateType -> "events_" + aggregateType.toString().toLowerCase(), // ⚠️ See Security warning above
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB
        EventStreamTableColumnNames.defaultColumnNames(),
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB
    );
```

**Multi-Tenant:**

```java
var factory = SeparateTablePerAggregateTypeEventStreamConfigurationFactory
    .standardConfiguration(
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB,
        new TenantSerializer.TenantIdSerializer()
    );

// With custom table naming and column names
var factory = SeparateTablePerAggregateTypeEventStreamConfigurationFactory
    .standardConfiguration(
        aggregateType -> aggregateType + "_events", // ⚠️ See Security warning above
        EventStreamTableColumnNames.defaultColumnNames(),
        jsonSerializer,
        IdentifierColumnType.UUID,
        JSONColumnType.JSONB,
        new TenantSerializer.TenantIdSerializer()
    );
```

#### Full Constructor

For complete control over all configuration options:

```java
var factory = SeparateTablePerAggregateTypeEventStreamConfigurationFactory.builder()
    .setResolveEventStreamTableName(aggregateType -> aggregateType + "_events")  // ⚠️ See Security warning above
    .setEventStreamTableColumnNames(EventStreamTableColumnNames.defaultColumnNames())
    .setQueryFetchSize(100)
    .setJsonSerializer(jsonSerializer)
    .setAggregateIdColumnType(IdentifierColumnType.UUID)
    .setEventIdColumnType(IdentifierColumnType.UUID)
    .setCorrelationIdColumnType(IdentifierColumnType.UUID)
    .setEventJsonColumnType(JSONColumnType.JSONB)
    .setEventMetadataJsonColumnType(JSONColumnType.JSONB)
    .setTenantSerializer(new TenantSerializer.TenantIdSerializer())
    .build();
```

#### Configuration Parameters

| Parameter | Type | Default | Description                                                             |
|-----------|------|---------|-------------------------------------------------------------------------|
| `resolveEventStreamTableName` | `Function<AggregateType, String>` | `type + "_events"` | Resolves table name from aggregate type - ⚠️ See Security warning above |
| `eventStreamTableColumnNames` | `EventStreamTableColumnNames` | `defaultColumnNames()` | Column names for event stream table - ⚠️ See Security warning above     |
| `queryFetchSize` | `int` | 100 | SQL fetch size for queries                                              |
| `jsonSerializer` | `JSONEventSerializer` | Required | Serializer for events and metadata                                      |
| `aggregateIdColumnType` | `IdentifierColumnType` | Required | SQL type for aggregate ID                                               |
| `eventIdColumnType` | `IdentifierColumnType` | Same as aggregate ID | SQL type for event ID                                                   |
| `correlationIdColumnType` | `IdentifierColumnType` | Same as aggregate ID | SQL type for correlation ID                                             |
| `eventJsonColumnType` | `JSONColumnType` | Required | SQL type for event JSON                                                 |
| `eventMetadataJsonColumnType` | `JSONColumnType` | Same as event JSON | SQL type for metadata JSON                                              |
| `tenantSerializer` | `TenantSerializer` | `NoSupportForMultiTenancySerializer` | Tenant serialization strategy                                           |

#### Column Type Options

**IdentifierColumnType:**

| Type | PostgreSQL Type | Use Case                                                                              |
|------|-----------------|---------------------------------------------------------------------------------------|
| `UUID` | `UUID` | UUID-based identifiers (recommended - unless your aggregate identifiers aren't UUIDs) |
| `TEXT` | `TEXT` | String-based identifiers                                                              |

**JSONColumnType:**

| Type | PostgreSQL Type | Use Case |
|------|-----------------|----------|
| `JSONB` | `JSONB` | Recommended - supports indexing and querying |
| `JSON` | `JSON` | Raw JSON storage |

### `EventStreamTableColumnNames`

Defines the column names for event stream tables. Use `defaultColumnNames()` for standard naming or create custom column names:

```java
// Default column names
var columnNames = EventStreamTableColumnNames.defaultColumnNames();

// Custom column names using builder - ⚠️ See Security warning above
var columnNames = EventStreamTableColumnNames.builder()
    .globalOrderColumn("global_seq")
    .timestampColumn("created_at")
    .eventIdColumn("event_uuid")
    .aggregateIdColumn("stream_id")
    .eventOrderColumn("stream_position")
    .eventTypeColumn("event_class")
    .eventRevisionColumn("schema_version")
    .eventPayloadColumn("payload")
    .eventMetaDataColumn("metadata")
    .causedByEventIdColumn("caused_by")
    .correlationIdColumn("correlation")
    .tenantColumn("tenant_id")
    .build();
```

**Default Column Names:**

| Column | Default Name | Description |
|--------|--------------|-------------|
| `globalOrderColumn` | `global_order` | Sequence across all aggregates |
| `timestampColumn` | `timestamp` | Event timestamp (UTC) |
| `eventIdColumn` | `event_id` | Unique event identifier |
| `aggregateIdColumn` | `aggregate_id` | Aggregate instance identifier |
| `eventOrderColumn` | `event_order` | Sequence within aggregate |
| `eventTypeColumn` | `event_type` | Event class or name |
| `eventRevisionColumn` | `event_revision` | Schema version |
| `eventPayloadColumn` | `event_payload` | Serialized event JSON |
| `eventMetaDataColumn` | `event_metadata` | Serialized metadata JSON |
| `causedByEventIdColumn` | `caused_by_event_id` | Causal event reference |
| `correlationIdColumn` | `correlation_id` | Correlation tracking |
| `tenantColumn` | `tenant` | Multi-tenancy identifier |

#### Security Warning

> ⚠️ **WARNING:** All column names are used directly in SQL statements via string concatenation.
>
> Column names are validated using `PostgresqlUtil.checkIsValidTableOrColumnName()` but this provides **initial defense only** and does NOT guarantee complete SQL injection protection.
>
> **You MUST derive column names from controlled, trusted sources only.**

See integration tests for complete configuration examples:
- [`SingleTenantPostgresqlEventStoreIT`](src/test/java/dk/trustworks/essentials/components/eventsourced/eventstore/postgresql/SingleTenantPostgresqlEventStoreIT.java)
- [`MultiTenantPostgresqlEventStoreIT`](src/test/java/dk/trustworks/essentials/components/eventsourced/eventstore/postgresql/MultiTenantPostgresqlEventStoreIT.java)

---

## Related Modules

| Module | Description |
|--------|-------------|
| [eventsourced-aggregates](../eventsourced-aggregates/README.md) | Aggregate patterns, `EventStreamEvolver`, `AnnotationBasedInMemoryProjector` |
| [spring-postgresql-event-store](../spring-postgresql-event-store/README.md) | Spring transaction integration |
| [spring-boot-starter-postgresql-event-store](../spring-boot-starter-postgresql-event-store/README.md) | Spring Boot auto-configuration |
| [foundation](../foundation/README.md) | Core infrastructure (UnitOfWork, FencedLock, DurableQueues, Inbox) |
| [postgresql-distributed-fenced-lock](../postgresql-distributed-fenced-lock/README.md) | Distributed locking for exclusive subscriptions |
| [postgresql-queue](../postgresql-queue/README.md) | Durable queues for `EventProcessor` and `ViewEventProcessor` |
| [foundation-types](../foundation-types/README.md) | Common types (`AggregateType`, `EventId`, `EventOrder`, `GlobalEventOrder`, `SubscriberId`, etc.) |
