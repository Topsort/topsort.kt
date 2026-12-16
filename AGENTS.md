# AGENTS.md — analytics.kotlin

Open-source Android SDK (`com.topsort:topsort-kt`) for the Topsort retail media platform.
Modules: `:TopsortAnalytics` (library), `:app` (sample).
See [CONTRIBUTING.md](CONTRIBUTING.md) for full setup, release process, and contribution guide.

## Development Environment

- **JDK 17 required** (Temurin). Later JDKs are **incompatible** — Groovy DSL fails with "Unsupported class file major version".
- Always prefix Gradle commands with:
  ```
  JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home
  ```
- Always use `./gradlew` (wrapper 9.6.0), never system Gradle.

## Essential Commands

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :TopsortAnalytics:test        # Unit tests
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew detekt                          # Static analysis
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :TopsortAnalytics:apiCheck     # Verify API compat
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home ./gradlew :TopsortAnalytics:apiDump      # Regenerate API dump
```

See CONTRIBUTING.md for kover, dokka, and connectedCheck commands.

## Architecture

Event pipeline:
```
Analytics.report*()
    │
    ▼
Cache (SharedPreferences)     ◄── persistent; one editor writes the body,
    │                             the counter and a pending id. A report
    │                             does not rewrite the id list
    ▼
WorkManager                   ◄── one unique delivery unit (KEEP), network-
    │                             constrained; drains the cache in requests of
    ▼                             up to 50 events per type
