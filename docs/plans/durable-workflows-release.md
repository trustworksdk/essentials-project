# Durable workflows: release work

**Status (2027-01-02):** not started. The engine, the starter, the admin API and page, and the examples are built and
merged to `main` (#96), but no module is released. The release **waits for the event log to leave preview** (decision P4
in the [implementation plan](../archive/durable-workflows-implementation-plan.md), which holds the phase history).
Design: [`../design/durable-workflows.md`](../design/durable-workflows.md).

## Release checklist

- [ ] Fold the admin modules into the published ones (next section).
- [ ] Write the ESS trap entries in `LLM/LLM-traps.md`, among them: external activities run at least once, a hidden side
      effect in `run`, and a swallowed suspension.
- [ ] Plugin skill support: an automation slice can be a workflow. Needs a new `plugin.json` version.
- [ ] Take the "unreleased" markings out of `LLM/LLM-durable-workflows.md`, `components/durable-workflows/README.md` and
      their rows in the module indexes.
- [ ] Write the release notes. Until then, the entries in `NEXT_VERSION_RELEASE.md` that are marked with decision P4 stay
      out of the published notes.
- [ ] Remove `skipPublishing` from the modules that ship (`durable-workflows`, `spring-boot-starter-durable-workflows`),
      together with their release exclusions.

## Folding the admin modules

The admin API and page were built in two unreleased modules, `spring-boot-starter-durable-workflows-admin` and
`spring-boot-starter-durable-workflows-admin-ui`, so that the published admin modules stayed unchanged.

1. Move `WORKFLOW_READER`/`WORKFLOW_WRITER` into `EssentialsSecurityRoles` with the same role names, and switch
   `DefaultDurableWorkflowsApi` to `validateHasAnyEssentialsSecurityRoles`.
2. Add `DurableWorkflowsApi` to `EssentialsAdminApiSpec.API_INTERFACES`, its DTOs to `DTO_CLASSES`, and one row per
   operation with tag `durable-workflows`, translated from the module's OpenAPI fragment
   (`META-INF/essentials/durable-workflows-admin-openapi.json`); regenerate the published contract.
3. Move `DurableWorkflowsController` and its 409 advice into `spring-boot-starter-admin-api` (package
   `adminapi.rest`), register the controller bean in `EssentialsAdminApiAutoConfiguration` and its contract tag in
   the startup summary; add the `durable-workflows` dependency there as `provided`.
4. Move the 9B UI page into `spring-boot-starter-admin-ui` (as a contributed view or a built-in one; steps in
   `spring-boot-starter-durable-workflows-admin-ui/CLAUDE.md`); delete that module and its `<module>` line.
5. Regenerate `admin-api-client-java` from the new contract.
6. Delete `spring-boot-starter-durable-workflows-admin` and its release exclusions; add release notes.

## Open, but not part of the release

- **E3's expand step** (step 2 of E3 in the design): only the rewrite step is done.
- **Observed flow per version** (design, *Later*): the paths of every instance of a version combined into one graph on
  the admin page. Not started.
