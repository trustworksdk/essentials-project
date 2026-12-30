```
 ╔════════════════════════════════════════════════════════════════════════════════════════╗
 ║                                                                                        ║
 ║     ███████╗███████╗███████╗███████╗███╗   ██╗████████╗██╗ █████╗ ██╗     ███████╗     ║
 ║     ██╔════╝██╔════╝██╔════╝██╔════╝████╗  ██║╚══██╔══╝██║██╔══██╗██║     ██╔════╝     ║
 ║     █████╗  ███████╗███████╗█████╗  ██╔██╗ ██║   ██║   ██║███████║██║     ███████╗     ║
 ║     ██╔══╝  ╚════██║╚════██║██╔══╝  ██║╚██╗██║   ██║   ██║██╔══██║██║     ╚════██║     ║
 ║     ███████╗███████║███████║███████╗██║ ╚████║   ██║   ██║██║  ██║███████╗███████║     ║
 ║     ╚══════╝╚══════╝╚══════╝╚══════╝╚═╝  ╚═══╝   ╚═╝   ╚═╝╚═╝  ╚═╝╚══════╝╚══════╝     ║
 ║                                                                                        ║
 ║                     Java 25+ Building Blocks for Strongly-Typed Code                   ║
 ║                                                                                        ║
 ╚════════════════════════════════════════════════════════════════════════════════════════╝
```

> High-level, strongly-typed building blocks for Java 25+ applications—framework-independent core with seamless integrations

📖 **LLM Context:** [LLM.md](LLM/LLM.md)

> **NOTE:** This library is WORK-IN-PROGRESS

---

## Table of Contents

