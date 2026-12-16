# OpenCode V2 UI hardening

Deliver the 40 findings from the 1.3.14 review together. Target IDEA 2024.2+ and JVM 21.
Protect the user's working tree first. Never restore unknown content, stage unrelated paths,
or apply stale results. Distinguish a genuinely empty file from an absent or unreadable file.
Keep pending reviews accessible after closing a tab. Keep connection settings, credentials,
async callbacks and reviews scoped to the right project, endpoint and execution.

On Windows prefer the same Windows CLI and service for CMD, PowerShell, pwsh, Git Bash,
Cygwin and WSL. Use Windows command processing for batch wrappers where necessary.
Preserve Unicode and literal arguments. Map directories explicitly when namespaces differ;
report unsupported mappings rather than silently launching a different backend.
Keep native macOS and Linux support. Enable Reworked only after capability and compatibility
checks, with Classic fallback. Do not filter visible text to mask `2026l`.

Bound disk and memory costs, keep expensive work off the EDT, and separate platform adapters
from state transitions. Verify with automated regressions, plugin compatibility checks and a
real-shell matrix. Record unavailable environments separately from passed checks.
