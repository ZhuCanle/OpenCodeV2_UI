# Plugin hardening implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Address all 40 review items in one delivery.

**Architecture:** Isolate file identity, review state, connection lifetime and terminal transport. Keep platform adapters small and the shared Windows endpoint explicit.

**Tech Stack:** Kotlin, JVM 21, IntelliJ Platform, OkHttp, Gson, JUnit 4, Gradle wrapper.

**Spec:** [Approved scope](../specs/2026-12-16-plugin-hardening-design.md)

## Global Constraints

- IDEA 2024.2+ (242), JVM 21; English project text, Chinese communication.
- Use `./gradlew` only. Preserve existing staged and unrelated files. Scope any requested commits to reviewed paths.
- Paths below use `src/main/kotlin/com/zhucanle/opencodev2/ide/` and the matching `src/test/kotlin/` package.
- For every task run the named tests before and after implementation; demonstrate the regression first, then require a pass.

## Review Focus

1. A deleted parent replaced by a symlink must not redirect a restore.
2. A late creation event must not erase a pre-existing file.
3. Reverse-order responses must not overwrite newer reviews.
4. Credentials and delayed callbacks must not follow an endpoint switch.
5. A WSL batch wrapper must reach the same service with a literal Unicode working directory.

---

### Task 1: File identity and Git staging — B02, B03, B04, B14

- [ ] Extend `session/RejectDiffSafetyTest.kt`: assert only `-A` is staged, an index lock leaves the deletion pending, a timeout stops the child, and a redirected parent leaves the external file untouched.
- [ ] Run `./gradlew test --tests '*RejectDiffSafetyTest'`.
- [ ] In `util/PathUtil.kt` implement `checkedPath(roots: List<String>, path: String): Path?` using normalized paths, real ancestors and a safe missing-leaf policy. Recheck in `session/SessionManager.kt` immediately before mutation.
- [ ] Extract `session/GitStageService.kt` with `stage(root: File, relative: String): Boolean`. Use repository-relative literal pathspecs, `--`, bounded process lifetime and verified success. Keep failed entries pending.
- [ ] Repeat targeted tests and inspect staged paths in a disposable repository.

### Task 2: Reliable snapshots and recovery — B01, B09, B10, P01, P03, P04, M03

- [ ] Add cases in `session/SessionManagerV2DiffTest.kt`, `session/RejectDiffSafetyTest.kt` and `session/ChangeScopeTest.kt`: late added file, replacement, empty original, missing baseline, deletion/recreation, fetch followed by edit and oversized contents.
- [ ] Run `./gradlew test --tests '*session.*'`.
- [ ] Create `session/FileSnapshotStore.kt` with `read(file: File): FileState` distinguishing absent, text and unknown. Limit reads to 1 MiB plus a sentinel byte, bound fallback cache by weight, invalidate deletions. Bound `session/GitCheckoutBaseline.kt` output too.
- [ ] In `api/models/DiffEntry.kt` and `session/SessionManager.kt` merge late creation signals only with matching claims. Prefer proven original content; disable destructive actions on ambiguous data. Prepare restores off EDT and verify file/document identity in the final write action.
- [ ] Simplify rescue decisions. In `session/ChangeScope.kt` remove fetch-only suppression and test actual checkout filtering.
- [ ] Repeat session tests, including checkout and changed-document protections.

### Task 3: Turn isolation and review UI — B05, F01, P02, P06

- [ ] Add reversed completion and overlapping-session cases to `session/TurnTrackerTest.kt` and `OpenCodeServiceSessionScopeTest.kt`; verify old results cannot replace newer entries. Test reopening a closed pending batch.
- [ ] Run `./gradlew test --tests '*TurnTracker*' --tests '*SessionScope*' --tests '*PluginDescriptor*'`.
- [ ] In `session/TurnTracker.kt`, `session/SessionManager.kt` and `OpenCodeService.kt` issue per-session execution tokens and order conflicting file results. Validate before publishing and showing. Use a verified user message ID for `from` when available, never an assistant ID; discard ambiguous stale responses.
- [ ] Refresh only scoped current candidates. Add `diff/ReviewPendingAction.kt` to `src/main/resources/META-INF/plugin.xml`; consume `getAllDiffEntries()` with identity checks.
- [ ] In `diff/DiffViewerService.kt`, `diff/DiffReviewBatch.kt` and `diff/OpenCodeDiffEditorActions.kt`, reuse unchanged diff content across navigation and release completed batches.
- [ ] Repeat tests and verify a 100-file batch does not recreate all content per decision.

