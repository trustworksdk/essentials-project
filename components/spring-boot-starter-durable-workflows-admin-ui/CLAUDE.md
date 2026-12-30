# spring-boot-starter-durable-workflows-admin-ui

The *Workflows* view of the Essentials admin console, for the durable workflows admin API served by
`spring-boot-starter-durable-workflows-admin`. **Not released:** `skipPublishing`, maintainer decision QP-0ce9f12906.
Never edit `spring-boot-starter-admin-ui` for workflow work; this module plugs into its extension point. Thymeleaf and
vanilla JS only: no npm, bundler or framework. Design entries G130-G133 in `docs/design/durable-workflows.md`.

## How it plugs into the console

Through the console's generic extension point (`ContributedAdminView`; consumer docs: `LLM/LLM-admin-api.md`,
"Admin UI: contributed views"). The console's controller and template are used exactly as published; this module has
neither.

- `WorkflowsAdminView` is the `ContributedAdminView`: id `workflows`, nav label *Workflows*, required role
  `essentials_workflow_reader`, capability `write` = `essentials_workflow_writer` (`essentials_admin` holds both),
  assets `/essentials-admin/contrib/workflows/workflows.js` and `.css`.
- `DurableWorkflowsAdminUiAutoConfiguration` runs after `DurableWorkflowsAdminAutoConfiguration` and
  `EssentialsAdminUiAutoConfiguration` and registers the bean only when both `DurableWorkflowsController` and the
  console's `ContributedAdminViews` are beans. So the console's switches (`essentials.admin-ui.enabled`,
  `essentials.admin-api.enabled`) apply, and `ContributedAdminViews` validates the view at startup.
- `static/essentials-admin/contrib/workflows/workflows.js` calls `EssentialsAdmin.registerView('workflows', ...)` and
  uses only the helpers destructured from `window.EssentialsAdmin` (`api`, `esc`, `card`, `table`, `tile`, `badge`,
  `errorState`, `openDialog`, ...). Never a console global, internal function or DOM id. Its listeners hang off
  `ctx.host` (bound once); state lives in one IIFE; it re-renders with `ctx.refresh()`; action buttons check
  `ctx.can('write')`. Its own ids are `wf*`, its attributes `data-wf-*`, its CSS classes `wf-*`.
- `workflows.css` scopes every rule to a `wf-*` class and uses only the console's design tokens, except for the
  pressed chip's white text (`#fff`) on the `--accent` fill. That is the same literal `admin.css` uses for text on a
  filled colour (`.btn-solid-danger`), because the console has no on-accent token; switch to one if `admin.css` gains it.

## The page

List (type, version, status chips, paging of 25; running counts per version with *Check upgrade* and *Upgrade all*, every registered version listed even at 0; the Type fields are dropdowns fed by those rows; the Version filter is disabled and cleared while Type is "any", since the API refuses a version without a type), detail of the clicked
instance (summary tiles, last error, actions, steps with their attempts and the current step marked, the timeline of
facts, effects and engine records in pages of 200, opening on the newest: `wf.timelineOffset`, null = last page; the Flow card draws from that page only), and a shadow form (type, version, optional workflow id for a live shadow, input,
stubs and signals as JSON, mode, clock start as a local date-time picker sent as an instant) showing outcome, replayed, unstubbed, the result (or its type when
redacted) and the trace, plus "Previewed the upgrade from version N" when `upgradeFromVersion` is set. A banner in an instance's detail shows its dead letters (`deadLetterBanner`, G155) with the action for its status (the list does not show them);
*Retry step now* is enabled for an open step or a pending timer. The detail also has *Shadow run…*, which fills that form for the instance
(newest registered version above its own, `LENIENT`) without running it. An `input` listener copies each edited field of the form into `wf.shadow` (`SHADOW_FIELDS`), so a re-render keeps it. *Check upgrade*
is the read-only dry run of *Upgrade all* (`GET …/upgrade-check`, reader role only, so not gated on `write`): asks for
the target version, then lists would upgrade / would be refused (with reasons) / retry later (each a scrolling, collapsible list with its count, so a hundred ids keep the buttons on screen) and says
nothing changed. API examines one range of instances per request: `checkRange`/`upgradeRange` add up returned counts (never list lengths: lists hold first 100 ids of one range) and, while `continueAfter` is set, say more are left and offer *Continue checking*/*Continue upgrading*.
When a check has examined all, for a writer, with something to upgrade, its button is *Upgrade all…*, which opens the real (confirmed)
upgrade to the same version; *Continue upgrading* asks for no new typed confirmation. "?" buttons (`HELP` in `workflows.js`) open plain-language explanations of Check upgrade, Upgrade all, the shadow run
and its clock start. Every write is confirmed in the console dialog; terminate and upgrade-all require typing the
id or `type@version`. Writer buttons are disabled, with the role in the tooltip, without the `write` capability. For a
`DIVERGED` instance only Resume and Upgrade of the writer actions are enabled: the engine refuses or ignores the others. A
timeline payload shows only when the API returns one. Every API value goes through `esc` (or a helper that escapes).
The *Upgrades to* column of the per-version counts comes from `GET /workflows/upgrades`, fetched alongside the counts (its failure only drops the column, kept in `wf.upgrades`); each `data-wf-upgrade-info` button opens a read-only popup of the registered `WorkflowUpgrade` (renames, drops, payload conversions), and the Check upgrade / Upgrade all dialogs name the upgrade(s) registered from the version.

## Tests

No Docker.

| Test | Gates |
|---|---|
| `WorkflowsUiContractParityTest` | Every operation (method and path) `workflows.js` calls is in the OpenAPI fragment and vice versa (13 operations; paths must appear literally in `api(...)` calls, the method as `method: '...'` in the call's options, GET without one), and every query parameter name a call sends is an `in: query` parameter of its operation, and every `required: true` query parameter of a called operation is sent by the call; every name it takes from `window.EssentialsAdmin` is exported there by `admin.js`; no console internals; every element `workflows.js` renders with a `data-wf-*` click hook is a `<button>` (keyboard reachable); the condition each action button of the detail is enabled under; the Version filter needs a type; every field of the shadow form is kept in `wf.shadow` as it is edited; the detail pages its timeline |
| `WorkflowsAdminViewRenderTest` | The console's real `index.html` renders the nav entry, section, stylesheet and script for a reader (and `data-granted="write"` for a writer or admin), and none of it for a viewer with only the writer or payload role, or none |
| `DurableWorkflowsAdminUiAutoConfigurationTest` | The view bean exists only with the workflows API and the console; `ContributedAdminViews` accepts it; the console's controller is not replaced; both switches; assets packaged; registration |

## Folding into `spring-boot-starter-admin-ui` (the release that ships durable workflows)

Either keep it a contributed view (move `WorkflowsAdminView`, its auto-configuration and the `contrib/workflows/`
assets into the console module as they are) or turn it into a built-in view (body of `workflows.js` into `admin.js`
with the `EssentialsAdmin.` helpers called directly, `workflows.css` into `admin.css`, a nav entry, section and role
flags in `index.html`/`AdminUiController`, the id in `ContributedAdminViews.BUILT_IN_VIEW_IDS`). Either way the
fragment paths join `AdminUiContractParityTest`; then delete this module and its `<module>` line in the root `pom.xml`.
