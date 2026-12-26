# Terminal IME Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Keep the next terminal row stationary while composing text on a full-width row.

**Architecture:** Observe native composition inlays only in the OpenCode Reworked view. Temporarily suspend editor-local soft wraps and restore the prior setting on removal or disposal.

**Tech Stack:** Kotlin, JVM 21, IntelliJ SDK 242 and IDEA 262 sandbox.

**Spec:** User-reported transient extra row during pinyin composition, gone on commit.

## Global Constraints

Preserve the IDE's terminal choice, input handling, and global preferences. Use the EDT. Avoid linking to internal renderer classes.

## Review Focus

Check repeated composition, cancellation, pre-disabled wraps, unrelated editors, and disposal during composition.

### Task 1: Scope composition handling to the terminal

Files under `src/main/kotlin/com/zhucanle/opencodev2/ide/terminal/`: `ReworkedTerminal.kt` and `TerminalComposition.kt`.

- [x] Run the IDEA 262 sandbox control with a full-width alternate screen and synthetic `InputMethodEvent`. Confirm the second row moves from 18 to 36 px.
- [x] Test a temporary inlay listener in the sandbox. Check `nextY == 18` while composing and after cancellation.
- [x] Add `TerminalComposition.install(editor: Editor, root: JComponent, parent: Disposable)` to the Reworked view. Bind only its editors and clean up with the view.
- [x] Run the sandbox against the packaged plugin without the temporary listener. Assert stable row position through updates and restoration after cancellation.
- [x] Check pre-disabled wraps, unrelated editors and disposal; run `./gradlew classes test check buildPlugin`.
