# Snapshot Follow-up Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver the nine follow-up items in one verified 1.4.0-SNAPSHOT ZIP.

**Architecture:** Keep disk and Git decisions in the session layer and present immutable outcomes on EDT. Resolve the IDE preference at terminal creation. Collect per-project counters at event sources and assemble a safe snapshot on demand.

**Tech Stack:** Kotlin, JVM 21, IntelliJ Platform 242+, Gradle wrapper, Git.

**Spec:** `docs/superpowers/specs/2026-12-21-snapshot-follow-up-design.md`

## Global Constraints

- Work in `feature/plugin-hardening`; preserve the existing version change in `build.gradle.kts`.
- English product copy, no new dependencies, no network or disk I/O on EDT.
- Maintain existing literal staging, snapshot and scope protections. No direct index writes.
- No user IDE settings changes or automatic installation. Preserve the previous download.
- Paths below are relative to `src/main/kotlin/com/zhucanle/opencodev2/ide/` and corresponding `src/test/kotlin/` package unless root-relative.
- Use JDK 21 and `./gradlew`. Review each local task commit before dependent work. No push.

## Review Focus

- A file changes while Git scans the index: no accidental staging.
- An obsolete dialog returns after the same path was republished: never replace the newer entry.
- An implicit IDE default or unavailable API selects a safe backend without duplicate launches.
- A delete/recreate pair in a change storm must revoke old creation evidence.
- Malicious error text and unrelated projects must not appear in copied diagnostics.

### Task 1: Stage outcomes and final validation

**Files:** `session/GitStageService.kt`, `session/SessionManager.kt`, new `session/StageResult.kt`; `session/RejectDiffSafetyTest.kt`.

**Interfaces:** Consume `FileSnapshotStore.read(file: File): FileState`; provide `acceptWithResult(entry: DiffEntry, complete: (StageResult) -> Unit)` and retain the Boolean callback adapter.

- [ ] Test `testEditDuringIndexScan`: `assertEquals(StageResult.CHANGED, result)` and assert unchanged Git index; cover unsaved text, expired entry, unsafe path, absent repo, ignored path, index conflict, lock, timeout and unknown failure with real temporary repositories or controlled subprocesses.
- [ ] Run `./gradlew test --tests '*RejectDiffSafetyTest'` and confirm the missing result contract.
- [ ] Return safe categories including `SUCCESS`; consume bounded stderr concurrently, use stable Git locale for classification, retain literal arguments, timeout and final pending/document/disk comparison. Release only the exact successfully staged item.
- [ ] Repeat the focused test; require green, then commit `Classify review and Git staging outcomes`.

### Task 2: Refresh stale reviews

**Files:** `api/models/DiffEntry.kt`, `session/SessionManager.kt`, `diff/{DiffReviewBatch,DiffViewerService,OpenCodeDiffEditorActions}.kt`; `session/{SessionManagerV2DiffTest,RejectDiffSafetyTest}.kt`.

**Interfaces:** Consume task 1; add `refreshDiff(entry: DiffEntry, complete: (RefreshResult) -> Unit)` and `DiffEntry.refreshed: Boolean = false`. `RefreshResult` distinguishes replacement, no change and refusal.

- [ ] Test `testRefreshPreservesBaseline`: A→B, disk C yields A→C, `assertFalse(manager.isPending(old))`; reject cannot write, explicit second Accept stages C. Test stale callbacks, repeat edits, unsaved buffers, preview-only, absent vs empty, baseline restored and sibling navigation.
- [ ] Run `./gradlew test --tests '*SessionManagerV2Diff*' --tests '*RejectDiffSafety*'` and confirm red.
- [ ] On `CHANGED` show only `Refresh Diff` and `View File`; close is inert. Validate on worker and recheck scope/identity at publication. Rebuild only affected request and mark subsequent changes. Block Reject at UI and mutation layers, guard bulk operations, never implicitly save or stage. Map other outcomes to actionable messages.
- [ ] Repeat tests plus `--tests '*SessionScope*'`; commit `Refresh changed reviews without discarding later edits`.

### Task 3: Follow IDEA and measure terminal behavior

**Files:** `terminal/{TerminalBackend,ReworkedTerminal,OpenCodeTerminalVirtualFile,OpenCodeTerminalFileEditor}.kt`, new `terminal/TerminalPreference.kt`, `TerminalPasteTest.kt`, root `README.md`.

