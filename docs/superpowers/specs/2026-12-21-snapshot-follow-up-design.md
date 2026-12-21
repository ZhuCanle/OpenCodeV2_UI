# 1.4.0-SNAPSHOT follow-up

Deliver the checklist together in a new 1.4.0-SNAPSHOT ZIP for IDEA 2024.2+.
The observed problems were repeated Accept failures after a disk change, noisy
bulk filesystem events, and terminal stalls even in new sessions. Rendering
stacks alone do not prove which component causes latency.

## Review and Git

For an otherwise current review whose disk contents changed, offer exactly
**Refresh Diff** and **View File**. Dismissing the window does nothing. View
opens the authorized file without replacing the pending entry. If missing,
explain why it cannot be opened. Neither choice writes, saves or stages.
Refresh reads the latest safe disk state in the background, preserves the
original baseline, and replaces only the exact current pending object in its
current scope and review batch. Mark the new diff as including subsequent
changes. Only another explicit Accept can stage the displayed file, after
checking again. If it changes again, repeat the prompt. Protect unsaved edits
by requiring the user to save before refresh or staging; never force a save.

Builder safety choices: disable Reject for refreshed reviews, including bulk
operations. Never promote preview-only entries. Preserve the established
path, identity, size, encoding and deletion safeguards. Represent absence
separately from empty text. Retire a verified no-change review without staging;
refuse ambiguous or unsafe transitions. Superseded callbacks cannot modify a
newer review. Bulk actions must not silently accept refreshed files.

Distinguish changed content, expired review, unsafe file, missing repository,
index conflict, ignored path, lock, timeout and unexpected failures where
identifiable. Keep literal scoped Git operations; capture bounded subprocess
diagnostics without blocking pipes. Use safe categories and remediation in
English, never surface raw command output in diagnostics.

Builder choice: retain the existing final disk comparison immediately before
literal `git add`, including for refreshed entries. Test changes during index
inspection. This is not an atomic filesystem/index transaction; an external
writer can still race the Git read. Do not bypass Git filters or rewrite the
index directly to close that window.

## Terminal and performance

New plugin terminals follow IDEA's actual preference including its implicit
default. No plugin selector or JVM override. Leave existing sessions running.
Isolate newer APIs from 242; fall back to Classic when preference or Reworked
creation is unavailable. Clean up failed attempts, report the reason and
retain the existing custom-link limitation notice. Preserve split hosting,
paste, launch and disposal behavior.

Reduce VFS and logging work before allocating per-event state, especially
outside turns and for generated trees. Coalesce redundant notifications, not
ordered create/delete evidence. Preserve cache invalidation, user edits,
late claims, checkout protection and pending reviews. Avoid disk I/O on EDT.
Use aggregate counters and debug-level details instead of per-file INFO logs.

## Diagnostics

Project action **Tools > OpenCode Diagnostics**, searchable by name. On-demand
dialog with Refresh, Copy Diagnostics and Close. Include plugin, IDE and CLI
versions, configured and actual engine(s), fallback reason, connection/SSE
state and retry count, received/filtered/effective VFS counts, snapshot count,
estimated bytes and limit, pending reviews, Accept/Reject success and failure
counts, last failure category and time. Use in-memory project lifetime metrics,
no upload or persistence. Do not start a connection to populate missing data;
show unavailable values explicitly. Copy only allowlisted fields, excluding
paths, URLs, identifiers, credentials, contents and raw errors.

## Acceptance

Test stale and concurrent reviews, Git outcomes in temporary repositories,
event bursts and invalidation, privacy, implicit preferences and fallback.
Compare input-to-echo latency and streaming completion for the same workload
and geometry in both real IDE backends; distinguish shell probes from OpenCode
TUI observations and document any unmeasured cases. Run Gradle tests, checks,
build and Plugin Verifier; inspect the ZIP's version. Keep the prior download
available separately. Implementation structure and test harness are builder
choices. Do not install into the user's IDE or edit its preferences.