TopsortAnalyticsHttpService   ◄── POST /v2/events
```

A record is deleted only once a request carrying it has been answered, so anything still in the
cache is by definition undelivered. `Analytics.setup()` therefore enqueues `PendingEventSweepWorker`,
which enforces the capacity bound, prunes unreadable records, and enqueues delivery when anything is
left. The sweep runs on a WorkManager thread, never inline in `setup()`: reading the cache decrypts
every record and pruning writes synchronously.

The worker merges that pending buffer into the id list. If the pending value will not decrypt, the
list stays and the same editor writes a recovery mark. A later read that can enumerate the
preferences map rebuilds the list from the record bodies and clears the mark. A read that cannot
reads the ids newer than the list, one key at a time, discards a body that will not read, and sends
the rest.

One request carries many events, and the API rejects the whole request for one bad event. When the
400 lists the rejected events (`failures[].eventIndices`), only those are discarded: a record with
some events rejected is rewritten with the rest, and what is left is sent again at once. That is
safe because the engine answers a 400 before producing anything. A permanent 4xx that names no
event, or a 400 whose positions do not describe the body, is sent again one record at a time, and
only a record that still fails alone is discarded. 401 and 403 keep the records and mark the token
rejected. 408, 429, a 5xx and an exception while sending are retried, up to 5 attempts. Past that
the batch is deferred for 15 minutes and the run continues with the records behind it. The deferred
records stay cached.

Nothing is discarded for being old. Whether a late event still attributes depends on the
marketplace's attribution window, and whether it is still billable depends on the campaign's charge
type — a CPM impression is chargeable long after it can attribute — and both facts live server-side.
The client's only bound is `MAX_CACHED_RECORDS`: when the cache exceeds it the oldest records are
evicted, enforced off the enumeration the sweep already performs so it costs nothing extra. That is
a resource decision, which this side can make correctly, rather than a billing one, which it cannot.

The sweep also deletes a record whose event type cannot be determined — nothing knows which
endpoint it belongs to, so it can never be sent by anyone.

Delivery is one unique unit, never one unit per record and never a chain. Two units running at once
could both send a record, and the events API does not deduplicate by event id. A chain couples
unrelated runs: work appended after a terminal failure never runs, which used to silence an install
permanently after a single 4xx. Units queued per record by an older version hand over to the
delivery unit and send nothing themselves.

Package layout:
- `com.topsort.analytics.Analytics` — main singleton, implements `TopsortAnalytics` interface
- `com.topsort.analytics.UserIdentity` — sealed identity passed to `setup` (`UserIdentity.of(id)` → `Identified` / `Unidentified`)
- `com.topsort.analytics.EventDiscardListener` / `DiscardReason` — optional host callback for every undelivered event the SDK drops; `Cache.discard` is the single exit
- `com.topsort.analytics.model/` — event data models (Impression, Click, Purchase, Placement, Entity)
- `com.topsort.analytics.model.auctions/` — auction models (Auction, AuctionRequest/Response, AuctionError, ApiConstants)
- `com.topsort.analytics.banners/` — BannerView, BannerConfig (sealed), banner auction helpers
- `com.topsort.analytics.service/` — HTTP services (AuctionsHttpService interface, implementations)
- `com.topsort.analytics.core/` — HttpClient, JsonExtensions, RandomGenerator, EventTimestamp
- `com.topsort.analytics.worker/` — EventEmitterWorker (the single delivery unit), EventBatch (packing records into requests and splitting a batch by the positions a 400 rejects), PendingEventSweepWorker (recovery of undelivered events)

## SDK Design Principles

- **`internal` by default** — all new classes/functions must be `internal` unless explicitly part of the public API.
- **Binary compatibility enforced** — BCV tracks the public API in `TopsortAnalytics/api/TopsortAnalytics.api`. Run `apiCheck` before every PR. Run `apiDump` only after a deliberate public API decision. BCV does not self-register under AGP 9's built-in Kotlin; the tasks are hand-registered in `TopsortAnalytics/build.gradle`.
- **Minimal dependency footprint** — do not add dependencies without strong justification. Each dep is transitive to every consumer.
- **Manual JSON serialization** — use `org.json` + `JsonSerializable` interface. No reflection-based libraries (Gson, Moshi, kotlinx.serialization) to keep APK size small and avoid proguard complexity.
- **Factory companion objects** — deserialization via `fromJsonObject()` / `fromJsonArray()` on companion.
- **Sealed classes for closed hierarchies** — errors (`AuctionError`), configs (`BannerConfig`), enums where exhaustive matching matters.
- **Graceful degradation** — if `Analytics.setup()` not called, events are logged but not sent. Never crash the host app.
- **Thread safety** — coroutines for background work. `SharedPreferences.apply()` for writes that can happen on the caller's thread; `commit()` from worker threads, where losing the write would cost an event or duplicate one, and on the caller's thread only in `Cache.setup()` when a placeholder user id is minted.

## SDK Anti-patterns

- Do NOT add reflection-based serialization libraries (Gson, Moshi, kotlinx.serialization).
- Do NOT leak `Context` references — use `applicationContext` only, never Activity/Fragment context.
- Do NOT add heavyweight dependencies (OkHttp, Retrofit) — the SDK uses `HttpURLConnection` intentionally.
- Do NOT throw unchecked exceptions from public API — use sealed error types or nullable returns.
- Do NOT block the main thread — all network I/O goes through WorkManager/coroutines.
- Do NOT change the public API surface without updating `TopsortAnalytics/api/TopsortAnalytics.api` via `apiDump`.
- Do NOT hardcode API endpoints — use `ApiConstants`.

## Code Conventions

- Kotlin (AGP 9 built-in, currently 2.2.x — no standalone Kotlin Gradle plugin), Java 11 source/target, JVM toolchain 17 (build requires JDK 17, bytecode targets JVM 11).
- **Kotlin language/API level is pinned to 2.1** in `TopsortAnalytics/build.gradle` so the AAR emits 2.1.0 metadata whatever compiler AGP bundles. A Kotlin compiler reads metadata at most one minor version ahead of itself, and Sympla compiles with 2.1. `jvmDefault = ENABLE` is pinned alongside it to keep the interface ABI the 2.2 toolchain produces, and `kotlin-stdlib` is declared explicitly at the same floor so the POM's stdlib does not track AGP either. Do not raise any of these without checking what consumers compile with. Both are guarded: `CompiledMetadataVersionTest` asserts the metadata version on a compiled class, and `checkPomStdlib` (lint CI) asserts the stdlib the generated POM declares.
- Detekt enforces style (config: `detekt.yaml`). Run before pushing.
- RFC3339 timestamps via `SimpleDateFormat` (`eventNow()` helper in `EventTimestamp.kt`); no date library.
- `JsonSerializable` interface for all models that go over the wire.
- Null-safe JSON via extensions in `JsonExtensions.kt` (`getStringOrNull`, `getIntOrNull`, `getStringListOrNull`).
- Test naming: backtick descriptive names (`` `json click serialization`() ``) or snake_case.
- Test data builders: `TestObjects.kt` (unit) / `TestObjectsAndroid.kt` (instrumented).
- Test frameworks: JUnit 4 + AssertJ assertions + MockK mocking + kotlinx-coroutines-test.
- Service mocking: `TopsortAuctionsHttpService.setMockService()` / `.resetToDefaultService()`.
- Coverage: `jacocoMergedReport` merges unit + instrumented execution data (the gate, 78% lines, runs in the instrumented CI job); Kover reports the JVM-only slice with a 35% floor in the unit-test job. All new public API must have unit tests.

## Git Workflow

- **Never commit directly to `main`.** All changes go through PRs from a dedicated branch.
- Branch names should be descriptive (e.g., `feat/add-google-environment`, `fix/merge-pagination-offset`).
- **Large changes must be broken into stacked PRs** — each PR should be independently reviewable and represent a single logical unit of work. Avoid monolithic PRs that touch many unrelated things at once. Base each PR in a stack on the previous branch, not `main`, so they can be reviewed and merged in order. Each one must build and pass CI on its own.
- **After a stacked PR is squash-merged**, all child branches must be rebased onto the updated `main` to drop the now-duplicate commits. Squash merges create a new SHA on `main`, so the original commits appear as unrelated changes in child PRs if not rebased. Use `git rebase --onto main <old-base> <child-branch>` to cleanly re-root.
- **Before opening any PR**, verify that `git log --oneline main..HEAD` only shows commits belonging to your change. If you see commits from already-merged PRs, rebase first.
- **Admin override** (`gh pr merge --admin`) is only appropriate to bypass the review requirement when all CI checks pass. Never use it to force-merge a PR with failing CI — fix the failures first.
- Keep branches up to date with `main` before merging — rebase or merge `main` into your branch to resolve conflicts locally, not in the merge commit.
- Use [Conventional Commits](https://www.conventionalcommits.org/) for all commit messages (e.g., `feat:`, `fix:`, `chore:`, `docs:`, `refactor:`, `test:`).
- Commit messages carry the bare Jira key (`INTE-1234`), not a link: release-please copies commit subjects into `CHANGELOG.md`, where a link is noise. PR bodies link it.
- Never approve or merge a PR that has unresolved review comments — address or explicitly dismiss each one first. Always check nested/threaded comments (e.g. replies under bot comments) as they may contain substantive issues not visible at the top level.
- Before merging with `--admin`, wait at least **5 minutes** after the PR is opened. This gives Bugbot and other async bots time to post their comments. After the wait, check all PR comments (including nested/threaded replies) for unresolved issues before merging.
- **Project-specific**: run `apiCheck` before pushing any PR that touches library source.
- **After every rebase in a stack, assert before pushing.** A rebase that silently replays nothing
  looks identical to one that succeeded, and the push that follows destroys work. Both of these
  have happened here. Check two numbers against what you expect, and treat a mismatch as a stop:
  ```bash
  git rev-list --count <base-branch>..<branch>   # commits the PR should contribute
  ./gradlew :TopsortAnalytics:connectedDebugAndroidTest   # test count should not drop
  ```
  - **Commit count.** `git rebase --onto <newbase> <upstream> <branch>` replays `<upstream>..<branch>`.
    Passing the branch's *own* tip as `<upstream>` makes that range empty, so the branch is silently
    reset onto the new base and every commit is dropped. `<upstream>` is the branch's **old base**,
    never its own tip. `Rebasing (1/N)` in the output is the cheapest confirmation that N commits
    were actually replayed.
  - **Test count.** A dropped test file does not fail the build — it just stops being run. If the
    instrumented count falls after a rebase, something was lost. Know the expected number before
    you start.
- **Never push from a dirty working tree.** `git push` sends committed state; a green test run
  against uncommitted fixes proves nothing about what lands. Verify
  `git status --porcelain` is clean, and that `git rev-parse <branch>` matches
  `git rev-parse origin/<branch>` after pushing.
- **Verify a scripted edit applied.** A `replace` that matches nothing is a no-op that reports
  success. Assert the pattern was found, or grep the result — do not trust the script's own output.

## Pull Requests

Claude Code Review checks every pull request. When it passes, the author can merge without a second engineer, except for the paths in `.claude/approvals.yml` that need two people. Plan pull requests so that a person reviews as little as possible, and only what needs a person.

Before creating or updating a PR, check whether the cumulative branch diff
(`git diff <base>...HEAD`) changes anything the README documents: the public API and its usage
examples (event reporting, auctions, banners, Jetpack Compose, Java interop), `Analytics.setup()`
and configuration options, requirements (`minSdk`, `compileSdk`, Java version, permissions),
installation and Gradle setup, how events are delivered, error handling, or the testing helpers.
If it does, update `README.md` in the same PR. If it does not, say so in the PR body.

Never edit by hand the version on the `x-release-please-version` line of `README.md`, the
`x-release-please-start-version` block in `gradle.properties`, `.release-please-manifest.json` or
`CHANGELOG.md`; release-please owns them.

- **One change per pull request.** A bug fix, a feature or a refactor, never more than one. Aim for under about 400 changed lines, excluding tests, generated files and lockfiles. A reviewer can check that much carefully. A larger diff gets skimmed.
- **Tests ship with the code they cover.** Put the tests for a change in the same pull request as the change, never in a follow-up.
- **Each pull request is safe to revert on its own.** Once merged, `main` must still build and release, and reverting just this pull request must not break anything that merged after it.
- **Keep two-person paths in their own pull request.** Before planning a pull request or a stack, read `.claude/approvals.yml`: every rule after the first one (on `**`) lists paths that always need a second person. That file is the list, so do not copy it elsewhere. It usually covers CI workflows, the review policy, agent instructions and `CODEOWNERS`, plus files specific to this repo. A change to one of them makes the whole pull request wait for a second person. Open that change separately, kept small, and let the rest merge on Claude's review.
- **Separate moves from changes.** Renames, file moves and formatting go in their own pull request, with no behaviour change, so the next diff shows only what changed.
- **Never hand-edit generated files.** Lockfiles, API dumps, codegen output and snapshots come from their tool, not from hand edits. Regenerate them in the same pull request as the change that caused them. Mark generated paths `linguist-generated=true` in `.gitattributes` so GitHub collapses them in the diff.
- **Say why in the description.** Give the reason for the change, how it was tested, and what a reviewer should look at first. Name any risk you know of.
- **Fix review findings in new commits.** Do not rewrite history the reviewer has already seen, until it merges, except to rebase a stack after its parent is squash-merged, as described in Git Workflow.

## CI Pipeline

- **PRs**: `detekt` + `apiCheck` (lint.yaml), unit tests + kover, then instrumented tests + merged coverage gate (tests.yaml)
- **Main**: Dokka → GitHub Pages (docs.yaml, after the Tests workflow finishes on main), release-please PR (release-please.yaml)
- **GitHub Release**: publish to Maven Central (publish-to-maven.yaml)