- [What is Essentials?](#what-is-essentials)
- [License](#license)
- [Why Choose Essentials?](#why-choose-essentials)
- [When Should You Use This?](#when-should-you-use-this)
- [Quick Start](#quick-start)
- [Claude Code Plugin](#claude-code-plugin)
- [Module Overview](#module-overview)
  - [Core Modules](#core-modules)
  - [Type Integrations](#type-integrations)
  - [Advanced Components](#advanced-components)
- [Getting Started](#getting-started)
- [Version Compatibility](#version-compatibility)
- ⚠️ [Security](#security)
- [Testing](#testing)
  - [Editing the LLM docs](#editing-the-llm-docs)
- [Resources](#resources)


---

## What is Essentials?

Essentials is a set of Java 25+ building blocks designed to help you write **strongly-typed, self-documenting code** without framework lock-in.

**Core Modules:** Zero-dependency utilities providing **semantic types**, immutable value objects, functional primitives, and reactive patterns.

**Integration Modules:** Seamless support for Jackson, Spring Boot, Spring Data, JPA, JDBI, Avro, and more.

**Advanced Components:** Production-ready infrastructure patterns (`Event Store`, `Event Sourcing`, `Distributed Locks`, `Durable Queues`, `Inbox`/`Outbox`) using your existing PostgreSQL or MongoDB database.

**Choose your path:**
- Use **core modules** for strongly-typed domain modeling in any Java application using **semantic types** (think `OrderId` instead of `String`)
- Add **integration modules** for framework-specific serialization and persistence of **semantic types**
- Use **components** for distributed systems requiring event sourcing, queues, and coordination

**New to event sourcing or CQRS?** [docs/concepts.md](docs/concepts.md) explains the vocabulary — event,
command, decider, projection, aggregate, slice, and the components underneath — and links each word to the
doc that owns its API. [docs/event-sourcing-vs-crud/](docs/event-sourcing-vs-crud/) shows the same ideas as
an animated, side-by-side walkthrough.

---
## License

Essentials is released under version 2.0 of the [Apache License](https://www.apache.org/licenses/LICENSE-2.0).

--- 

## Why Choose Essentials?

### ✅ Eliminate Primitive Obsession

Stop passing `String orderId, String customerId` and hoping you get the order right. Semantic types make code self-documenting and catch errors at compile time:

```java
// Before: What are these strings? Easy to mix up!
public void processOrder(String orderId, String customerId, BigDecimal amount) { ... }
processOrder(customerId, orderId, amount);  // Compiles, but wrong!

// After: Compiler catches mistakes
public void processOrder(OrderId orderId, CustomerId customerId, Amount amount) { ... }
processOrder(customerId, orderId, amount);  // Compile error!
```

Creating semantic types takes just 4 lines:

```java
public class OrderId extends CharSequenceType<OrderId> implements Identifier {
    public OrderId(CharSequence value) { super(value); }
    public OrderId(String value) { super(value); }
    public static OrderId of(CharSequence value) { return new OrderId(value); }
}
```

### ✅ Zero-Dependency Core

Core modules (`shared`, `types`, `immutable`, `reactive`) have **no runtime dependencies** (except SLF4J as `provided`). Your application controls its dependency tree.

### ✅ Framework-Independent with Easy Integrations

Write your domain logic once. Integrate with your preferred frameworks through dedicated modules:

| Framework | Module | Purpose                                                      |
|-----------|--------|--------------------------------------------------------------|
| Jackson 3 | `types-jackson3` | JSON serialization for **Semantic Types** (Jackson 3, matching Spring Boot 4) |
| Spring Data MongoDB | `types-springdata-mongo` | MongoDB persistence for **Semantic Types**                    |
| Spring Data JPA | `types-springdata-jpa` | JPA persistence for **Semantic Types**                        |
| JDBI v3 | `types-jdbi` | `Jdbi` SQL argument and result mapping for **Semantic Types** |
| Apache Avro | `types-avro` | Binary serialization for **Semantic Types**                                        |
| Spring WebMvc/WebFlux | `types-spring-web` | Path/request parameter conversion for **Semantic Types**         |

### ✅ Provided Scope for Third-Party Dependencies

Integration modules use Maven `provided` scope—dependencies are **NOT transitive**.  
You control which versions of Jackson, Spring, and other frameworks your application uses!

```xml
<dependency>
    <groupId>dk.trustworks.essentials</groupId>
    <artifactId>types-jackson3</artifactId>
    <version>${essentials.version}</version>
</dependency>
<!-- You add Jackson yourself at your preferred version -->
<dependency>
    <groupId>tools.jackson.core</groupId>
    <artifactId>jackson-databind</artifactId>
    <version>${jackson.version}</version>
</dependency>
```

### ✅ Choosing the Jackson Major

From 0.60 Essentials supports **Jackson 3 only** (`tools.jackson.core`, matching Spring Boot 4). Depend on
`types-jackson3` and `immutable-jackson3`; the Jackson 2 modules `types-jackson` and `immutable-jackson` no longer exist.
The class names are unchanged (e.g. `dk.trustworks.essentials.jackson.types.EssentialTypesJacksonModule`), so a 0.50-era
Jackson 2 jar left on the classpath would clash with them — `EssentialsJacksonModules` detects that and fails fast with an
`IllegalStateException`.

The persisted JSON format did **not** change: Jackson 3 writes byte-identical JSON to what the 0.50 Jackson 2 mapper
wrote, so data persisted by a 0.50 deployment stays readable. That equivalence is enforced by golden wire-format tests
whose documents were written by the old Jackson 2 mapper. Build every mapper used for persistence through
`EssentialsObjectMappers`; a hand-assembled one drifts from that contract.

**Upgrading from 0.50 (Jackson 2):** swap the artifact ids to `types-jackson3`/`immutable-jackson3`, change
`com.fasterxml.jackson.databind` imports to `tools.jackson.databind` (the annotations in `com.fasterxml.jackson.annotation`,
such as `@JsonProperty`/`@JsonCreator`, are shared by Jackson 3 and stay as they are), and replace
`JacksonJSONSerializer`/`JacksonJSONEventSerializer` with `Jackson3JSONSerializer`/`Jackson3JSONEventSerializer`
(or simply `EssentialsObjectMappers.createJSONSerializer()` / `EssentialsJSONEventSerializers.create()`).
See [MIGRATION-0.60.md](docs/releases/MIGRATION-0.60.md).

#### Two things to check in your own event/payload classes when upgrading from Jackson 2

Both are silent — the JSON keeps being *written* correctly and only fails on the way back in.

1. **Constructor parameter names now matter.** Jackson 3 reads them from the bytecode and treats any constructor as an
   implicit properties-based creator, even when a no-arg constructor exists; the 0.50 Jackson 2 mapper populated fields instead. A
   parameter whose name differs from the JSON property it ends up in receives `null`, so the object fails its own
   validation or comes back half-populated:

   ```java
   // Breaks under Jackson 3: the parameter is "priceValidity", the persisted property is "priceValidityPeriod"
   public InitialPriceSet(ProductId forProduct, PriceId priceId, Money price, TimeWindow priceValidity) {
       super(forProduct, priceId, priceValidity);   // assigns this.priceValidityPeriod
   }
   ```

   Rename the parameter to match the property, or annotate it with `@JsonProperty("priceValidityPeriod")` — that
   annotation lives in `com.fasterxml.jackson.annotation`, which Jackson 3 still uses. The same applies to classic
   `Event<ID>` subclasses that take an `orderId` and pass it to `aggregateId(...)`: the property is `aggregateId`.

2. **`@JsonDeserialize(keyUsing = …)` stops applying.** It lives in Jackson 2's
   `com.fasterxml.jackson.databind.annotation` package, which Jackson 3 does not read. For maps keyed by an Essentials
   value type you no longer need it at all — `types-jackson3` handles those keys itself. For other key types, switch the
   import to `tools.jackson.databind.annotation`.

### ✅ Production-Ready Infrastructure Components

For distributed applications, Essentials Components provide:
- **Event Store** with subscriptions, processors, and optional Hybrid CDC (`pgoutput` default, `wal2json` optional) fallback-to-polling (PostgreSQL)
- **Event Sourcing** with `AggregateRoot`s, `Decider`, `Evolver`, `Repositories`, `Snapshot Repositories` (PostgreSQL)
- **Distributed Fenced Locks** for leader election and singleton workers
- **Durable Queues** with retry, DLQ, and ordered delivery
- **Inbox/Outbox** patterns for reliable messaging

All using your existing database—no Redis, Kafka, Axon-Server, or EventStoreDB required for intra-service coordination.

### Database & Technology Support

#### Foundation Components

| Database | Locks | Queues | Inbox/Outbox | Transaction Support    |
|----------|-------|--------|--------------|------------------------|
| **PostgreSQL** | ✅ | ✅ | ✅ | JDBI + Spring JDBC/JPA |
| **MongoDB** | ✅ | ✅ | ✅ | Spring Data MongoDB    |

#### Event-Driven Components (PostgreSQL Only)

| Database | Event Store | Subscriptions | Event Processor | Aggregates |
|----------|-------------|---------------|-----------------|------------|
| **PostgreSQL** | ✅ Full-featured | ✅ | ✅ | ✅ |
| **MongoDB** | ❌ | ❌ | ❌ | ❌ |

---

## When Should You Use This?

### ✅ Good Fit

| Use Case | Recommended Modules                                                                                                           |
|----------|-------------------------------------------------------------------------------------------------------------------------------|
| **Strongly-typed domain models** | `types` + framework integrations (including Kotlin support)                                                                   |
| **Immutable value objects** | `immutable`, `immutable-jackson3`                                                                                             |
| **Event-driven architecture** | `reactive` (`EventBus`, `CommandBus`)                                                                                         |
| **Event sourcing & CQRS** | Components: `postgresql-event-store`, `eventsourced-aggregates` and for Kotlin `kotlin-eventsourcing` |
| **Distributed coordination** | Components: `postgresql-distributed-fenced-lock`, `postgresql-queue`, `springdata-mongo-queue`, `springdata-mongo-distributed-fenced-lock` |
| **Reliable messaging** | Components: `foundation` (`Inbox`/`Outbox`)                                                                                       |

### ❌ Not a Good Fit

- **Cross-service messaging** at scale—use Kafka, RabbitMQ
- **Cross-service distributed locks**—use Zookeeper, etcd
- **Extreme throughput requirements**—millions of events/second need specialized stores

---

## Quick Start

`${essentials.version}` below is the Essentials release you build against: the newest one on Maven Central under
`dk.trustworks.essentials`. See [Version Compatibility](#version-compatibility) for the Java, Spring Boot and Kotlin
it needs. New to the vocabulary? Read [docs/concepts.md](docs/concepts.md) first.

### Path 1: Strongly-Typed Domain Models

**1. Add dependencies:**
```xml
<dependency>
    <groupId>dk.trustworks.essentials</groupId>
    <artifactId>types</artifactId>
    <version>${essentials.version}</version>
</dependency>
<dependency>
    <groupId>dk.trustworks.essentials</groupId>
    <artifactId>types-jackson3</artifactId>
    <version>${essentials.version}</version>
</dependency>
```

**2. Create semantic types:**
```java
public class OrderId extends CharSequenceType<OrderId> implements Identifier {
    public OrderId(CharSequence value) { super(value); }
    public OrderId(String value) { super(value); }
    public static OrderId of(CharSequence value) { return new OrderId(value); }
    public static OrderId random() { return new OrderId(RandomIdGenerator.generate()); }
}

public class Quantity extends IntegerType<Quantity> {
    public Quantity(Integer value) {
        super(value);
        FailFast.requireTrue(value >= 0, "Quantity cannot be negative");
    }
    public static Quantity of(int value) { return new Quantity(value); }
}
```

**3. Use in your domain** (`Amount`, `CurrencyCode` and `Percentage` ship with the `types` module):
```java
public class CreateOrder {
    public final OrderId                  id;
    public final Amount                   totalAmount;
    public final CurrencyCode             currency;
    public final Percentage               salesTax;
    public final Map<ProductId, Quantity> orderLines;
}
```

**4. Configure Jackson (Jackson 3):**
```java
JsonMapper mapper = JsonMapper.builder()
                              .addModule(new EssentialTypesJacksonModule())
                              .build();
```

### Path 2: Event-Driven Components (Spring Boot)

For distributed applications with event sourcing, queues, and locks:

**1. Add Spring Boot starter:**
```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-postgresql-event-store</artifactId>
    <version>${essentials.version}</version>
</dependency>
```

**2. Configure database:**
```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/myapp
    username: ${DB_USER}
    password: ${DB_PASSWORD}
```

**3. Inject auto-configured components:**
```java
@Service
public class OrderService {
    private final EventStore eventStore;
    private final DurableQueues queues;
    private final FencedLockManager locks;

    // All auto-configured by Spring Boot—just inject and use
}
```

**4. Record and react to events.** The starter gives you the event store; how you make decisions with it is
your choice of style. Each of these walks through a complete service:

- **Aggregate style (Java):** [components/README.md — Example 2: Event Sourced Order Service](components/README.md#example-2-full-event-driven---event-sourced-order-service):
  events, an `AggregateRoot`, a command handler, a view, and an integration.
- **Decider style (Java):** one small function per command, `EventStreamDecider` + `EventStreamEvolver`
  ([LLM-eventsourced-aggregates.md](LLM/LLM-eventsourced-aggregates.md#eventstreamdecider-functional); its
  [Pattern Selection](LLM/LLM-eventsourced-aggregates.md#pattern-selection) helps you choose).
- **Decider style (Kotlin):** `Decider` + `Evolver` and given/when/then tests
  ([LLM-kotlin-eventsourcing.md](LLM/LLM-kotlin-eventsourcing.md)).
- **Let Claude Code scaffold it:** the [Claude Code plugin](#claude-code-plugin)'s `/essentials:init` creates a
  verified project, and `/essentials:add-slice` adds one feature at a time, in the decider style.

Projections, event processors and the reliability components are in
[Essentials Components](components/README.md). Before production, scan [LLM/LLM-traps.md](LLM/LLM-traps.md): the
things that compile and then fail at runtime. Runnable demo projects are in [examples/](examples/).

---

## Claude Code Plugin

The `essentials` plugin for [Claude Code](https://claude.com/claude-code) ships from this repository
(`essentials-plugin/`). It gives Claude the framework's own documentation and the rules for structuring an
Essentials application, plus commands that create, extend, audit and upgrade one.

### What it does

- **Framework knowledge.** The `essentials-docs` skill loads on its own when a question or a file touches
  `dk.trustworks.essentials.*`. It answers from the same LLM docs this repository maintains in `LLM/`,
  including the traps index, rather than from memory.
- **New projects.** `/essentials:init` asks a few questions (Kotlin or Java, WebFlux or WebMvc, the database
  profile, an optional React frontend, Docker Compose). It then renders a Spring Boot + Maven project wired to
  the stack contract, lints it, builds it and starts its Spring context before handing it over.
- **Vertical slices.** `/essentials:add-slice` scaffolds a command, view, automation or translation slice:
  source, a `slice.yaml` manifest, a per-slice `CLAUDE.md`, a test and the Spring wiring. The
  `essentials-change` skill handles a change described in prose. `/essentials:slice-check` audits a project
  against the slice-design rules, and `/essentials:slice-discover` maps an existing codebase onto them.
- **Seeing the architecture.** `/essentials:slice-map` prints contexts, slices and the event flow between
  them. `/essentials:slice-map-html` writes the Slice Atlas, a self-contained HTML page with Event Modeling
  boards, a diff against a git baseline, field lineage and a coupling matrix.
- **Keeping a project current.** `/essentials:upgrade` audits an existing project against what the plugin
  ships and can move it to a newer Essentials release, code migrations included. `/essentials:review`
  reviews a change against the traps, the stack contract and the slice rules.

### How it works

The model asks the questions and makes the judgement calls. Everything mechanical is a script under
`essentials-plugin/scripts/`: rendering a project or a slice, parsing manifests, reading the facts of a source
file, and checking the stack contract. Each script's output is checked by committed goldens, so the same
answers always produce the same files. This repository's CI compiles and starts what the templates render
against the framework itself. Another plugin's agent can drive `init` and the slice renderer through a
documented contract (`essentials-plugin/capabilities.json`, `essentials-plugin/references/sdd-contract.md`).

### Install

```text
/plugin marketplace add trustworksdk/essentials-project
/plugin install essentials@essentials-marketplace
```

The plugin's version is the Essentials release it targets, with a `-N` suffix for plugin-only releases
(`<essentials version>-N`). Third-party marketplaces don't auto-update by default: turn that on in the `/plugin`
Marketplaces tab, or run `/plugin marketplace update essentials-marketplace`. Then run `/essentials:intro`
for orientation.

### Requirements

- **macOS or Linux, with the system bash.** `doctor.sh` is written for macOS's bash 3.2 and BSD userland as
  well as for Linux. The docs search and the slice-manifest lint hook use no bash 4 or GNU-only features
  either. Native Windows is not tested.
- **Python 3.11 or newer** for every command that runs a script.
- **[`uv`](https://docs.astral.sh/uv/)** for the scripts that need `pyyaml` or `jsonschema`. They pin their
  dependencies in PEP 723 metadata and run with `uv run --script`. Without `uv`, have both packages installed.
  The renderers are standard library only.
- **JDK 25, Maven and Docker** for `/essentials:init`'s smoke build and `/essentials:upgrade`'s release move.
  Without Docker, init's build is compile-only and says so. `npm` checks a frontend.
- **git** for `/essentials:review` on a branch or a pull request, and for the upgrade branch.

`/essentials:doctor` checks all of this on your machine, says what each missing tool costs, and gives the
install command for your OS. The full description is the [plugin README](essentials-plugin/README.md).

---

## Module Overview

```
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│                                   ESSENTIALS MODULE OVERVIEW                                    │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘

┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ SPRING BOOT AUTO-CONFIGURATION                                                                  │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│  spring-boot-starter-postgresql          spring-boot-starter-postgresql-event-store             │
│  spring-boot-starter-mongodb             spring-boot-starter-admin-api                          │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
                                                   │
                                                   ▼
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ COMPONENTS - PostgreSQL                                                                         │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│  ┌──────────────────────────┐  ┌──────────────────────────┐  ┌──────────────────────────┐       │
│  │ postgresql-event-store   │  │ eventsourced-aggregates  │  │ kotlin-eventsourcing     │       │
│  │ (EventStore, Subs, Proc) │  │ (AggregateRoot, Decider) │  │ (Kotlin DSL)             │       │
│  └──────────────────────────┘  └──────────────────────────┘  └──────────────────────────┘       │
│  ┌──────────────────────────┐  ┌──────────────────────────┐  ┌──────────────────────────┐       │
│  │postgresql-distributed-   │  │ postgresql-queue         │  │ postgresql-document-db   │       │
│  │fenced-lock               │  │ (DurableQueues+DLQ)      │  │ (Kotlin DocumentDB)      │       │
│  └──────────────────────────┘  └──────────────────────────┘  └──────────────────────────┘       │
│  ┌──────────────────────────┐                                                                   │
│  │spring-postgresql-event-  │                                                                   │
│  │store (Spring Tx)         │                                                                   │
│  └──────────────────────────┘                                                                   │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘

┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ COMPONENTS - MongoDB                                                                            │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│  ┌────────────────────────────────────┐  ┌────────────────────────────────────┐                 │
│  │ springdata-mongo-distributed-      │  │ springdata-mongo-queue             │                 │
│  │ fenced-lock                        │  │ (DurableQueues+DLQ)                │                 │
│  └────────────────────────────────────┘  └────────────────────────────────────┘                 │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘

┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ COMPONENTS - Foundation & Admin API                                                             │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│  ┌──────────────────┐  ┌──────────────────┐  ┌──────────────────┐  ┌──────────────────┐         │
│  │ foundation-types │  │ foundation       │  │ foundation-test  │  │ admin-api-spec   │         │
│  │ (Common Types)   │  │ (UnitOfWork,     │  │ (Test Utils)     │  │ (Admin contract) │         │
│  │                  │  │  Inbox/Outbox)   │  │                  │  │                  │         │
│  └──────────────────┘  └──────────────────┘  └──────────────────┘  └──────────────────┘         │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
                                                   │
                                                   ▼
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ TYPE INTEGRATIONS (provided scope - framework-specific)                                         │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│  types-jackson3         types-springdata-mongo    types-springdata-jpa    types-jdbi            │
│  types-avro             types-spring-web          immutable-jackson3                            │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
                                                   │
                                                   ▼
┌─────────────────────────────────────────────────────────────────────────────────────────────────┐
│ CORE MODULES (zero dependencies except SLF4J as provided)                                       │
├─────────────────────────────────────────────────────────────────────────────────────────────────┤
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐                         │
│  │ shared       │  │ types        │  │ immutable    │  │ reactive     │                         │
│  │ (Tuples,     │  │ (Semantic    │  │ (Immutable   │  │ (EventBus,   │                         │
│  │  Reflection, │  │  Types)      │  │  Value       │  │  CommandBus) │                         │
│  │  Validation) │  │              │  │  Objects)    │  │              │                         │
│  └──────────────┘  └──────────────┘  └──────────────┘  └──────────────┘                         │
└─────────────────────────────────────────────────────────────────────────────────────────────────┘
```

### Core Modules

Zero-dependency building blocks:

| Module | Purpose | Documentation |
|--------|---------|---------------|
| [shared](shared/README.md) | Tuples, collections, reflection, validation, exceptions, message formatting | [LLM](LLM/LLM-shared.md) |
| [types](types/README.md) | Semantic types via `SingleValueType` (OrderId, Amount, Percentage, etc.) | [LLM](LLM/LLM-types.md) |
| [immutable](immutable/README.md) | Immutable value objects with auto-generated `equals`/`hashCode`/`toString` | [LLM](LLM/LLM-immutable.md) |
| [reactive](reactive/README.md) | LocalEventBus, LocalCommandBus for in-memory event-driven patterns | [LLM](LLM/LLM-reactive.md) |

**Core Module Dependencies:**

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                        CORE MODULE DEPENDENCY GRAPH                         │
└─────────────────────────────────────────────────────────────────────────────┘

                           ┌──────────────────────┐
                           │                      │
                           │      reactive        │
                           │                      │
                           │  • LocalEventBus     │
                           │  • LocalCommandBus   │
                           │  • Interceptors      │
                           │                      │
                           └──────────┬───────────┘
                                      │
                                      │ depends on
                                      │
                                      ▼
     ┌────────────────────┐      ┌──────────────────────┐
     │                    │      │                      │
     │     immutable      │      │        types         │
     │                    │      │                      │
     │  • ValueObject     │      │  • SingleValueType   │
     │  • @Exclude        │      │  • Amount, %         │
     │    annotations     │      │  • CurrencyCode      │
     │                    │      │  • Identifiers       │
     │                    │      │                      │
     └────────────────────┘      └───────────┬──────────┘
              │                              │
              │                              │ depends on
              │                              │
              │                              ▼
              │                 ┌──────────────────────────────────┐
              │                 │                                  │
              └────────────────▶│           shared                 │
                                │                                  │
                                │  • Tuples (Pair, Triple)         │
                                │  • FailFast validation           │
                                │  • Reflection (Reflector)        │
                                │  • Collections utilities         │
                                │  • MessageFormatter              │
                                │  • Checked* interfaces           │
                                │  • InterceptorChain              │
                                │  • PatternMatchingInvoker        │
                                │                                  │
                                │  Zero dependencies               │
                                │  (except SLF4J as provided)      │
                                │                                  │
                                └──────────────────────────────────┘

Legend:
  ▼  = depends on
  Module dependencies are managed via Maven with zero transitive runtime dependencies
```

### Type Integrations

Type-Integration [LLM Documentation](LLM/LLM-types-integrations.md)

Framework-specific support for semantic types (all use `provided` scope):

| Module | Framework | Purpose | LLM Documentation                        |
|--------|-----------|---------|------------------------------------------|
| [types-jackson3](types-jackson3/README.md) | Jackson 3 | JSON serialization/deserialization | [LLM](LLM/LLM-types-jackson.md)          |
| [types-springdata-mongo](types-springdata-mongo/README.md) | Spring Data MongoDB | MongoDB persistence + ID generation | [LLM](LLM/LLM-types-springdata-mongo.md) |
| [types-springdata-jpa](types-springdata-jpa/README.md) | Spring Data JPA | JPA persistence (experimental) | [LLM](LLM/LLM-types-springdata-jpa.md)   |
| [types-jdbi](types-jdbi/README.md) | JDBI v3 | SQL argument/column mapping | [LLM](LLM/LLM-types-jdbi.md)             |
| [types-avro](types-avro/README.md) | Apache Avro | Binary serialization with logical types | [LLM](LLM/LLM-types-avro.md)             |
| [types-spring-web](types-spring-web/README.md) | Spring WebMvc/WebFlux | `@PathVariable`/`@RequestParam` conversion | [LLM](LLM/LLM-types-spring-web.md)       |
| [immutable-jackson3](immutable-jackson3/README.md) | Jackson 3 | Deserialization for immutable classes | [LLM](LLM/LLM-immutable-jackson.md)      |

### Advanced Components

Production-ready infrastructure patterns. See [Essentials Components](components/README.md) for complete documentation.  
Components [LLM Documentation](LLM/LLM-components.md)

**Spring Boot Starters:**

| Starter | What It Provides | LLM Documentation |
|---------|------------------|-------------------|
| [spring-boot-starter-postgresql](components/spring-boot-starter-postgresql/README.md) | UnitOfWork, FencedLocks, DurableQueues, Inbox/Outbox, CommandBus | [LLM](LLM/LLM-spring-boot-starter-modules.md) |
| [spring-boot-starter-postgresql-event-store](components/spring-boot-starter-postgresql-event-store/README.md) | All above + EventStore, Subscriptions, EventProcessors, Aggregates | [LLM](LLM/LLM-spring-boot-starter-modules.md) |
| [spring-boot-starter-postgresql-event-log](components/spring-boot-starter-postgresql-event-log/README.md) | **Preview, off by default.** With `essentials.event-log.enabled=true`: `spring-boot-starter-postgresql`'s components + the new event store engine (`EventLog`) and its `EventStore` adapter. Runs instead of the classic event store, never beside it on the same aggregate types | [LLM](LLM/LLM-spring-boot-starter-modules.md) |
| [spring-boot-starter-durable-workflows](components/durable-workflows/README.md#modules) | **Unreleased, not on Maven Central.** With `essentials.workflows.enabled=true`: the workflow engine on top of `spring-boot-starter-postgresql-event-log` | [LLM](LLM/LLM-durable-workflows.md#enabling-it-with-the-starter) |
| [spring-boot-starter-mongodb](components/spring-boot-starter-mongodb/README.md) | MongoDB equivalents of foundation components | [LLM](LLM/LLM-spring-boot-starter-modules.md) |

**Component Modules:**

| Module | Purpose                                                       | LLM Documentation |
|--------|---------------------------------------------------------------|-------------------|
| [postgresql-event-store](components/postgresql-event-store/README.md) | Full-featured Event Store with subscriptions, gap handling, and optional Hybrid CDC (`pgoutput` default, `wal2json` optional) | [LLM](LLM/LLM-postgresql-event-store.md) |
| [postgresql-event-log](components/postgresql-event-log/README.md) | **Preview.** New event store engine: append, stream loads and subscriptions without CDC or a gap handler. Runs instead of `postgresql-event-store`, never beside it on the same aggregate types | [LLM](LLM/LLM-postgresql-event-log.md) |
| [postgresql-event-log-processor](components/postgresql-event-log-processor/README.md) | **Preview.** Processors for the new engine (`EventLogViewProcessor`, `EventLogReactor`, `EventLogInboxProcessor`, `EventLogPartitionedViewProcessor`) and its `EventStore` adapter (`EventLogEventStore`) | [LLM](LLM/LLM-postgresql-event-log.md) |
| [postgresql-event-log-migration](components/postgresql-event-log-migration/README.md) | **Preview.** Moves aggregate types one way from the classic event store's tables to the new engine's, in the same database | [LLM](LLM/LLM-postgresql-event-log.md#migrating-existing-data) |
| [durable-workflows](components/durable-workflows/README.md) | **Unreleased, not on Maven Central.** Long-running processes as plain Java on the event log: durable steps, timers, signals, compensation, versioning and shadow runs | [LLM](LLM/LLM-durable-workflows.md) |
| [eventsourced-aggregates](components/eventsourced-aggregates/README.md) | AggregateRoot, Decider, Evolver patterns for DDD              | [LLM](LLM/LLM-eventsourced-aggregates.md) |
| [postgresql-distributed-fenced-lock](components/postgresql-distributed-fenced-lock/README.md) | PostgreSQL distributed locking with fence tokens              | [LLM](LLM/LLM-postgresql-distributed-fenced-lock.md) |
| [postgresql-queue](components/postgresql-queue/README.md) | PostgreSQL durable message queues with retry and DLQ          | [LLM](LLM/LLM-postgresql-queue.md) |
| [springdata-mongo-distributed-fenced-lock](components/springdata-mongo-distributed-fenced-lock/README.md) | MongoDB distributed locking with fence tokens                 | [LLM](LLM/LLM-springdata-mongo-distributed-fenced-lock.md) |
| [springdata-mongo-queue](components/springdata-mongo-queue/README.md) | MongoDB durable message queues with retry and DLQ             | [LLM](LLM/LLM-springdata-mongo-queue.md) |
| [postgresql-document-db](components/postgresql-document-db/README.md) | Kotlin Document database using PostgreSQL JSONB               | [LLM](LLM/LLM-postgresql-document-db.md) |
| [kotlin-eventsourcing](components/kotlin-eventsourcing/README.md) | Kotlin DSL for functional event sourcing                      | [LLM](LLM/LLM-kotlin-eventsourcing.md) |

**Event Sourcing Stack Dependencies:**

```
┌──────────────────────────────────────────────────────────────────────────────────────┐
│                         EVENT SOURCING COMPONENT DEPENDENCIES                        │
└──────────────────────────────────────────────────────────────────────────────────────┘

                        ┌────────────────────────────────────┐
                        │                                    │
                        │  spring-boot-starter-postgresql-   │
                        │  event-store                       │
                        │                                    │
                        │  Auto-configures entire stack:     │
                        │  • EventStore + Repositories       │
                        │  • Subscriptions + Processors      │
                        │  • UnitOfWork + Foundation         │
                        │                                    │
                        └─────────────┬──────────────────────┘
                                      │
                                      │ auto-configures
                                      │
                ┌─────────────────────┼─────────────────────┐
                │                     │                     │
                ▼                     ▼                     ▼
┌──────────────────────────┐  ┌──────────────────────┐  ┌──────────────────────────┐
│                          │  │                      │  │                          │
│  eventsourced-aggregates │  │ kotlin-eventsourcing │  │ spring-postgresql-       │
│                          │  │      (optional)      │  │ event-store              │
│  • AggregateRoot         │  │  • Kotlin DSL        │  │                          │
│  • StatefulAggregate     │  │  • Decider           │  │  • Spring Tx support     │
│  • Decider pattern       │  │  • EventEvolver      │  │  • @Transactional        │
│  • EventStreamDecider    │  │  • Functional style  │  │    integration           │
│  • Repositories          │  │                      │  │                          │
│  • Snapshot support      │  │                      │  │                          │
│                          │  │                      │  │                          │
└────────────┬─────────────┘  └──────────┬───────────┘  └────────────┬─────────────┘
             │                           │                           │
             │                           │                           │
             └───────────────────────────┼───────────────────────────┘
                                         │
                                         │ depends on
                                         │
                                         ▼
                         ┌───────────────────────────────────┐
                         │                                   │
                         │   postgresql-event-store          │
                         │                                   │
                         │   Core Event Store:               │
                         │   • ConfigurableEventStore        │
                         │   • Event persistence             │
                         │   • Event streaming               │
                         │   • Subscriptions (with gaps)     │
                         │   • GlobalEventOrder tracking     │
                         │   • EventProcessor framework      │
                         │   • Multitenancy support          │
                         │   • Interceptors                  │
                         │                                   │
                         └─────────────┬─────────────────────┘
                                       │
                                       │ depends on
                                       │
                     ┌─────────────────┼─────────────────┐
                     │                 │                 │
                     ▼                 ▼                 ▼
         ┌──────────────────┐  ┌──────────────────┐  ┌──────────────────┐
         │                  │  │                  │  │                  │
         │ foundation-      │  │  foundation      │  │  postgresql-     │
         │ types            │  │                  │  │  queue           │
         │                  │  │  • UnitOfWork    │  │                  │
         │ • EventId        │  │  • Inbox/Outbox  │  │  • DurableQueues │
         │ • EventOrder     │  │  • FencedLock    │  │  • Used by       │
         │ • Aggregate      │  │  • DurableQueues │  │    EventProc     │
         │   Type           │  │  • CommandBus    │  │                  │
         │ • Correlation    │  │                  │  │                  │
         │   Id             │  │                  │  │                  │
         │                  │  │                  │  │                  │
         └────────┬─────────┘  └────────┬─────────┘  └──────────────────┘
                  │                     │
                  │                     │
                  │                     └──────────────────────┐
                  │                                            │
                  │ depends on                                 │
                  │                                            │
                  ▼                                            ▼
      ┌──────────────────┐                          ┌──────────────────┐
      │                  │                          │                  │
      │  types           │                          │  reactive        │
      │                  │                          │                  │
      │  • Semantic      │                          │  • EventBus      │
      │    types         │                          │  • CommandBus    │
      │                  │                          │  • Interceptors  │
      │                  │                          │                  │
      └────────┬─────────┘                          └────────┬─────────┘
               │                                             │
               │                                             │
               └───────────────────────────────┬─────────────┘
                                               │
                                               │ depends on
                                               │
                                               ▼
                                   ┌──────────────────────┐
                                   │                      │
                                   │      shared          │
                                   │                      │
                                   │  • Tuples            │
                                   │  • Reflection        │
                                   │  • MessageFormatter  │
                                   │  • InterceptorChain  │
                                   │                      │
                                   └──────────────────────┘

Note: PostgreSQL JDBC driver, JDBI v3, Jackson and Project Reactor are required runtime dependencies
```

---

## Getting Started

### Example 1: Semantic Types with Jackson

```java
// 1. Define types
public class CustomerId extends CharSequenceType<CustomerId> implements Identifier {
    public CustomerId(CharSequence value) { super(value); }
    public CustomerId(String value) { super(value); }
    public static CustomerId of(CharSequence value) { return new CustomerId(value); }
}

// 2. Use in commands/events
public record CreateOrder(
    OrderId orderId,
    CustomerId customerId,
    Amount totalAmount,
    CurrencyCode currency
) {}

// 3. Configure Jackson 3 (tools.jackson.databind.json.JsonMapper)
JsonMapper mapper = JsonMapper.builder()
                              .addModule(new EssentialTypesJacksonModule())
                              .build();

// 4. Serialize/deserialize automatically
String json = mapper.writeValueAsString(new CreateOrder(
    OrderId.of("ORD-123"),
    CustomerId.of("CUST-456"),
    Amount.of("199.99"),
    CurrencyCode.USD
));
// {"orderId":"ORD-123","customerId":"CUST-456","totalAmount":"199.99","currency":"USD"}
```

### Example 2: LocalEventBus for Event-Driven Architecture

```java
// Create event bus
LocalEventBus eventBus = LocalEventBus.builder()
    .busName("OrderEvents")
    .parallelThreads(5)
    .onErrorHandler((subscriber, event, ex) -> log.error("Handler failed", ex))
    .build();

// Register handlers
eventBus.addSyncSubscriber(event -> {
    if (event instanceof OrderCreated created) {
        inventoryService.reserve(created.orderId());
    }
});

eventBus.addAsyncSubscriber(event -> {
    if (event instanceof OrderCreated created) {
        emailService.sendConfirmation(created.customerId());
    }
});

// Publish events
eventBus.publish(new OrderCreated(orderId, customerId));
```

### Example 3: LocalCommandBus for CQRS

```java
// Create command bus with handlers
LocalCommandBus commandBus = new LocalCommandBus();
commandBus.addCommandHandler(new OrderCommandHandler(orderRepository));

// Send commands
OrderId orderId = commandBus.send(new CreateOrder(customerId, items));

// Or async
Mono<OrderId> result = commandBus.sendAsync(new CreateOrder(customerId, items));
```

### Example 4: Immutable Value Objects

```java
public class ImmutableOrder extends ImmutableValueObject {
    public final OrderId                  orderId;
    public final CustomerId               customerId;
    @Exclude.EqualsAndHashCode  // Metadata, not part of identity
    public final Instant                  createdAt;
    @Exclude.ToString           // Don't log sensitive data
    public final Money                    totalPrice;

    public ImmutableOrder(OrderId orderId, CustomerId customerId,
                          Instant createdAt, Money totalPrice) {
        this.orderId = orderId;
        this.customerId = customerId;
        this.createdAt = createdAt;
        this.totalPrice = totalPrice;
    }
}

// Auto-generated equals/hashCode/toString based on non-excluded fields
```

---

## Version Compatibility

> **Upgrading from 0.60.x?** Read [docs/releases/MIGRATION-0.61.md](docs/releases/MIGRATION-0.61.md) first — two
> changes need an action from some applications, and seven defaults change silently.

| Essentials Version                                                       | Java | Spring Boot | Jackson                | Kotlin                    | Notes                    |
|--------------------------------------------------------------------------|------|-------------|------------------------|---------------------------|--------------------------|
| [0.61.0+](https://github.com/trustworksdk/essentials-project/tree/main)  | 25+ | 4.1.x | 3 | 2.3+ | Under active development |
| [0.60.0+](https://github.com/trustworksdk/essentials-project/tree/0.60.1) | 25+ | 4.1.x | 3 | 2.3+ | Maintained               |
| [0.50.0+](https://github.com/trustworksdk/essentials-project/tree/0.50.0) | 21+ | 4.0.x | 3 (default) / 2        | 2.2+                      | Maintained               |
| [0.40.24+](https://github.com/trustworksdk/essentials-project/tree/0.40.28) | 17+ | 3.3.x | 2 | 2.1+ | No longer maintained     |

**Java 25 is a hard floor, not a recommendation.** Artifacts are compiled with `--release 25`, so the class files
carry major version 69 and a Java 21 runtime rejects them with `UnsupportedClassVersionError`. Building the project
itself requires JDK 25–27 (`maven-enforcer` pins `[25,28)`); CI runs the full build on JDK 25 and the unit tests on
JDK 26 and 27.

**Spring Boot 4.1.x.** The starters resolve `org.springframework.boot:spring-boot:4.1.4`. Spring Boot 3.x is not
supported — 4.0 moved to Jackson 3 and Jakarta EE 11, so a 3.x application cannot consume these starters unchanged.

**PostgreSQL 15+.** Essentials supports the PostgreSQL majors the PostgreSQL community still patches
([versioning policy](https://www.postgresql.org/support/versioning/)): from 0.60.1 that is 15 and later, since 14
reaches end of life on 2026-11-12. The floor follows that schedule, so it moves to 16 after 15's end of life on
2027-11-11. An older server may still work, since the code paths kept for older servers have not been removed, but
it is untested and unsupported. CI runs PostgreSQL 18.

**Jackson.** From 0.60 Jackson 3 (`tools.jackson.core`) is the only supported major, matching what Spring Boot 4 ships;
Jackson 2 support (`types-jackson`/`immutable-jackson`) ended with 0.50. The persisted JSON format is unchanged — see
[Choosing the Jackson Major](#-choosing-the-jackson-major), including the two payload-class changes that bite silently
on the way in when upgrading from Jackson 2.

**Kotlin.** Kotlin artifacts are compiled with Kotlin 2.4 at language and API level 2.3, matching the Kotlin that
Spring Boot manages. The language level sets the emitted `@Metadata` binary version; the API level caps which stdlib
functions the bytecode calls, so the artifacts run on the `kotlin-stdlib` Spring Boot puts on the classpath.

### Migration Note

> [Cloud Create](https://github.com/cloudcreate-dk) originally developed the [Essentials project](https://github.com/cloudcreate-dk/essentials-project).
> As of May 8th 2025, [Trustworks](https://www.trustworks.dk) has assumed responsibility for further development.
>
> **Compatibility:** Trustworks' Essentials release version **0.40.24** remains API and functionally compatible with Cloud Create's version **0.40.24** (released May 5th 2025). Migration requires only updating module names and package references from `dk.cloudcreate` to `dk.trustworks`.

### Construction ergonomics — the 0.50 deprecations are removed in 0.60

0.50 replaced wide constructors and `Optional` constructor parameters with builders, cohesive parameter objects and
neutral defaults, and marked the old constructors `@Deprecated(forRemoval = true)`. **0.60 removes them.** Where an old
constructor was what its builder delegated to, it survives as package-private, so the builder is the only public way
in. Code that still calls one no longer compiles; the replacement for each is listed in
[docs/releases/MIGRATION-NEXT_MAJOR.md](docs/releases/MIGRATION-NEXT_MAJOR.md), and [docs/releases/MIGRATION-0.60.md](docs/releases/MIGRATION-0.60.md)
covers what else 0.60 changes.

The design rationale is in `docs/design/constructor-ergonomics-and-optional-policy.md`.

---

## Security

Several components allow customization of:
- Table names, column names, function names, index names (PostgreSQL)
- Collection names (MongoDB)
- Configuration values

Essentials applies naming convention validation as an initial defense layer. **However, this is NOT exhaustive protection against SQL/NoSQL injection.**

### ⚠️ Critical: SQL/NoSQL Injection Risk

> **Your Responsibility:** Users MUST sanitize and validate all:
> - API input parameters
> - SQL table/column/index names
> - MongoDB collection names
> - Configuration values derived from external sources

**Safe Pattern:**
```java
// ❌ DANGEROUS - user input enables injection
var tableName = userInput + "_events";

// ✅ SAFE - controlled, predefined names
var tableName = "order_events";

// ⚠️ VALIDATE if from config
PostgresqlUtil.checkIsValidTableOrColumnName(tableName);
MongoUtil.checkIsValidCollectionName(collectionName);
```

**Insufficient attention to these practices may leave your application vulnerable to attacks.**

### What Validation Does NOT Protect Against

#### PostgreSQL
- SQL injection via **values** (use parameterized queries)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- WHERE clauses and raw SQL strings

#### MongoDB
- NoSQL injection via **values** (use Spring Data MongoDB's type-safe query methods)
- Malicious input that passes naming conventions but exploits application logic
- Configuration loaded from untrusted external sources without additional validation
- Names that are technically valid but semantically dangerous
- Query operator injection (e.g., `$where`, `$regex`, `$ne`)

**Bottom line:** Validation is a defense layer, not a security guarantee. Always use hardcoded names or thoroughly validated configuration.

### Module-Specific Security Guidance

See individual module documentation for detailed security considerations:
- [Components README](components/README.md#security)
- [foundation-types](components/foundation-types/README.md)
- [postgresql-event-store](components/postgresql-event-store/README.md)
- [postgresql-distributed-fenced-lock](components/postgresql-distributed-fenced-lock/README.md)
- [postgresql-queue](components/postgresql-queue/README.md)
- [eventsourced-aggregates](components/eventsourced-aggregates/README.md)
- [kotlin-eventsourcing](components/kotlin-eventsourcing/README.md)
- [springdata-mongo-queue](components/springdata-mongo-queue/README.md)
- [springdata-mongo-distributed-fenced-lock](components/springdata-mongo-distributed-fenced-lock/README.md)

---

## Testing

### Run All Tests

```bash
# All unit tests
mvn test

# All unit + integration tests
mvn verify
```

### Run Specific Module Tests

```bash
# Single module
mvn test -pl <module-name> -am

# Example: types module
mvn test -pl types -am

# Integration tests for a module
mvn verify -pl <module-name> -am
```

### Build Commands

```bash
# Full build
mvn clean install

# Fast build (skip dependency check)
mvn clean install -DskipDependencyCheck=true

# Build specific module with dependencies
mvn clean install -pl components/postgresql-event-store -am

# Simulated release build (test-release profile)
mvn clean install -P test-release
```

### Test Requirements

- **PostgreSQL modules**: Requires Docker for TestContainers
- **MongoDB modules**: Requires Docker for TestContainers (replica set mode)

### Editing the LLM docs

`LLM/` is the only place the framework's LLM docs are edited. The Claude Code plugin in `essentials-plugin/` ships a
generated copy of them in `essentials-plugin/references/llm/`, with links that leave `LLM/` rewritten to GitHub URLs;
never edit that copy. CI fails a change whose copy is out of step with `LLM/`.

Once per clone, switch on the repository's git hooks (the devcontainer does this for you):

```bash
scripts/install-git-hooks.sh
```

The pre-commit hook then regenerates the copy and stages it with every commit that touches `LLM/`, and refuses a commit
that edits the copy directly. The installer adds a small `.git/hooks/pre-commit` and leaves any hook of that name it did
not write alone, so if you already have one it tells you and you merge the two by hand. On Windows, run it from Git
Bash.

Without the hook, run the sync yourself before committing and commit both directories:

```bash
scripts/sync-plugin-llm.sh
git add LLM essentials-plugin/references/llm
```

A change to the copy is a change to the plugin, and users receive a plugin change only with a new version, so
the same pull request moves `version` in `essentials-plugin/.claude-plugin/plugin.json`: the Essentials version the
plugin targets, with a `-N` suffix raised for a plugin-only release (`0.60.0` → `0.60.0-1`). CI fails a pull request
that changes `essentials-plugin/` without it.

---

## Resources

- **GitHub:** [https://github.com/trustworksdk/essentials-project](https://github.com/trustworksdk/essentials-project)
- **Concepts and glossary:** [docs/concepts.md](docs/concepts.md)
- **All documentation in `docs/`:** [docs/README.md](docs/README.md)
- **Troubleshooting (compiles, then fails at runtime):** [LLM/LLM-traps.md](LLM/LLM-traps.md)
- **Examples:** [examples/](examples/)
- **Components Documentation:** [components/README.md](components/README.md)
- **LLM Reference:** [LLM/LLM.md](LLM/LLM.md)
- **Each module contains detailed README.md** with usage examples
