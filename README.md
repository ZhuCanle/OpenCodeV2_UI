# OpenCode V2 UI (unofficial)

[![JetBrains Plugin](https://img.shields.io/badge/JetBrains-Plugin-blue)](https://plugins.jetbrains.com/plugin/35185-opencode-v2-ui-unofficial-/)
[![OpenCode](https://img.shields.io/badge/OpenCode-AI%20Agent-green)](https://opencode.ai)

A JetBrains IDE plugin that integrates [OpenCode V2](https://opencode.ai) — the open-source AI coding agent — directly into your development workflow.

> **This is a community derivative of [OpenCode UI](https://github.com/LaiZhou/OpenCode_UI)** by LaiZhou,
> **For opencode v2 support only!!!**.

## Features

| Feature | Description | Shortcut (Mac) | Shortcut (Win/Linux) |
|---------|-------------|----------------|----------------------|
| **Quick Launch** | Open or focus the OpenCode terminal or web tab | `Cmd + \` | `Ctrl + \` |
| **Add to Terminal** | Send current file/selection or selected files to OpenCode | `Opt + Cmd + K` | `Ctrl + Alt + K` |
| **Diff Review** | View diffs and accept/reject changes in IDE | — | — |
| **Notifications** | Get notified when a tracked turn succeeds, fails, or is interrupted | — | — |
| **Auto-Resume** | Resume the most recent session when launching the local TUI with `--continue` | — | — |
| **Smart Links** | Clickable file paths in terminal | — | — |
| **Auth Support** | Basic auth password (auto-discovered for local, required for remote) | — | — |
| **Local Edit Protection** | Skip files edited in the IDE during the same turn and guard against stale review actions | — | — |
| **Web UI Mode** | Open the opencode web UI in an IDE tab (JCEF) instead of the terminal | — | — |

### Feature Comparison with Claude Code

| Feature | Claude Code | OpenCode |
|---------|-------------|----------|
| Quick Launch | ✅ | ✅ |
| Diff Viewing | ✅ | ✅ |
| File Reference Shortcuts | ✅ | ✅ |
| Diagnostic Sharing | ✅ | ❌ (uses built-in LSP) |

### Sidebar Icon

Click the **OpenCode V2** icon in the right sidebar to open the connection dialog or focus the active OpenCode tab.

### Context Menus

- **Editor**: Right-click in the editor → **Add lines to OpenCode V2 Terminal** (last item in the menu)
- **Project View**: Right-click on files/folders → **Add to OpenCode V2 Terminal**
- **Tools menu**: **Tools** → **Open OpenCode V2** (same action as the Quick Launch shortcut)

## Requirements

- **JetBrains IDE**: IntelliJ IDEA, WebStorm, PyCharm, etc. — **2024.2** or later (`since-build 242`),
  with the bundled Terminal plugin available. The build compiles against IntelliJ IDEA Community
  2024.2.6. The local `verifyPlugin` task targets IDEA Community 2024.2.6 and IDEA 2026.2.3;
  see Marketplace for published compatibility results. Web mode has additional requirements below.
- **OpenCode v2 CLI**: the plugin targets opencode **v2** (verified with 2.0.x) and warns once when it
  connects to a different major version.

  - macOS / Linux: `brew install anomalyco/tap/opencode-v2`
  - Other installation methods (including Windows): see the [official OpenCode v2 installation guide](https://opencode.ai/docs/).

  > **Note**: v2 conflicts with v1's `opencode` formula — both install an `opencode` binary — so remove
  > v1 first (`brew uninstall opencode`) if you have it. The npm package `opencode-ai` is the **v1**
  > line, not v2.

## Installation

Install [OpenCode V2 UI (unofficial)](https://plugins.jetbrains.com/plugin/35185-opencode-v2-ui-unofficial-/)
from the JetBrains Marketplace in **Settings** → **Plugins**. Its plugin ID is
`com.zhucanle.opencodev2.ide`, so it can be installed alongside the original *OpenCode UI*.

To install from source instead, build the plugin:

```bash
./gradlew buildPlugin
```

Then open **Settings** → **Plugins** → ⚙ → **Install Plugin from Disk…** and pick
`build/distributions/OpenCodeV2_UI-<version>.zip`, then restart the IDE.

## Usage

### 1. Connect to OpenCode

Press `Cmd+\` (Mac) or `Ctrl+\` (Win/Linux) to open the connection dialog. Two modes are supported:

- **Local (default)**: The plugin uses the opencode v2 **background service**. If the service is not
  running it starts it (`opencode service start`), discovers its URL via `opencode service status`,
  and reads its Basic auth password from `service.json` in the opencode config directory
  (`$XDG_CONFIG_HOME/opencode/service.json` when configured, otherwise `~/.config/opencode/service.json`;
  Windows also checks `%APPDATA%\opencode\service.json` as a legacy fallback). In terminal mode it opens
  a TUI tab (e.g. `OpenCode(49374)`) attached to that service. The service determines the address and port.
- **Remote / existing server**: Enter `host:port` (e.g., `10.0.0.5:4096`) and the **password** to
  connect to an existing `opencode serve` instance, including one running in a container. The
  plugin uses HTTP Basic auth (`opencode:<password>`) for authenticated API requests. Use the password
  printed at startup or the one set on the server with `OPENCODE_PASSWORD`. Without **Use web
  interface**, this mode connects to the remote API and event stream without opening an editor tab.
- **Web interface (optional)**: tick **Use web interface** in the dialog to open the opencode web UI
  in an IDE tab backed by JCEF instead of the terminal tab. The choice is remembered along
  with the other connection settings. The web tab requires the `com.intellij.modules.jcef` module
  (available from **2026.2**) and a runtime with JCEF support. If the web tab cannot be opened,
  a **local** connection falls back to the terminal. A **remote** connection keeps its server and
  event stream; use Quick Launch to retry Web. A page load error after the editor opens stays
  in the Web tab. Clipboard access depends on the browser.

Choose the **Local working directory** on the IDE machine. It is remembered per project. For a container
or remote server, set **Remote workspace root** to the corresponding absolute server directory
(for example, `C:\work\app` locally and `/workspace/app` remotely). Leave it blank for identical
paths. The mapping applies to this connection and its retries; enter it again for a new connection.
Both trees must already match: the plugin maps paths but does not synchronize files.

Remote passwords are stored in the IDE Password Safe by host and port. Changing the address clears
the field. If no matching saved password loads, enter the password for the new endpoint.

![Step 1: Launch OpenCode With Local Service](images/1.png)
![Step 1-1: Launch OpenCode With Remote Server](images/1-2.png)

### 2. Send Code Context to OpenCode

In the editor or Project View, press `Opt+Cmd+K` (Mac) or `Ctrl+Alt+K` (Win/Linux).

- Open the OpenCode terminal first. This action inserts references into the terminal input and does
  not send them to a web-only tab or submit a prompt.
- In the editor, it shares the **current file** even if nothing is selected.

![Step 2: Selection](images/2.png)

The plugin will send:

- **Editor selection**: `@path/to/file.kt#L10-25`
- **Editor (no selection)**: `@path/to/file.kt`
- **Project View selection**: an `@path` reference for each selected file or folder

References use the active working directory. Ending a selection at the start of the next line
does not include that line. A path with a double quote or line break cancels the whole paste.

![Step 3: Result in Terminal](images/3.png)

This allows OpenCode to understand the context of your question or request.

### 3. Sidebar Button

Click the **OpenCode V2** icon in the right sidebar to open the connection dialog or focus the active terminal or web tab.

![Step 4: Sidebar Button](images/4.png)

### 4. Review Diffs

When OpenCode edits files, the plugin opens a native IDE diff viewer.

- **Navigation**: Use **← →** arrows to switch files and **↑ ↓** arrows to jump between changes.
- **Trigger**: The viewer opens automatically when a tracked turn ends and has reviewable changes.
  It skips files edited by the user during that turn and does not reopen an identical pending diff.
- **Continuous review**: While the review is open, new changes from the same session are appended
  without changing the selected file. Repeated edits replace the existing page. When the new edit
  starts from the last reviewed snapshot on the same Git revision, Reject restores the original
  baseline across those pending turns. Intervening edits break that continuity.
- **Progress**: The title shows the file's position in the review batch (e.g., `[1/5]`).
- **Accept**: Stages the saved change with `git add` if the working tree still matches the review snapshot.
  If the file changed, choose **View File** to inspect it or **Refresh Diff** to compare the
  latest saved file with the original baseline. Closing the prompt leaves the review pending.
  Neither choice saves or stages anything. Save unsaved edits yourself before refreshing.
  Check all subsequent edits, then click **Accept** again to stage the entire file.
  If the file matches the original again, the review closes without staging.
- **Reject**: Restores the original content when it is available, or removes a confirmed new file.
  The action can be refused if the file or editor content changed after the review snapshot.
  Reject is disabled on refreshed reviews to protect later edits.
- After a successful Accept or Reject, the viewer advances to the next pending file in the batch, if any.
- **Reopen**: choose **Tools → Review Pending OpenCode Changes** after closing the diff. Pending
  reviews are held in memory; changing the endpoint or workspace can clear them.

Automatic review waits two seconds after turn end for late file claims. Files without a claim
or with conflicting evidence may be omitted. Review supports UTF-8 text up to 1 MiB per file.
An empty original is valid; an unknown original is preview-only. If Git is locked, the path
is redirected, or the snapshot is stale, inspect the working tree before retrying. Reject may
briefly lock the document for editing and requires atomic replacement for an existing file.

![Diff Viewer](images/5.png)

#### Project diagnostics

Open **Tools → OpenCode Diagnostics** or search for the action by name. Use **Refresh** to
sample versions, connection and event stream status, retries, terminal preference and actual
engine, file events, snapshot memory, pending reviews, review outcomes and the latest failure.
**Copy Diagnostics** copies the displayed report. Missing values appear as unavailable.
Opening the dialog starts no connection. Metrics stay in project memory and are never uploaded.
The report excludes paths, URLs, identifiers, credentials, file contents and raw errors.
See the [snapshot notes](docs/1.4.0-snapshot-follow-up.md) for measurements and limitations.

### 5. Task Notifications

The plugin sends an IDE notification and requests a desktop notification when a tracked turn succeeds,
fails, or is interrupted.

> **Tip**: To receive desktop notifications, please ensure your operating system allows notifications for the JetBrains IDE (e.g., on macOS: *System Settings > Notifications > IntelliJ IDEA*).

### 6. Smart File Links

In Classic, click a path such as `@src/main/kotlin/Main.kt#L10-20` to open the file and highlight the lines.

## Keyboard Shortcuts

All shortcuts are customizable via **Settings** → **Keymap** → search for "OpenCode".

| Action (label shown in Keymap) | Mac | Windows/Linux |
|--------------------------------|-----|---------------|
| `Open OpenCode V2` (Quick Launch) | `Cmd + \` or `Shift + Cmd + Esc` | `Ctrl + \` |
| `Add lines to OpenCode V2 Terminal` (editor) | `Opt + Cmd + K` | `Ctrl + Alt + K` |
| `Add to OpenCode V2 Terminal` (Project View) | `Opt + Cmd + K` | `Ctrl + Alt + K` |

## Terminal Management

The plugin uses a single terminal tab per project named **"OpenCode({port})"**.

- Only one OpenCode terminal session per project
- The terminal persists across plugin actions
- Closing the terminal tab will create a new one on next launch
- In a split editor, select a pane or use its switch button to move the live terminal there.
  Only one pane displays it at a time.

New terminals follow the IDE's terminal engine setting (**Settings → Tools → Terminal**),
including its default. Changing the setting leaves running sessions alone. The plugin uses
**Classic** if it cannot read the preference or start **Reworked**. OpenCode-specific
clickable file links are available only in Classic.

### Shell and workspace support

| IDE host | Local terminal target | Requirements |
|---|---|---|
| macOS / Linux | Native CLI, e.g. Bash or Zsh | Make the v2 executable visible to the IDE. |
| Windows | CMD, Windows PowerShell, pwsh, Git Bash, Cygwin | Discovery and terminal launch use the same Windows CLI entry point. `.cmd` and `.bat` wrappers run through CMD. |
| Windows with WSL | Windows CLI through interop | Use Windows drive paths, standard `/mnt/<drive>` mounts, `/bin/sh`, `tr` and enabled Windows interop. |

For a Linux service inside WSL, choose **Remote server** and map the workspace instead.
For UNC working directories, use PowerShell with a native Windows executable or map a drive.
Avoid `"`, `%` and `!` in paths passed to CMD. Shell profiles can still change the CLI environment.

### What has been tested

The macOS tests use IDEA Community 2024.2.6. The opt-in `RealServerIntegrationTest` connected to
`opencode serve` v2.4.5 and established an event stream. Shell probes ran Bash, Zsh, sh and pwsh with a
temporary CLI; fish also ran the outer-shell WSL simulation. A macOS IDEA 2026.2.2 sandbox
exercised Reworked shell input, resize, split, paste and close. These checks do not establish
interactive TUI or live JCEF behavior. The reported `2026l` output was not reproduced.
Native Linux, Windows and actual WSL interop still need validation.

On **Windows**, with JDK 21 selected, run from the repository root in PowerShell:

```powershell
Get-Command cmd.exe, powershell.exe, pwsh.exe
Test-Path 'C:\Program Files\Git\bin\bash.exe'
Test-Path 'C:\cygwin64\bin\bash.exe'
wsl.exe --list --verbose
$env:OPENCODE_TEST_WSL = '1'
.\gradlew.bat test --tests "*ShellCommandTest.windowsWrapperAndDiscoveryUseTheSameScript" --no-build-cache --rerun-tasks
```

The test runs CMD and Windows PowerShell. It omits missing pwsh or Bash installations and
uses the default WSL distribution only with the flag above. Check the preflight results before
claiming full coverage. The temporary `.cmd` checks discovery, `--continue` and a Unicode
working directory. For a live check, select each shell in **Settings → Tools → Terminal**,
open a fresh local tab and compare its port with `opencode service status` from the Windows CLI.
Send an editor selection with **Add to Terminal** and check that the inserted reference
contains the expected workspace-relative path and line range.

## Troubleshooting

### "opencode: command not found"

Install the opencode **v2** CLI:

```bash
brew install anomalyco/tap/opencode-v2   # macOS / Linux
```

Other installation methods: [OpenCode v2 installation guide](https://opencode.ai/docs/)

### "OpenCode Version Mismatch" warning

The plugin targets opencode **v2** and warns once when it connects to a different major version. Check
which CLI is on your `PATH`:

```bash
opencode --version
```

v1 shipped as the npm package `opencode-ai` and the Homebrew formula `opencode`; v2 ships as the
Homebrew formula `opencode-v2`. They **conflict** — both install a binary named `opencode` — so keep
only one installed.

### Terminal not responding

Try closing the "OpenCode({port})" terminal tab and pressing `Cmd+\` (Mac) or `Ctrl+\` (Win/Linux) again to create a fresh session.

### Shortcuts not working

1. Check for conflicts in **Settings** → **Keymap**
2. Search for your shortcut to see if it's assigned to another action
3. Reassign or remove conflicting shortcuts

On macOS the launch shortcut is **`Cmd+\`**, not `Ctrl+\`: the plugin declares it in the `$default`
keymap, where the primary modifier becomes `Command` (on Windows and Linux that same entry is
`Ctrl+\`). The original v1 binding, `Cmd+Esc`, is deliberately **not** used any more - the IDE's own
`Vcs.CombinedDiff.ToggleCollapseBlock` action already owns that keystroke, so only one of the two
could ever fire. `Shift+Cmd+Esc` is registered as a second macOS shortcut.

## Credits and Acknowledgements

This project is a derivative work based on **[OpenCode UI](https://github.com/LaiZhou/OpenCode_UI)** by
**LaiZhou**, licensed under the MIT License. Credit to the original author and to everyone who
contributed to it — the full commit history is preserved in this repository:

- **LaiZhou** — original project: plugin architecture, terminal/diff/notification features, docs
- **Milos Zivkovic** — connection dialog base-path field, project-module selector
- **Michael Bauer** — README improvements

Changes made in this derivative:

- opencode **v2** support (background service discovery, `/api` HTTP + SSE surface)
- a distinct plugin id, display name, tool window id and action ids, so this plugin and the
  original can be installed **side by side**
- the same shortcut scheme as the original (`Opt+Cmd+K` on macOS). The launch shortcut is `Cmd+\`
  instead of the original `Cmd+Esc`, because `Cmd+Esc` collides with the IDE's own VCS diff action.
  If you install both plugins, rebind one of them in **Settings → Keymap**

See the [commit history](https://github.com/ZhuCanle/OpenCodeV2_UI/commits/main) for the full record.

## Support

- **Bugs / feature requests for this plugin**: [open an issue](https://github.com/ZhuCanle/OpenCodeV2_UI/issues)
- [OpenCode Documentation](https://opencode.ai/docs)
- [OpenCode CLI issues](https://github.com/anomalyco/opencode/issues)
- [Discord Community](https://opencode.ai/discord)

## License

MIT License. See [LICENSE](LICENSE) for details. This project retains the original copyright notice of
"OpenCode UI" by LaiZhou, as required by the MIT License.