### Task 4: Connection lifetime and authentication — B06, B15, F03, F04, F07, P05, M01, M02, M04, M05, M06

- [ ] Test delayed discovery after a server switch, stale paste, two projects, two hosts, invalid auth and remote web restore in `OpenCodeConnectionRecoveryTest.kt`, `OpenCodeServiceConnectionUiTest.kt` and `ui/ConnectDialogTest.kt`.
- [ ] Run `./gradlew test --tests '*Connection*' --tests '*ConnectDialog*' --tests '*ApiClient*'`.
- [ ] Create `connection/ConnectionContext.kt` and `connection/ConnectionManager.kt`. Own immutable endpoint, mode, UI preference and generation; invalidate jobs on switch/disposal. Inject scheduling and transport through adapters instead of mutable test overrides.
- [ ] In `OpenCodeService.kt`, `api/OpenCodeApiClient.kt` and `api/SseEventListener.kt` consolidate info and session probes, preserve HTTP errors, notify connected only on SSE success. Remove raw payload logging and expand compressed control flow.
- [ ] In `ui/OpenCodeConnectDialog.kt` scope working directories by project and credentials by endpoint. Clear stale password fields, migrate only known matches and validate local directories.
- [ ] Repeat tests, asserting distinct credentials and no late mutation after dispose.

### Task 5: Shell launch and context paths — W01–W06, B07, B08, F02

- [ ] Extend `util/OpenCodeCommandTest.kt`, `util/OpenCodeCliResolverTest.kt`, `util/PathUtilServerPathTest.kt` and `actions/SendSelectionToTerminalActionTest.kt` with both slash forms, UNC, `wsluser`, quoted executable plus arguments, `A&B`, `$Team`, Unicode, npm wrappers and exclusive line endings.
- [ ] Run `./gradlew test --tests '*CommandTest*' --tests '*CliResolver*' --tests '*PathUtil*' --tests '*SendSelection*'`.
- [ ] In `util/OpenCodeCommand.kt` and `util/OpenCodeCliResolver.kt` detect by executable name and quote per shell. Use Windows CLI interop for WSL, route batch scripts via CMD and reject unmappable paths with actionable errors.
- [ ] Add `util/WorkspacePaths.kt` for explicit local, terminal and service root mappings. Use it in `OpenCodeService.kt`, `api/SseEventListener.kt`, `session/SessionManager.kt`, `SendSelectionToTerminalAction.kt` and `terminal/OpenCodeTerminalLinkFilter.kt`. Use last selected character for line range; disable terminal-only operations without a terminal.
- [ ] Repeat tests; validate actual argument boundaries, working directory and service identity in each available shell, documenting missing platforms.

### Task 6: Web and terminal adapters — B11–B13, F05, F06

- [ ] Test delayed open failure, move, close, stale disposal, unavailable clipboard and unsupported backend in `OpenCodeServiceConnectionUiTest.kt` and `web/WebModeUrlTest.kt`.
- [ ] Run `./gradlew test --tests '*ConnectionUi*' --tests '*WebMode*' --tests '*TerminalPaste*'`.
- [ ] In `web/WebModeSupport.kt` report actual editor creation asynchronously. In `web/OpenCodeWebFileEditorProvider.kt`, `web/OpenCodeWebFileEditor.kt` and `OpenCodeService.kt` unregister before clearing references, release completed tasks, propagate initialization failure, and never report fake clipboard success.
- [ ] Create `terminal/TerminalBackend.kt` for component, launch, paste, links and disposal. Isolate newer APIs from 242 class loading; verify actual Reworked capabilities and use Classic on unsupported builds. Check resize, split, paste and close with IDEA 2026.2.2; distinguish the unconfirmed `2026l` cause.
- [ ] Repeat tests and check Web fallback and remote connection identity.

### Task 7: Integrated verification

- [ ] Run `./gradlew classes test --rerun`, `./gradlew check buildPlugin` and `./gradlew verifyPlugin`. Inspect failures and skipped suites.
- [ ] Check `git diff --check`, update `README.md` with supported combinations and limits, review all 40 IDs against changes and report residual risks. Deliver once.
