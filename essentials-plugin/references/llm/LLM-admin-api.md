# Admin API - LLM Reference

> Token-efficient reference for LLMs. For the contract and roadmap, see [docs/openapi/README.md](https://github.com/trustworksdk/essentials-project/blob/0.61.1/docs/openapi/README.md).

## Quick Facts
- **Base Package**: `dk.trustworks.essentials.components.adminapi.rest`
- **Purpose**: HTTP admin/monitoring API over the in-process `*Api` SPIs — replaced the removed Vaadin admin UI
- **Key Deps**: Spring WebMVC (provided), Spring Boot (provided), Jackson 3
- **Contract**: `components/admin-api-spec/openapi/essentials-admin-api.yaml` — 69 operations, generated code-first from the SPIs
- **No Node**: build and validation are JVM-only. The bundled default UI is Thymeleaf + vanilla JavaScript; any other UI consumes the same contract

```xml
<dependency>
    <groupId>dk.trustworks.essentials.components</groupId>
    <artifactId>spring-boot-starter-admin-api</artifactId>
</dependency>
```

**Dependencies from other modules**:
- `DBFencedLockApi`, `DurableQueuesApi`, `SchedulerApi`, `PostgresqlQueryStatisticsApi`, `PostgresqlTableStatisticsApi` from [foundation](./LLM-foundation.md)
- `EventStoreApi`, `CdcApi`, `PostgresqlEventStoreStatisticsApi` from [postgresql-event-store](./LLM-postgresql-event-store.md)
- `EventLogSubscriptionsApi` from [postgresql-event-log](./LLM-postgresql-event-log.md) (preview; declared by `spring-boot-starter-postgresql-event-log`)
- SPI beans are wired by [spring-boot-starter-modules](./LLM-spring-boot-starter-modules.md)

## TOC
- [Modules](#modules)
- [Endpoints](#endpoints)
- [Security](#security)
- [Configuration](#configuration)
- [Clients](#clients)
- [Admin UI: contributed views](#admin-ui-contributed-views)
- [Gotchas](#gotchas)

## Modules

| Module | Purpose |
|--------|---------|
| `admin-api-spec` | The OpenAPI contract + drift/compatibility/validation gates. Publishes the YAML as `:yaml:openapi` and on the jar classpath at `/openapi/essentials-admin-api.yaml` |
| `spring-boot-starter-admin-api` | Serves the contract over Spring WebMVC; auto-configured |
| `admin-api-client-java` | Java client generated from the contract (`java`/`native` library) |
| `spring-boot-starter-admin-ui` | Optional default UI — Thymeleaf shell, vanilla JavaScript, served at `/essentials/admin`. Calls the endpoints above from the browser |

## Endpoints

Mounted under `/api/essentials/admin/v1` (configurable). Contract paths are relative to that.

| Tag | Paths | Required roles |
|-----|-------|----------------|
| `fenced-locks` | `GET /fenced-locks`, `DELETE /fenced-locks/{lockName}` | `essentials_lock_reader` / `essentials_lock_writer` |
| `scheduler` | `GET /scheduler/pg-cron-jobs[/count]`, `.../{jobId}/run-details[/count]`, `GET /scheduler/executor-jobs[/count]` | `essentials_scheduler_reader` |
| `scheduler` | `POST /scheduler/jobs/{jobName}/run` — 404 for a job this application's scheduler did not register, 409 for an executor job when the request reached an instance not holding the scheduler lock | `essentials_scheduler_writer` |
| `postgresql-query-statistics` | `GET /postgresql/query-statistics/slowest?orderBy=TOTAL_TIME\|MEAN_TIME\|MAX_TIME\|CALLS\|BLOCKS_READ&limit=1..100`, `GET /postgresql/query-statistics/top-ten-slowest` | `essentials_postgresql_stats_reader` |
| `postgresql-table-statistics` | `GET /postgresql/table-statistics` — every Essentials table, grouped by section | `essentials_postgresql_stats_reader` |
| `durable-queues` | `GET /durable-queues`, message get/delete/resurrect/mark-as-dead-letter, per-queue messages, dead-letters, counts, statistics, purge | `essentials_queue_reader` / `essentials_queue_writer` |
| `event-store` | `GET /event-store/subscriptions`, `GET /event-store/subscriptions/statistics`, `GET /event-store/subscriptions/{subscriberId}/aggregate-types/{aggregateType}/statistics`, `GET /event-store/aggregate-types/{aggregateType}/highest-global-event-order`, `GET /event-store/aggregate-types/{aggregateType}/aggregates/{aggregateId}/events?limit=`, `GET /event-store/events/{eventId}`, `GET /event-store/events/{eventId}/causation-chain?maxDepth=`, `GET /event-store/events/{eventId}/caused-events`, `POST /event-store/subscriptions/{subscriberId}/aggregate-types/{aggregateType}/resume` | `essentials_subscription_reader` / `essentials_subscription_writer` (resume) |
| `event-log-subscriptions` | `GET /event-log/subscriptions?aggregateType=`, `GET .../subscriptions/{subscriber}/aggregate-types/{aggregateType}`, `GET .../parked-events`; `POST .../reset?resumeFrom=`, `POST .../parked-events/{globalOrder}/retry`, `POST .../parked-events/{globalOrder}/discard`, `POST .../parked-events/retry-all`, `POST .../parked-events/discard-all` (answer `ApiBulkParkedRequestResult`: `subscriptionFound`, `requested`, `nudgedLocally`), `DELETE .../instances/{instanceName}` — the new event store engine's subscriptions (preview), nine operations; a subscription row carries `retryingHeads`, `terminalHeads`, `oldestParkedAt`, `nextRetryAt`, `maxRetries`, `lastFailedAt`, a parked event `retries`, `nextRetryAt`, `terminal`, `lastFailedAt`; optional `instanceName` query parameter, omitted for an exclusive subscription; reset refuses (400) a view's subscription - use its `rebuild` -; 404 unless the application has an `EventLogSubscriptionsApi` bean ([LLM-postgresql-event-log.md](LLM-postgresql-event-log.md#admin)) | `essentials_subscription_reader` / `essentials_subscription_writer` |
| `cdc` | `GET /event-store/cdc/status` | `essentials_subscription_reader` |
| `shard-owned-queues` | `GET /shard-owned-queues`, per queue `status`, `statistics`, `dead-letter-messages`, `GET`/`DELETE .../messages/{messageId}`, `DELETE .../messages` (purge), message `retry`/`resurrect`/`mark-as-dead-letter`, `POST .../ordered-keys/{key}/resurrect`, `POST .../ordered-units/{unit}/release-kept` - the shard-owned queue engine | `essentials_queue_reader` / `essentials_queue_writer` |
| `aggregate-lifecycle` | `GET /aggregate-lifecycle/snapshot-policies`, `closing-books-policies`, per aggregate `snapshots`, per logical aggregate `closing-books-generations[/current]` | `essentials_subscription_reader` |
| `aggregate-lifecycle-statistics` | `GET /aggregate-lifecycle-statistics/snapshots`, `.../closing-books` | `essentials_subscription_reader` |
| `aggregate-archive` | `GET /aggregate-archive/aggregate-types/{aggregateType}/logical-aggregates/{logicalAggregateId}/archived-generations[/{generation}]` | `essentials_subscription_reader` |
| `aggregate-archive-statistics` | `GET /aggregate-archive-statistics` | `essentials_subscription_reader` |
| `event-store-statistics` | `GET /event-store/statistics/table-sizes`, `table-activity`, `table-cache-hit-ratio` — event-stream tables only; `postgresql-table-statistics` covers them and every other Essentials table | `essentials_postgresql_stats_reader` |

`essentials_admin` satisfies every operation. Each operation lists its roles in the contract under `x-required-roles`.

Responses: `200` plus `401`, `403`, `500` on every operation, `400` where there is a parameter or body to reject, `404` on the `Optional`-returning ones. Error bodies use the contract's `Error` schema.

## Security

The API authenticates nobody and depends on no security framework. Implement two SPIs:

| SPI | Answers | Used by |
|-----|---------|---------|
| `dk.trustworks.essentials.shared.security.EssentialsAuthenticatedUser` | Who is calling? | The adapter, to resolve the principal (`401` if unauthenticated) |
| `dk.trustworks.essentials.shared.security.EssentialsSecurityProvider` | May this principal do this? | The SPI beans, per operation, per role (`403` if denied) |

How the request was authenticated — session, bearer token, mTLS, gateway header — is entirely the host's business.

**Secure by default**: both SPIs default to their no-access implementations, so an application that implements neither exposes nothing. The starter logs a warning at startup while those defaults are in place, because the API includes destructive operations (purge a queue, delete a message, release a lock).

## Configuration

| Property | Default | Purpose |
|----------|---------|---------|
| `essentials.admin-api.enabled` | `true` | Set `false` to expose nothing |
| `essentials.admin-api.base-path` | `/api/essentials/admin/v1` | Relocate the mount point, e.g. behind a gateway prefix |

## Clients

The contract's server URL is relative, so the Java client must be told where the API is mounted:

```java
var apiClient = new ApiClient();
apiClient.updateBaseUri("https://host/api/essentials/admin/v1");
```

The `native` library generates no auth helpers by design, matching the contract — attach credentials via `ApiClient.setRequestInterceptor(...)`.

## Admin UI: contributed views

Another jar adds a view to the `spring-boot-starter-admin-ui` console by registering a
`dk.trustworks.essentials.components.boot.autoconfigure.admin.ui.ContributedAdminView` bean. Never replace
`AdminUiController`, include the console's template, or touch `admin.js` globals or DOM ids - those are internal.

| `ContributedAdminView` method | Meaning |
|---|---|
| `String id()` | `[a-z][a-zA-Z0-9-]{0,63}`, unique, not a built-in view id (`queues`, `locks`, ...) |
| `String navLabel()` | Nav text, rendered escaped |
| `Set<String> requiredRoles()` | Any one of them shows the view; `essentials_admin` always does. Not empty |
| `List<String> scriptUrls()` | At least one; each `/essentials-admin/contrib/<id>/...js`, loaded after `admin.js` |
| `default List<String> stylesheetUrls()` | Each `/essentials-admin/contrib/<id>/...css`, linked after `admin.css` |
| `default int order()` | Nav position under the *Extensions* group; ties by id |
| `default Map<String, Set<String>> capabilities()` | Named flags (e.g. `write`) granted by any of their roles; read in JS with `ctx.can(name)` |

Put the files in the contributing jar under `src/main/resources/static/essentials-admin/contrib/<id>/`. Every URL is
validated at startup: an absolute or protocol-relative URL, another view's folder, a query, a fragment or a `..`
segment fails the application context. A viewer without a required role gets no nav entry, no section and no
script or stylesheet. Role and capability flags are presentation only - the endpoints the view calls must authorize
every request themselves, like the admin API's `EssentialsSecurityProvider` check.

The script uses only `window.EssentialsAdmin` (stable, additive; `apiVersion: 1`):

```js
EssentialsAdmin.registerView('workflows', {
    title: 'Workflows',                     // page title, set as text
    subtitle: 'Running and stopped instances', // optional
    render: async (ctx) => {                 // on every show and Refresh; returns HTML for the view's section
        const rows = await EssentialsAdmin.api('/workflows');   // prefixed with the admin API base path
        return EssentialsAdmin.card('Instances', EssentialsAdmin.table(
            [{ label: 'Id' }], rows.map((r) => `<tr><td>${EssentialsAdmin.esc(r.id)}</td></tr>`)));
    }
});
```

`ctx` is `{ host, can(name), refresh() }`: `host` is the view's section element (attach delegated listeners to it
once; it survives re-renders). A throw from `render` (e.g. a non-2xx from `api()`, which rejects with
`{status, error, message}`) is shown with `errorState`. Exported helpers: `api`, `apiBasePath`, `esc`, `nil`, `num`,
`millis`, `ts`, `epoch`, `badge`, `bar`, `table`, `card`, `tile`, `loadingRows`, `errorState`,
`openDialog({title, body, confirmLabel, danger?, requireText?, onConfirm})`, `closeDialog`. Escape every API value
with `esc` before putting it into returned HTML; `card`/`table`/`badge` escape their titles and labels, not cell or body HTML.

## Gotchas

- **Adding an operation touches 3 places**: the `*Api` SPI, the `EssentialsAdminApiSpec` mapping table, and a controller. A conformance test fails until all three agree.
- **PostgreSQL-oriented**: the scheduler and statistics endpoints are backed by `pg_cron` and `pg_stat_statements`. The MongoDB starter wires no `*Api` beans, so there is no admin API surface there.
- **Event causation returns no payloads**: the aggregate-events and the three `/event-store/events/...` operations return `ApiCausationEvent`. Start from an aggregate (`.../aggregates/{aggregateId}/events`, the most recent `limit` events, default 100, at most 1000), pick an event, then walk; the aggregate id is converted with the type's configured id serializer. The `/events/...` operations return `ApiCausationEvent` (id, type, aggregate, order, timestamp, `causedByEventId`). `causation-chain` walks back through recorded causes (default 20, at most 100 steps). `caused-events` answers `409` until `essentials.eventstore.causation.index-enabled=true`. The console's *Event causation* page uses them, and a queue row whose `ApiQueuedMessage.referencedAggregateType` is set (an `EventProcessor` inbox message; `orderedMessageKey` is the aggregate id) links to it. See [event causation](./LLM-postgresql-event-store.md#event-causation)
- **Subscription statistics are per-instance, subscription rows are not**: `GET /event-store/subscriptions` reports resume points from the database, so it lists the subscriptions of every instance, while the two `.../statistics` operations are counted in memory by the instance that answers. A subscription running elsewhere has no statistics, and an exclusive subscription only handles events where it holds its fenced lock — read a zero counter together with `active`/`lock`, never as a stall. A zero counter can also mean a halted subscription: `stoppedByErrorPolicy` (on each `ApiSubscription` row) is `true` once the subscription's `SubscriptionErrorPolicy` stopped it after a handler failure (mode `STOP` or `RETRY_N_THEN_STOP`), and it then still reports `active: true`, so never read `active` alone as healthy. `POST .../aggregate-types/{aggregateType}/resume` resumes it at the failed event (`{"resumed": true}`) without a restart - fix the cause first, or it stops again. By default the subscription also resumes itself after a growing delay (`SubscriptionErrorPolicy.AutoResume`, 10 s doubling to 5 min), so a row that keeps showing `stoppedByErrorPolicy` is stuck on an event that needs a fix; the endpoint resumes at once and cancels the pending automatic resume; it acts on the answering instance only, so for an exclusive subscription send it to the lock holder - anywhere else it is a no-op answering `{"resumed": false}`, as for a subscription that is not stopped. `stoppedByErrorPolicy` is `null` when the subscription does not run in the instance that answers, and always `false` for an in-transaction subscription. The admin UI shows such a subscription with a "Stopped by error policy" badge in place of "Active", and a *Resume* button (needs `essentials_subscription_writer`). Turn collection off with `essentials.eventstore.subscription-manager.statistics.enabled=false`, and the endpoints answer empty/`404`.
- **Destructive operations are exposed**: `DELETE /durable-queues/queues/{queueName}/messages` purges a queue. Role enforcement is entirely your `EssentialsSecurityProvider` implementation.
- **`5xx` bodies carry no detail** — the cause is logged instead, so internal failures cannot leak schema names, SQL, or hostnames.
- **Path-major versioning**: breaking changes ship as `/api/essentials/admin/v2` served side-by-side; `v1` consumers and their generated clients keep working.