**Interfaces:** `TerminalPreference.current(): TerminalEngineChoice` reads the runtime IDE provider including its default. Expose immutable configured/actual engine and fallback category via `TerminalBackend.status: TerminalStatus`.

- [ ] Test `testImplicitReworkedPreference`: `assertEquals(REWORKED, backend.status.actual)` on a compatible simulated IDE. Test explicit Classic, preference change between opens, absent methods, failed creation with one cleanup and one fallback.
- [ ] Run `./gradlew test --tests '*TerminalPaste*'` and confirm red.
- [ ] Replace the JVM override with isolated preference lookup and capability detection. Keep 242 compatibility, link notice, session ownership, paste and split recovery. Remove outdated override instructions.
- [ ] Repeat focused tests; in isolated IDEA 262 compare both backends with identical geometry, warm-up, repeated timed input echoes and equal bursts ending with a visible sentinel. Record median, tail, completion, stalls, measurement boundary and TUI limitations. Commit `Follow the IDE terminal engine for new sessions`.

### Task 4: VFS work and log volume

**Files:** `session/{SessionManager,FileSnapshotStore}.kt`, `OpenCodeService.kt`, new `session/VfsCounters.kt`; `session/{SessionManagerV2DiffTest,GitCheckoutDiffTest,RejectDiffSafetyTest}.kt`.

**Interfaces:** `VfsCounters.snapshot(): VfsStats` exposes received, filtered and effective counts; `FileSnapshotStore.stats(): CacheStats` returns count, estimated bytes and limit without copying text.

- [ ] Test `testBurstRetainsDeletionVeto`: inject 4,000 redundant generated events and an ordered delete/recreate; `assertFalse(canDeleteReplacement)` and check cache invalidation and bounded effective work.
- [ ] Run `./gradlew test --tests '*session.*'` and confirm red.
- [ ] Filter cheap irrelevant events early, deduplicate redundant state work within safe boundaries, retain ordered evidence, user edits and pending protections. Move high-frequency event/path logs to guarded debug or aggregate summaries.
- [ ] Repeat session tests and compare counts for the burst; commit `Reduce redundant filesystem work and event logging`.

### Task 5: On-demand project diagnostics

**Files:** new `diagnostics/{OpenCodeDiagnostics,DiagnosticsAction,DiagnosticsDialog}.kt`, `OpenCodeService.kt`, `connection/ConnectionManager.kt`, `session/SessionManager.kt`, root `src/main/resources/META-INF/plugin.xml`; new `diagnostics/OpenCodeDiagnosticsTest.kt`, `PluginDescriptorTest.kt`.

**Interfaces:** Consume tasks 1–4. `OpenCodeDiagnostics.snapshot(): DiagnosticsSnapshot` and `DiagnosticsSnapshot.render(): String` supply one allowlisted text representation for display and copy.

- [ ] Test `testCopyExcludesSensitiveData`: `assertFalse(report.contains(secret))`; verify two-project isolation, no connection startup on open, unavailable values, retries, outcomes counted once, refresh and Tools registration.
- [ ] Run `./gradlew test --tests '*Diagnostics*' --tests '*PluginDescriptor*'` and confirm red.
- [ ] Add `Tools > OpenCode Diagnostics` with Refresh, Copy Diagnostics and Close. Include versions, connection/SSE, retry and review counts, engine state, VFS/cache metrics and last failure category/time. Use only project-lifetime memory, validated versions and enums; guard background callbacks on disposal.
- [ ] Repeat focused tests and connection tests; commit `Expose private project diagnostics on demand`.

### Task 6: Integrated delivery

**Files:** root `README.md`, `build.gradle.kts`, `docs/1.4.0-snapshot-follow-up.md`.

**Interfaces:** Consume the tested actions and settings above; deliver `build/distributions/OpenCodeV2_UI-1.4.0-SNAPSHOT.zip`.

- [ ] Update usage, performance evidence, limitations and release notes. Independent whole-branch review; fix and retest confirmed issues.
- [ ] Run `./gradlew classes test --rerun`, `./gradlew check buildPlugin`, `./gradlew verifyPlugin` and `git diff --check`. Check XML totals, skips and compatibility reports for 242 and 262.
- [ ] Validate ZIP integrity and embedded plugin version. Copy to a distinct, timestamped location under Downloads and verify matching SHA-256. Keep previous ZIP intact.
- [ ] Mark verified checklist items, commit `Document and package the snapshot follow-up`, report paths, evidence and outstanding limits.
