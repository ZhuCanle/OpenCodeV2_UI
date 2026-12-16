package com.zhucanle.opencodev2.ide.util

/** Builds a single terminal input line. The TUI attaches to the CLI's own background service. */
object OpenCodeCommand {
    enum class Shell { CMD, POWERSHELL, POSIX, WSL, UNKNOWN }

    private val safe = Regex("[a-zA-Z0-9_./:-]+")
    private val simpleSpaces = Regex("[a-zA-Z0-9_./: -]+")
    private val executable = Regex("""^((?:[a-z]:/|//).+?\.exe)(?:\s|$)""")

    fun detectShell(shellPath: String?): Shell {
        val text = shellPath?.trim()?.lowercase()?.replace('\\', '/') ?: return Shell.UNKNOWN
        val path = when (val first = text.firstOrNull()) {
            '"', '\'' -> text.drop(1).substringBefore(first)
            else -> executable.find(text)?.groupValues?.get(1) ?: text.takeWhile { !it.isWhitespace() }
        }
        return when (path.substringAfterLast('/').removeSuffix(".exe")) {
            "cmd" -> Shell.CMD
            "pwsh", "powershell" -> Shell.POWERSHELL
            "wsl" -> Shell.WSL
            "bash" -> if (path.endsWith("/system32/bash.exe")) Shell.WSL else Shell.POSIX
            "sh", "zsh", "fish", "dash", "ksh" -> Shell.POSIX
            else -> Shell.UNKNOWN
        }
    }

    fun tui(binary: String, cont: Boolean, shell: Shell = Shell.UNKNOWN) = tui(binary, cont, shell, null)

    fun tui(binary: String, cont: Boolean, shell: Shell, directory: String?): String {
        val path = PathUtil.toSystemIndependentPath(binary)
        val root = directory?.let { WorkspacePaths(it).terminalRoot(shell) }
        require(listOfNotNull(root, path).none { value -> value.any { it.isISOControl() } }) {
            "Choose a CLI and working directory without control characters."
        }
        val batch = OpenCodeCliResolver.batch(path)
        if (shell == Shell.WSL) {
            WorkspacePaths.wslPath(path)
            require(batch || path.endsWith(".exe", true)) { "Choose a Windows .exe or .cmd CLI for WSL interop." }
        }
        require(!batch || root?.startsWith("//") != true) {
            "CMD cannot run a wrapper in a UNC directory. Map a drive or use a native Windows executable."
        }
        val launch = when {
            batch -> wrapper(path, shell)
            shell == Shell.CMD -> cmdLiteral(path)
            shell == Shell.POWERSHELL && !safe.matches(path) ->
                if (simpleSpaces.matches(path)) "& \"$path\"" else "& ${powerShellLiteral(path)}"
            shell == Shell.WSL -> posix(WorkspacePaths.wslPath(path))
            else -> posix(path)
        }
        val prefix = when {
            root == null -> ""
            shell == Shell.WSL -> {
                "if cd -- ${posix(root)} && ${posix(windowsCmd(shell))} /d /c exit 0; then :; " +
                    "else echo 'Enable WSL interop and mount Windows drives under /mnt.' >&2; false; fi && "
            }
            shell == Shell.CMD -> "cd /d ${cmdLiteral(root)} && "
            shell == Shell.POWERSHELL -> "Set-Location -LiteralPath ${powerShellLiteral(root)} -ErrorAction Stop; "
            else -> "cd -- ${posix(root)} && "
        }
        return prefix + launch + if (cont) " --continue" else ""
    }

    private fun posix(path: String) = when {
        safe.matches(path) -> path
        simpleSpaces.matches(path) -> "\"$path\""
        else -> "'${path.replace("'", "'\\''")}'"
    }

    private fun powerShellLiteral(path: String) = "'${path.replace("'", "''")}'"

    private fun cmdLiteral(path: String): String {
        require(path.none { it in "\"%!" }) { "Choose a path without quotes, % or ! for CMD." }
        return "\"${path.replace('/', '\\')}\""
    }

    private fun windowsCmd(shell: Shell): String {
        val path = PathUtil.toSystemIndependentPath(OpenCodeCliResolver.commandProcessor)
        return if (shell == Shell.WSL) WorkspacePaths.wslPath(path) else path
    }

    private fun wrapper(path: String, shell: Shell): String {
        val literal = cmdLiteral(path)
        val cmd = windowsCmd(shell)
        // A non-quoted first token after /c prevents CMD stripping the executable's quotes.
        val args = "/d /v:off /c if 1==1"
        return when (shell) {
            Shell.CMD -> "${cmdLiteral(cmd)} $args $literal"
            Shell.POWERSHELL -> "& ${powerShellLiteral(cmd)} --% $args $literal"
            Shell.POSIX, Shell.WSL -> {
                // Interop reconstructs a Windows command line from argv. Carry the quoted path as
                // data so neither CRT escaping nor MSYS path conversion rewrites it.
                val env = if (shell == Shell.WSL) "WSLENV=\"OPENCODE_WRAPPER:\${WSLENV-}\""
                    else "MSYS2_ARG_CONV_EXCL='*'"
                "$env OPENCODE_WRAPPER=${posix(literal)} ${posix(cmd)} $args %OPENCODE_WRAPPER%"
            }
            Shell.UNKNOWN -> throw IllegalArgumentException("Select CMD, PowerShell, Bash or WSL for the npm wrapper.")
        }
    }
}
