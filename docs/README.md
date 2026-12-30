# Essentials documentation

Consumer-facing API docs are in [`../LLM/`](../LLM/LLM.md). This folder holds the longer design and reference
documents, release notes and migration guides.

- **[`design/`](design)** — documents that describe how a built framework feature works, and why. Where one of
  them disagrees with the code, the code is right; fix the document. The [Design](#design) table marks the ones
  about a preview, an unreleased module or work that is not started.
- **[`releases/`](releases)** — the release record: the working draft of the next release's notes, the notes of
  every released version, and the migration guides.
- **[`plans/`](plans/README.md)** — plans and improvement proposals that are not built yet, with an index of every
  open item.
- **[`archive/`](archive)** — plans that have been carried out, and historical records. Kept for the reasoning;
  not a description of the current code.
- The rest of this folder is reference material that is neither: the concepts page, the admin API contract, an
  explainer, and the devcontainer's AI tooling.

Elsewhere in the repository:

- [README.md](../README.md): what Essentials is, the modules, and the Quick Start.
- [LLM/LLM.md](../LLM/LLM.md): the module reference. It is written for AI coding agents, but is a compact,
  readable API guide for people too.
- [LLM/LLM-traps.md](../LLM/LLM-traps.md): troubleshooting. Things that compile, look right, and then fail at
  runtime, in production or during a replay.
- [components/README.md](../components/README.md): the event store, queues, locks and inbox/outbox, with
  worked examples.
- [examples/](../examples/): runnable demo applications.

## Start here

| Document | Covers |
|---|---|
| [concepts.md](concepts.md) | Concepts and glossary for newcomers to Essentials, CQRS and event sourcing |
| [event-sourcing-vs-crud/](event-sourcing-vs-crud/index.html) | Animated walkthrough of a CRUD webshop and an event-sourced one, side by side; `SCRIPT.md` is its text |

## Design

| Document | Covers |
|---|---|
| [cdc.md](design/cdc.md) | CDC EventStore: design and operations |
| [event-log.md](design/event-log.md) | The new event store engine (`postgresql-event-log`), its processors, starter and migration tool. **Preview**, off by default |
| [event-causation.md](design/event-causation.md) | Event causation (`causedByEventId`) end to end |
| [event-processor-specializations.md](design/event-processor-specializations.md) | `PartitionedEventProcessor` / `PartitionedViewEventProcessor` and the start-up refusal |
| [key-partitioned-event-processing.md](design/key-partitioned-event-processing.md) | Key-partitioned event processing on the shard-owned queue engine |
| [closing-books-business-day-boundary.md](design/closing-books-business-day-boundary.md) | Business-day closing-books boundary |
| [durable-queue-shard-owned.md](design/durable-queue-shard-owned.md) | The shard-owned PostgreSQL queue engine |
| [durable-queue-ordered-routing-design.md](design/durable-queue-ordered-routing-design.md) | The shard-owned engine's ordered lane |
| [durable-queue-measurements.md](design/durable-queue-measurements.md) | Current measurements of the queue engines |
| [durable-workflows.md](design/durable-workflows.md) | Durable workflows on the event log (`durable-workflows`). **Unreleased module** |
| [durable-workflows-e1-baseline-comparison.md](design/durable-workflows-e1-baseline-comparison.md) | The trade reconciliation import as a durable workflow (**unreleased module**) and built by hand from an aggregate and a durable queue |
| [durable-workflows-e3-webshop-comparison.md](design/durable-workflows-e3-webshop-comparison.md) | The webshop order flow as a durable workflow (**unreleased module**) and as event processors |
| [database-schema-harness.md](design/database-schema-harness.md) | The schema harness (`SchemaChange`, appliers, `essentials.schema.mode`) |
| [interceptor-operation-replacement.md](design/interceptor-operation-replacement.md) | How interceptors replace the input of the operation they intercept, per interceptor family |
| [scoped-values-migration.md](design/scoped-values-migration.md) | Moving the remaining `ThreadLocal`s to `ScopedValue`. **Plan, not started** |
| [constructor-ergonomics-and-optional-policy.md](design/constructor-ergonomics-and-optional-policy.md) | Construction ergonomics and the `Optional` policy |
| [slice-atlas-design.md](design/slice-atlas-design.md), [slice-enrich-design.md](design/slice-enrich-design.md) | Design rationale for the plugin's Slice Atlas and `/essentials:slice-enrich` |

## Releases

| Document | Covers |
|---|---|
| [NEXT_VERSION_RELEASE.md](releases/NEXT_VERSION_RELEASE.md) | Working draft of the next release's notes |
| [`RELEASE-NOTES-<version>.md`](releases) | Notes for each released version |
| [MIGRATION-0.60.md](releases/MIGRATION-0.60.md) | Upgrading to 0.60 |
| [MIGRATION-NEXT_MAJOR.md](releases/MIGRATION-NEXT_MAJOR.md) | Replacements for the constructors 0.50 deprecated and 0.60 removed |

## Other reference

| Document | Covers |
|---|---|
| [openapi/](openapi/README.md) | The admin API contract; `admin-ui-mockup/` is the admin UI's visual language |
| [ai-tooling.md](ai-tooling.md) | The devcontainer's optional AI-assist stack |
