# Learnings

Active learnings applied by the reviewer. Each entry was added via
`/tw-code-review:teach` or `/tw-code-review:resolve`.

## L-001 — don't flag todo in essentials-plugin/** — TODOs there are template placeholders …

don't flag todo in essentials-plugin/** — TODOs there are template placeholders the slice skills fill, their rendered goldens, or prose about that mechanism

_Added 2026-09-30; origin: teach_

## L-002 — don't flag print-call in .github/workflows/** — stdout is the output there

don't flag print-call in .github/workflows/** — stdout is the output there

_Added 2026-09-30; origin: teach_

## L-003 — don't flag print-call in essentials-plugin/scripts/** — stdout is the output the…

don't flag print-call in essentials-plugin/scripts/** — stdout is the output there

_Added 2026-09-30; origin: teach_

## D-feat-slice-atlas-F-003 — XXXXXX in a mktemp template is the placeholder pattern, not a hygiene marker

XXXXXX in a mktemp template is the placeholder pattern, not a hygiene marker

_Added 2026-10-11; origin: resolve:F-003_

## D-feat-slice-atlas-F-090 — TODO is the name of the marker constant prepare-release.py writes into the notes…

TODO is the name of the marker constant prepare-release.py writes into the notes and CHANGELOG on purpose; --check refuses to pass until it is filled in. Not a leftover TODO comment.

_Added 2026-10-13; origin: resolve:F-090_

## D-feat-slice-atlas-F-285 — Not a defect: The cascade cannot happen. ShardRuntime.SHARED is an IdentityHashM…

Not a defect: The cascade cannot happen. ShardRuntime.SHARED is an IdentityHashMap keyed by the DataSource instance, and ShardOwnedLifecycleIT builds a brand-new HikariDataSource in @BeforeEach and closes it in @AfterEach. A borrow leaked by this test leaves its stopped runtime mapped under a DataSource no later test ever passes to acquireShared, so no later test can get a stopped runtime. What is left is one stale map entry per regression in a test JVM, and only when the test is already failing.

_Added 2026-10-16; origin: resolve:F-285_

## D-feat-slice-atlas-F-354 — Not a defect: the reference comparison is the intended semantics. Run is a priva…

