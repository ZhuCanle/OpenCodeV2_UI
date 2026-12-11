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
  the plugin falls back to a local OpenCode terminal; that terminal does not attach to a remote server.

*Your last connection settings (address, mode, password) are remembered automatically.*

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
- **Progress**: The title shows the file's position in the review batch (e.g., `[1/5]`).
- **Accept**: Stages the saved change with `git add` if the working tree still matches the review snapshot.
- **Reject**: Restores the original content when it is available, or removes a confirmed new file.
  The action can be refused if the file or editor content changed after the review snapshot.
- After a successful Accept or Reject, the viewer advances to the next pending file in the batch, if any.

![Diff Viewer](images/5.png)

### 5. Task Notifications

The plugin sends an IDE notification and requests a desktop notification when a tracked turn succeeds,
fails, or is interrupted.

> **Tip**: To receive desktop notifications, please ensure your operating system allows notifications for the JetBrains IDE (e.g., on macOS: *System Settings > Notifications > IntelliJ IDEA*).

### 6. Smart File Links

File paths in the terminal output (e.g., `@src/main/kotlin/Main.kt#L10-20`) are clickable. Clicking them opens the file in the editor and highlights the referenced lines.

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
