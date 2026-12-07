# Essentials — Next Release (unreleased)

_Working draft. Collects every change since the last release tag, **`0.61.1`**, that a user of the framework,
the `essentials` plugin or the examples would notice. The version number is decided at release time; this file
then becomes `docs/releases/RELEASE-NOTES-<version>.md` (same structure as
[`RELEASE-NOTES-0.61.1.md`](RELEASE-NOTES-0.61.1.md)) and is reset to an empty skeleton._

_Add an entry in the same commit as the change. Cite the commit or PR. Write it for the person upgrading: what
changes for them, and what they must do, if anything. Purely internal refactors, test-only changes and CI
plumbing that no user sees go in §7 at most, as one line._

_A bug-fix entry also says how to observe the fix: the call, and what it returns, throws or logs before the fix
and after it. A project that worked around the bug can then check whether its workaround is still needed and
remove it, instead of keeping it because nobody can tell._

**So far:**

- Aggregate snapshots: `DelayedAddAndDeleteAggregateSnapshotDelegate` no longer runs blocking database work on the JDK common pool, and logs its failures (§3).

---

## Table of contents

1. [Breaking — what you MUST apply](#1-breaking--what-you-must-apply)
   - [1.1 ⚠️ Silent behaviour changes](#11-️-silent-behaviour-changes)
2. [New features](#2-new-features)
3. [Bug fixes](#3-bug-fixes)
4. [The `essentials` Claude Code plugin](#4-the-essentials-claude-code-plugin)
5. [Examples](#5-examples)
6. [Documentation](#6-documentation)
7. [Build and tooling](#7-build-and-tooling)

---

## 1. Breaking — what you MUST apply

None so far.

### 1.1 ⚠️ Silent behaviour changes

None so far.

---

## 2. New features

None so far.

---

## 3. Bug fixes

| Area | Fix | Commit |
|---|---|---|
| Aggregate snapshots (`eventsourced-aggregates`) | `DelayedAddAndDeleteAggregateSnapshotDelegate` ran its delayed `aggregateUpdated` and `deleteSnapshots` calls through `CompletableFuture.runAsync` with no executor. That put blocking database work on `ForkJoinPool.commonPool()`, which it shares with parallel streams and every other `runAsync` in the JVM, and any failure was silently dropped with the unobserved future. The work now runs on one virtual thread per operation, named `delayed-aggregate-snapshot`, with at most `availableProcessors - 1` (at least 1) running the delegate at once per instance, so a burst cannot take every database connection. There is no pool, so nothing needs shutting down and nothing stays running once the work is done. A failing operation, or one the executor rejects, is logged at ERROR. To observe it: before, a snapshot write that threw logged nothing and ran on a `ForkJoinPool.commonPool-worker-N` thread; now it logs `[<type>:<id>] Delayed aggregateUpdated failed` with the exception. New: `delegateTo(repository, executor)` and a matching constructor take your own `Executor`, which you own and shut down. Nothing to do on upgrade. | this change |

---

## 4. The `essentials` Claude Code plugin

0.61.1 shipped plugin `0.61.1`. Plugin releases that follow it are listed here, newest first;
the full entries are in [`essentials-plugin/CHANGELOG.md`](../essentials-plugin/CHANGELOG.md).

---

## 5. Examples

Not published; listed because they are the reference for how to use the framework.

---

## 6. Documentation

None so far.

---

## 7. Build and tooling

None so far.