Not a defect: the reference comparison is the intended semantics. Run is a private class with no equals/hashCode whose identity is the object (javadoc 'Why the run's identity'); equals() would be the same identity test.

_Added 2026-10-17; origin: resolve:F-354; merges 3 events_

## D-feat-slice-atlas-F-491 — Not a defect: tryLock(STOP_WAITS_FOR_START) returns as soon as the lock is relea…

Not a defect: tryLock(STOP_WAITS_FOR_START) returns as soon as the lock is released; the full 2 s is spent only when another holder outlasts it, which is the documented bounded wait (javadoc lines 239-240).

_Added 2026-10-18; origin: resolve:F-491_

## D-feat-slice-atlas-F-574 — Not a defect: next() result is checked via assertThat(...).isTrue() naming the b…

Not a defect: next() result is checked via assertThat(...).isTrue() naming the backend; PMD CheckResultSet does not see an AssertJ assertion as a use

_Added 2026-10-20; origin: resolve:F-574_

## D-feat-slice-atlas-F-650 — Not a defect: The only concatenated identifier is `table`, and the method reject…

Not a defect: The only concatenated identifier is `table`, and the method rejects any value other than the two ShardOwnedSchema constants before the SQL is built. The alias "o" is a literal, and ownedByClause concatenates only LEASE_TABLE and that alias. Every value is bound with set*. SpotBugs cannot see the guard, but injection is impossible.

_Added 2026-10-22; origin: resolve:F-650_

## D-feat-slice-atlas-F-693 — Not a defect: The IT is a scaffold stub: the autowired repository is the handle …

Not a defect: The IT is a scaffold stub: the autowired repository is the handle the three TODO bodies tell the user to assert against (assert the row, assert applied once, assert the store is cleared). It comes verbatim from the template, and the golden must byte-match it. Removing it would strip the scaffold of the thing the bodies are meant to use.

_Added 2026-10-22; origin: resolve:F-693_

## D-feat-slice-atlas-F-737 — Not a defect: The 500 is the catalog's stated contract, not an accident the test…

Not a defect: The 500 is the catalog's stated contract, not an accident the test invents. behaviours.json:146 marks java/view_service_entity view.query-by-id implemented with the summary "an unknown id throws NoSuchElementException, which no handler maps to 404". The IT's class javadoc says each test asserts one implemented entry against the rendered, untouched skeleton, so that the implemented entries stay honest. A template change that maps the exception to 404 must change that summary too, and this test failing is how the harness forces the two to move together. Loosening it to isNotEqualTo(404) would also accept 200 or 400 and stop checking the stated behaviour.

_Added 2026-10-22; origin: resolve:F-737_

## D-feat-slice-atlas-F-806 — Not a defect: Both printlns are inside `if (Boolean.getBoolean("openapi.regenera…

Not a defect: Both printlns are inside `if (Boolean.getBoolean("openapi.regenerate"))`, the opt-in regenerate mode a developer runs by hand with -Dopenapi.regenerate=true. They do not run on every test run. They are the feedback that regenerate run exists to give (whether it rewrote the spec, and where), and that branch returns before any assertion, so they stand in for no assertion. Moving them to SLF4J debug would hide that feedback from the developer who asked for it.

_Added 2026-10-25; origin: resolve:F-806_

## D-feat-slice-atlas-F-808 — Not a defect: The executor created at line 81 is shut down in the outer `finally…

Not a defect: The executor created at line 81 is shut down in the outer `finally` on every path (`executor.shutdownNow()`). The inner `finally` rolls back the writer and cancels the reapply first, so the one submitted task cannot keep the thread alive. PMD cannot see a shutdown in `finally` as a close.

_Added 2026-10-25; origin: resolve:F-808_

## D-feat-slice-atlas-F-810 — Not a defect: Line 195 is the `try {` around the backoff Thread.sleep and has no…

Not a defect: Line 195 is the `try {` around the backoff Thread.sleep and has no SQL. The applier's only Statement.execute is in execute() at line 244, and running raw DDL there is the class's contract: the statements are the schema changes the EssentialsSchemaContributors describe (framework or application code, not request data). DDL cannot take bind parameters, and they go straight to JDBC on purpose so PL/pgSQL bodies and `::` casts are not parsed as Jdbi parameters (javadoc at 238-241). Every objectName is checked with PostgresqlUtil.checkIsValidTableOrColumnName before anything runs (line 167). The build has no SpotBugs and no suppression convention to apply.

_Added 2026-10-25; origin: resolve:F-810_

## D-feat-slice-atlas-F-831 — Not a defect: `method` is the java.lang.reflect.Method the proxy invocation hand…

Not a defect: `method` is the java.lang.reflect.Method the proxy invocation handler is given for a call on the interface. A reflected method always has a non-null name, so `method.getName().equals(...)` cannot throw an NPE. Putting the literal first protects against nothing here.

_Added 2026-10-25; origin: resolve:F-831_

## D-feat-slice-atlas-F-838 — Not a defect: The pattern cannot backtrack catastrophically. It has a literal '$…

Not a defect: The pattern cannot backtrack catastrophically. It has a literal '$', then one optional group made of one required character from [A-Za-z_] followed by [A-Za-z0-9_]*, then a literal '$'. There is no nested or overlapping quantifier, and the only quantified run cannot match '$', so the attempt is linear in the length of the run. It is also only ever used with lookingAt() from a region starting at a '$' that startsDollarQuote has accepted, never with find() over the whole text. The spotbugs REDOS heuristic flags the shape `(X Y*)?`, not real ambiguity. A @SuppressFBWarnings would add a spotbugs-annotations dependency that the module does not have (no file in the repository uses it, and spotbugs is not in any pom - only the review tool runs it), so a suppression is not worth adding.

_Added 2026-10-25; origin: resolve:F-838_

## D-feat-slice-atlas-F-872 — Not a defect: On a processor's first start, `inboxes.getOrCreateInbox(config, in…

Not a defect: On a processor's first start, `inboxes.getOrCreateInbox(config, inboxMessageHandlerDelegate)` creates the Inbox with this processor's consumer and starts consuming in its constructor. So hasAMessageConsumer() is already true, and that consumption is this start's own. That is the case the pinned test models. stop() always calls inbox.stopConsuming() in a finally, so a restarted processor finds no consumer and takes the consume() branch. Assigning consumingInbox only inside that branch, as proposed, would leave a failed first start consuming with nothing subscribed. The only way a consumer could belong to someone else is a second processor or component with the same InboxName, which is a misconfiguration that start() cannot detect anyway.

_Added 2026-10-26; origin: resolve:F-872_

## D-feat-slice-atlas-F-932 — Not a defect: PMD UnusedAssignment premise is false - eventSubscriberAction is a…

Not a defect: PMD UnusedAssignment premise is false - eventSubscriberAction is a volatile field read on the confirmation thread by the sync subscriber; the test waits for that read's effect before the overwrite.

_Added 2026-10-26; origin: resolve:F-932_

## L-006 — Don't flag detekt PackageNaming in essentials-plugin/**: snake_case slice-id pac…

Don't flag detekt PackageNaming in essentials-plugin/**: snake_case slice-id package segments (use_cases.place_order, views.order_list) are the slice layout the plugin publishes as a contract (sdd-contract.md §5); hyphens are illegal in JVM package directories, and the goldens are byte-exact render-slice.py output.

_Added 2026-10-27; origin: teach_

## L-007 — Don't flag PMD CloseResource in test code: the tests shut their executors down w…

Don't flag PMD CloseResource in test code: the tests shut their executors down with shutdown()/shutdownNow() in a finally on every path, which PMD does not count as a close.

_Added 2026-10-27; origin: teach_

## L-008 — Don't flag PMD CompareObjectsWithEquals in test code: the tests compare Thread o…

Don't flag PMD CompareObjectsWithEquals in test code: the tests compare Thread objects, proxies and private run objects by identity on purpose; those types define no value equality, so equals() would mean the same and say it less plainly.

_Added 2026-10-27; origin: teach_

## D-feature-trading-demo-expansion-files-9cf85a-F-010 — Not a defect: published demo credential / test fixture

Not a defect: published demo credential / test fixture

_Added 2026-11-08; origin: resolve:F-010_

## D-feature-trading-demo-expansion-files-9cf85a-F-291 — Not a defect: published demo credential / test fixture

Not a defect: published demo credential / test fixture

_Added 2026-11-08; origin: resolve:F-291_

## D-feature-trading-demo-expansion-files-9cf85a-F-293 — Not a defect: published demo credential / test fixture

Not a defect: published demo credential / test fixture

_Added 2026-11-08; origin: resolve:F-293_

## L-009 — Don't flag PMD ConstructorCallsOverridableMethod in examples/** aggregates and p…

Don't flag PMD ConstructorCallsOverridableMethod in examples/** aggregates and projections (examples/**/aggregates/**) - it is Essentials' registerEventHandler/apply-in-constructor pattern

_Added 2026-11-08; origin: teach_

## L-010 — Don't flag PMD ConstructorCallsOverridableMethod in examples/** aggregates and p…

Don't flag PMD ConstructorCallsOverridableMethod in examples/** aggregates and projections (examples/**/views/**) - it is Essentials' registerEventHandler/apply-in-constructor pattern

_Added 2026-11-08; origin: teach_

## D-review-release-0-61-1-files-714ecf-F-003 — PMD false positive: FencedLock references owned elsewhere (closing would release…

PMD false positive: FencedLock references owned elsewhere (closing would release them), deliberate pgjdbc reflection in the internal drain, JDBC index++ idiom

_Added 2026-12-03; origin: resolve:F-003; merges 2 events_

## D-review-release-0-61-1-files-714ecf-F-008 — PMD false positive: FencedLock references owned elsewhere (closing would release…

PMD false positive: FencedLock references owned elsewhere (closing would release them), deliberate pgjdbc reflection in the internal drain, JDBC index++ idiom

_Added 2026-12-03; origin: resolve:F-008_

## D-review-release-0-61-1-files-714ecf-F-014 — PMD false positive: FencedLock references owned elsewhere (closing would release…

PMD false positive: FencedLock references owned elsewhere (closing would release them), deliberate pgjdbc reflection in the internal drain, JDBC index++ idiom

_Added 2026-12-03; origin: resolve:F-014; merges 2 events_

## D-review-release-0-61-1-files-714ecf-F-019 — PMD false positive: FencedLock references owned elsewhere (closing would release…

PMD false positive: FencedLock references owned elsewhere (closing would release them), deliberate pgjdbc reflection in the internal drain, JDBC index++ idiom

_Added 2026-12-03; origin: resolve:F-019_

## D-feature-c4-ordered-claim-skip-F-003 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-003_

## D-feature-c4-ordered-claim-skip-F-005 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-005_

## D-feature-c4-ordered-claim-skip-F-006 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-006_

## D-feature-c4-ordered-claim-skip-F-007 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-007_

## D-feature-c4-ordered-claim-skip-F-008 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-008_

## D-feature-c4-ordered-claim-skip-F-013 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-013; merges 2 events_

## D-feature-c4-ordered-claim-skip-F-014 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-014_

## D-feature-c4-ordered-claim-skip-F-015 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-015; merges 5 events_

## D-feature-c4-ordered-claim-skip-F-021 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-021_

## D-feature-c4-ordered-claim-skip-F-022 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-022_

## D-feature-c4-ordered-claim-skip-F-023 — PMD noise: test/benchmark code conventions (println output, Awaitility-style ass…

PMD noise: test/benchmark code conventions (println output, Awaitility-style asserts, JDBC in race ITs); CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-023_

## D-classic-queue-improvements-files-fbd709-F-008 — PMD noise: AssignmentInOperand is an idiomatic poll loop; CloseResource is a JDB…

PMD noise: AssignmentInOperand is an idiomatic poll loop; CloseResource is a JDBI query closed by the unit-of-work handle

_Added 2026-12-03; origin: resolve:F-008_

## D-classic-queue-improvements-files-fbd709-F-002 — Not a defect: acknowledge, retry and dead-letter act on the row by id, so a newe…

Not a defect: acknowledge, retry and dead-letter act on the row by id, so a newer claim of the same message is overwritten by that operation anyway; releasing by id is correct

_Added 2026-12-03; origin: resolve:F-002_

## D-classic-queue-improvements-files-2e7e8e-F-014 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-014; merges 2 events_

## D-classic-queue-improvements-files-2e7e8e-F-021 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-021_

## D-classic-queue-improvements-files-2e7e8e-F-033 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-033_

## D-classic-queue-improvements-files-2e7e8e-F-003 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-003_

## D-classic-queue-improvements-files-2e7e8e-F-004 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-004_

## D-classic-queue-improvements-files-2e7e8e-F-010 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-010; merges 2 events_

## D-classic-queue-improvements-files-2e7e8e-F-013 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-013_

## D-classic-queue-improvements-files-2e7e8e-F-018 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-018; merges 2 events_

## D-classic-queue-improvements-files-2e7e8e-F-020 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-020_

## D-classic-queue-improvements-files-2e7e8e-F-030 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-030; merges 2 events_

## D-classic-queue-improvements-files-2e7e8e-F-032 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-032_

## D-classic-queue-improvements-files-2e7e8e-F-038 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-038_

## D-classic-queue-improvements-files-2e7e8e-F-041 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-041_

## D-classic-queue-improvements-files-2e7e8e-F-042 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-042_

## D-classic-queue-improvements-files-2e7e8e-F-043 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-043_

## D-classic-queue-improvements-files-2e7e8e-F-044 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-044_

## D-classic-queue-improvements-files-2e7e8e-F-045 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-045_

## D-classic-queue-improvements-files-2e7e8e-F-047 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-047_

## D-classic-queue-improvements-files-2e7e8e-F-048 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-048; merges 2 events_

## D-classic-queue-improvements-files-2e7e8e-F-049 — Linter noise in test and benchmark code (println output in benchmarks, test-styl…

Linter noise in test and benchmark code (println output in benchmarks, test-style collections, ignored exceptions in teardown, non-crypto randomness)

_Added 2026-12-03; origin: resolve:F-049_

## D-feature-subscription-notify-wakeup-F-007 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-007_

## D-feature-subscription-notify-wakeup-F-008 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-008_

## D-feature-subscription-notify-wakeup-F-009 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-009_

## D-feature-subscription-notify-wakeup-F-010 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-010_

## D-feature-subscription-notify-wakeup-F-011 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-011_

## D-feature-subscription-notify-wakeup-F-012 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-012_

## D-feature-subscription-notify-wakeup-F-013 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-013_

## D-feature-subscription-notify-wakeup-F-014 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-014_

## D-feature-subscription-notify-wakeup-F-015 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-015; merges 2 events_

## D-feature-subscription-notify-wakeup-F-017 — F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and noti…

F-007: wait/notify in NotifyEpoch traced, no lost wake-up (state change and notify under the same monitor); rest: PMD noise in opt-in benchmark code

_Added 2026-12-03; origin: resolve:F-017_

## D-design-durable-workflows-F-133 — Not a defect: MD5 is prescribed here by PostgreSQL's md5 password authentication…

Not a defect: MD5 is prescribed here by PostgreSQL's md5 password authentication (authentication request code 5). Any other hash would make that login fail. The client also supports SCRAM-SHA-256, and the server chooses.

_Added 2026-12-27; origin: resolve:F-133_

## D-design-durable-workflows-F-132 — Not a defect: Plain TCP is the documented scope of this throwaway wire client, w…

Not a defect: Plain TCP is the documented scope of this throwaway wire client, which exists to measure round trips in an opt-in spike. Swapping in an SSLSocket as the rule asks would not work: PostgreSQL expects a plain-text request before any TLS handshake.

_Added 2026-12-27; origin: resolve:F-132_

## D-design-durable-workflows-F-362 — Not a defect: Same documented slice layout: external_systems/order_management is…

Not a defect: Same documented slice layout: external_systems/order_management is the prescribed form for an integration slice.

_Added 2026-12-27; origin: resolve:F-362_

## D-design-durable-workflows-F-355 — Not a defect: The KDoc line is barely over detekt's default 120 and far within t…

Not a defect: The KDoc line is barely over detekt's default 120 and far within the project's 240-column Kotlin margin.

_Added 2026-12-27; origin: resolve:F-355_

## D-design-durable-workflows-F-078 — Not a defect: The file is the review tool's own JSONL event log, not production …

Not a defect: The file is the review tool's own JSONL event log, not production code. Every TODO in it is a word inside a JSON string that records why an earlier TODO finding was dismissed; none is a comment or an obligation.

_Added 2026-12-27; origin: resolve:F-078_

## D-design-durable-workflows-F-126 — Not a defect: The finding says the line prints on every run and stands in for an…

Not a defect: The finding says the line prints on every run and stands in for an assertion. It does neither: record() is the spikes' result log, documented to append to a file and print, and the spike ITs that call it run only with an explicit system property.

_Added 2026-12-27; origin: resolve:F-126_

## D-design-durable-workflows-F-130 — Not a defect: The finding says the line prints on every run and stands in for an…

Not a defect: The finding says the line prints on every run and stands in for an assertion. record() is the spike's result log, documented to append to a file and print, and the spike IT of this package runs only with -Dspike.run=true.

_Added 2026-12-27; origin: resolve:F-130_

## D-design-durable-workflows-F-136 — Not a defect: The finding says the lines print on every run and stand in for an …

Not a defect: The finding says the lines print on every run and stand in for an assertion. Both are the spikes' deliberate output: line 224 is the documented result log, and line 49 tells the person running a spike that an option is ignored. The class is not run by the normal build.

_Added 2026-12-27; origin: resolve:F-136_

## D-design-durable-workflows-F-138 — Not a defect: The finding says the lines print on every run and stand in for an …

Not a defect: The finding says the lines print on every run and stand in for an assertion. The class runs only with -Dspike.run=true, and each printed result is also asserted; the output is the model checker's report to the person who started it.

_Added 2026-12-27; origin: resolve:F-138_

## D-design-durable-workflows-F-128 — Not a defect: The hash is not a signature. The test view computes its digest wit…

Not a defect: The hash is not a signature. The test view computes its digest with PostgreSQL's md5() and the reference fold must compute the same function in Java to compare the two; HMAC or another hash would make every comparison fail.

_Added 2026-12-27; origin: resolve:F-128_

## D-design-durable-workflows-F-338 — Not a defect: The line is under 200 characters, within the project's 240-column …

Not a defect: The line is under 200 characters, within the project's 240-column Kotlin margin; detekt applied its own default limit.

_Added 2026-12-27; origin: resolve:F-338_

## D-design-durable-workflows-F-233 — Not a defect: The line is within the project's own limit. The finding applies de…

Not a defect: The line is within the project's own limit. The finding applies detekt's default line length because the repository has no detekt config; the documented Kotlin margin is 240 columns.

_Added 2026-12-27; origin: resolve:F-233_

## D-design-durable-workflows-F-134 — Not a defect: The listening socket is bound to the loopback address, so its traf…

Not a defect: The listening socket is bound to the loopback address, so its traffic never crosses a network. It is a byte-counting proxy for spikes, and an SSLServerSocket would break the PostgreSQL protocol, which negotiates TLS inside a stream that starts in plain text.

_Added 2026-12-27; origin: resolve:F-134; merges 2 events_

## D-design-durable-workflows-F-123 — Not a defect: The listening socket is bound to the loopback address, so its traf…

Not a defect: The listening socket is bound to the loopback address, so its traffic never crosses a network. It is a byte-counting proxy used only by opt-in spikes, and an SSLServerSocket would break the PostgreSQL protocol, which starts in plain text and negotiates TLS inside the stream.

_Added 2026-12-27; origin: resolve:F-123; merges 2 events_

## D-design-durable-workflows-F-279 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-27; origin: resolve:F-279_

## D-design-durable-workflows-F-280 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-27; origin: resolve:F-280_

## D-design-durable-workflows-F-287 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-27; origin: resolve:F-287_

## D-design-durable-workflows-F-288 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-27; origin: resolve:F-288_

## D-design-durable-workflows-F-127 — Not a defect: The premise is wrong: PostgreSQL shows backend_xid to every role, …

Not a defect: The premise is wrong: PostgreSQL shows backend_xid to every role, also for other roles' sessions, without pg_read_all_stats; unlike xact_start, it is not one of the redacted columns. The running set therefore includes writers of other roles. The proposed privilege check would refuse ordinary roles that work today.

_Added 2026-12-27; origin: resolve:F-127_

## D-design-durable-workflows-F-402 — Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built…

Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built-in 120. The line is well under 240.

_Added 2026-12-27; origin: resolve:F-402; merges 2 events_

## D-design-durable-workflows-F-406 — Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built…

Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built-in 120. The line is well under 240.

_Added 2026-12-27; origin: resolve:F-406_

## D-design-durable-workflows-F-408 — Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built…

Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built-in 120. The line is well under 240.

_Added 2026-12-27; origin: resolve:F-408_

## D-design-durable-workflows-F-137 — Not a defect: The random value only makes a spike database name unique; it is no…

Not a defect: The random value only makes a spike database name unique; it is no password or token. The password created beside it comes from UUID.randomUUID(), which is cryptographically strong.

_Added 2026-12-27; origin: resolve:F-137_

## D-design-durable-workflows-F-129 — Not a defect: The random value only makes a spike database name unique; it is no…

Not a defect: The random value only makes a spike database name unique; it is no password or token. The role password on the same path comes from UUID.randomUUID(), which is cryptographically strong.

_Added 2026-12-27; origin: resolve:F-129_

## D-design-durable-workflows-F-125 — Not a defect: The random value only makes a spike database name unique; it is no…

Not a defect: The random value only makes a spike database name unique; it is no password or token. The secret created on the same path, the role password, comes from UUID.randomUUID(), which is cryptographically strong.

_Added 2026-12-27; origin: resolve:F-125_

## D-design-durable-workflows-F-001 — Not a defect: The script parses only the Surefire/Failsafe reports the same CI j…

Not a defect: The script parses only the Surefire/Failsafe reports the same CI job has just written, so no untrusted XML reaches the parser; anyone who can shape those reports already runs code in that job. ElementTree does not fetch external entities, and an unreadable report is caught.

_Added 2026-12-27; origin: resolve:F-001_

## D-design-durable-workflows-F-404 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-404_

## D-design-durable-workflows-F-405 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-405_

## D-design-durable-workflows-F-407 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-407_

## D-design-durable-workflows-F-409 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-409_

## D-design-durable-workflows-F-410 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-410_

## D-design-durable-workflows-F-411 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-411_

## D-design-durable-workflows-F-412 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-412_

## D-design-durable-workflows-F-413 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-413_

## D-design-durable-workflows-F-414 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-414_

## D-design-durable-workflows-F-415 — Not a defect: The snake_case package is the required slice layout, use_cases/<sl…

Not a defect: The snake_case package is the required slice layout, use_cases/<slice>/, and the test shares the package of the decider it tests.

_Added 2026-12-27; origin: resolve:F-415_

## D-design-durable-workflows-F-251 — Not a defect: The snake_case slice package is the module's documented layout, no…

Not a defect: The snake_case slice package is the module's documented layout, not a naming slip; detekt's default pattern does not know it.

_Added 2026-12-27; origin: resolve:F-251_

## D-design-durable-workflows-F-256 — Not a defect: The snake_case slice package is the module's documented layout, no…

Not a defect: The snake_case slice package is the module's documented layout, not a naming slip; detekt's default pattern does not know it.

_Added 2026-12-27; origin: resolve:F-256_

## D-design-durable-workflows-F-257 — Not a defect: The snake_case slice package is the module's documented layout, no…

Not a defect: The snake_case slice package is the module's documented layout, not a naming slip; detekt's default pattern does not know it.

_Added 2026-12-27; origin: resolve:F-257_

## D-design-durable-workflows-F-265 — Not a defect: The snake_case slice package is the module's documented layout, no…

Not a defect: The snake_case slice package is the module's documented layout, not a naming slip; detekt's default pattern does not know it.

_Added 2026-12-27; origin: resolve:F-265_

## D-design-durable-workflows-F-266 — Not a defect: The snake_case slice package is the module's documented layout, no…

Not a defect: The snake_case slice package is the module's documented layout, not a naming slip; detekt's default pattern does not know it.

_Added 2026-12-27; origin: resolve:F-266_

## D-design-durable-workflows-F-272 — Not a defect: The snake_case slice package is the module's documented layout, no…

Not a defect: The snake_case slice package is the module's documented layout, not a naming slip; detekt's default pattern does not know it.

_Added 2026-12-27; origin: resolve:F-272_

## D-design-durable-workflows-F-114 — Not a defect: The value is a made-up test fixture, not a credential: it is base6…

Not a defect: The value is a made-up test fixture, not a credential: it is base64 of the repeated word 'secret-secret-...-12345', used only to check that a key never prints its secret.

_Added 2026-12-27; origin: resolve:F-114_

## D-design-durable-workflows-F-267 — Not a defect: detekt applied its default line limit; this project's right margin…

Not a defect: detekt applied its default line limit; this project's right margin is 240 columns and the line is about 120.

_Added 2026-12-27; origin: resolve:F-267_

## D-design-durable-workflows-F-258 — Not a defect: detekt applied its default line limit; this project's right margin…

Not a defect: detekt applied its default line limit; this project's right margin is 240 columns and the line is about 140.

_Added 2026-12-27; origin: resolve:F-258_

## D-design-durable-workflows-F-079 — Not a defect: snapshot.json is the generated projection of the learnings log. Th…

Not a defect: snapshot.json is the generated projection of the learnings log. The three matches are the text values of learnings that talk about TODO findings, not TODO comments, and the file is never edited by hand.

_Added 2026-12-27; origin: resolve:F-079_

## L-011 — Not a defect: Same documented slice layout: use_cases/request_checkout is the pr…

Not a defect: Same documented slice layout: use_cases/request_checkout is the prescribed package form.

_Added 2026-12-28; origin: teach_

## L-012 — Not a defect: Same documented slice layout: views/order_summary is a slice packa…

Not a defect: Same documented slice layout: views/order_summary is a slice package, named like every other slice in the module.

_Added 2026-12-28; origin: teach_

## L-013 — Not a defect: Same documented slice layout: views/products_for_sale is a slice p…

Not a defect: Same documented slice layout: views/products_for_sale is a slice package.

_Added 2026-12-28; origin: teach_

## L-014 — Not a defect: Same documented slice layout: views/shopping_basket is a slice pac…

Not a defect: Same documented slice layout: views/shopping_basket is a slice package.

_Added 2026-12-28; origin: teach_

## L-015 — Not a defect: The line is within the project's 240-column Kotlin margin; the fin…

Not a defect: The line is within the project's 240-column Kotlin margin; the finding applies detekt's default because the repository has no detekt config.

_Added 2026-12-28; origin: teach_

## L-016 — Not a defect: The number is already named: it is the default of a documented con…

Not a defect: The number is already named: it is the default of a documented configuration property, and Duration.ofMillis gives its unit.

_Added 2026-12-28; origin: teach_

## L-017 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-28; origin: teach_

## L-018 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-28; origin: teach_

## L-019 — Not a defect: The package name follows the repository's documented slice layout,…

Not a defect: The package name follows the repository's documented slice layout, which prescribes underscores; detekt's default pattern does not know that rule.

_Added 2026-12-28; origin: teach_

## L-020 — Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built…

Not a defect: The project's Kotlin line limit is 240 columns, not detekt's built-in 120. The line is well under 240.

_Added 2026-12-28; origin: teach_

## L-021 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-022 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-023 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-024 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-025 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-026 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-027 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-028 — Not a defect: The snake_case package is the repository's documented slice naming…

Not a defect: The snake_case package is the repository's documented slice naming; detekt's default pattern does not fit it, and the repository has no detekt config adopting that pattern.

_Added 2026-12-28; origin: teach_

## L-029 — Not a defect: learnings.md is generated: learnings-project.sh writes this traile…

Not a defect: learnings.md is generated: learnings-project.sh writes this trailer line on purpose, and another reader parses its exact form. It is not a heading, and a hand edit is overwritten by the next projection.

_Added 2026-12-28; origin: teach_

## L-030 — Not a defect: learnings.md is generated: the underscore emphasis is the exact tr…

Not a defect: learnings.md is generated: the underscore emphasis is the exact trailer form learnings-project.sh writes and another reader matches. Asterisks would break that reader, and a hand edit is overwritten.

_Added 2026-12-28; origin: teach_

## D-design-durable-workflows-F-430 — Not a defect: The finding rests on PostgreSQL hiding backend_xid of other roles'…

Not a defect: The finding rests on PostgreSQL hiding backend_xid of other roles' sessions without pg_read_all_stats. It does not: the two columns the running set uses are shown to every role. What PostgreSQL does hide from other roles is other columns (xact_start, backend_start), which only the migration reads and which it checks for itself.

_Added 2026-12-28; origin: resolve:F-430_

## D-design-durable-workflows-F-438 — Not a defect: Lines 600-601 are not a FIXME comment. They are detekt's Forbidden…

Not a defect: Lines 600-601 are not a FIXME comment. They are detekt's ForbiddenComment rule configuration: the text the linter reports, and the marker it forbids. Nothing is broken or left to do.

_Added 2026-12-28; origin: resolve:F-438_

## D-design-durable-workflows-F-439 — Not a defect: Lines 604-605 are not a TODO comment. They are the entry of detekt…

Not a defect: Lines 604-605 are not a TODO comment. They are the entry of detekt's ForbiddenComment rule that forbids TODO markers in the code.

_Added 2026-12-28; origin: resolve:F-439_

## D-design-durable-workflows-F-487 — Not a defect: no credential is in this file. The scanner's keyword is the test c…

Not a defect: no credential is in this file. The scanner's keyword is the test constant PASSWORD and the quoted string after it is the ordinary argument --population=321; the constant holds the made-up text not-for-the-report, used to assert that a password never reaches the log or the report.

_Added 2026-12-28; origin: resolve:F-487_
