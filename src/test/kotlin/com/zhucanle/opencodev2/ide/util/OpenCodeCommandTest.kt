package com.zhucanle.opencodev2.ide.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure unit tests for [OpenCodeCommand].
 * The opencode CLI (v2) launches the TUI and takes no top-level `--hostname`/`--port` flags.
 */
class OpenCodeCommandTest {
    @Test
    fun smartApostrophesNeverTerminatePowerShellLiterals() {
        val command = OpenCodeCommand.tui("D:/O’Brien/opencode.exe", true, OpenCodeCommand.Shell.POWERSHELL,
            "D:/‘test’/repo")
        org.junit.Assert.assertFalse(command, command.any { it in "‘’" })
    }
    @Test
    fun onlyExecutableDeterminesShell() {
        assertEquals(OpenCodeCommand.Shell.POSIX,
            OpenCodeCommand.detectShell("\"C:/Users/wsluser/Git Bash/bin/bash.exe\" --login -i"))
        assertEquals(OpenCodeCommand.Shell.CMD, OpenCodeCommand.detectShell("cmd /k echo wsl.exe"))
        assertEquals(OpenCodeCommand.Shell.UNKNOWN, OpenCodeCommand.detectShell("git-helper.exe --pwsh"))
    }

    @Test
    fun literalPathsAndInterop() {
        val binary = "D:/中文 A&B/\$Team/opencode.exe"
        assertEquals("& 'D:/中文 A&B/\$Team/opencode.exe'",
            OpenCodeCommand.tui(binary, false, OpenCodeCommand.Shell.POWERSHELL))
        assertEquals("'/mnt/d/中文 A&B/\$Team/opencode.exe'",
            OpenCodeCommand.tui(binary, false, OpenCodeCommand.Shell.WSL))
        for (shell in listOf(OpenCodeCommand.Shell.POSIX, OpenCodeCommand.Shell.WSL,
            OpenCodeCommand.Shell.CMD, OpenCodeCommand.Shell.POWERSHELL)) {
            val command = OpenCodeCommand.tui("C:/A&B/npm/opencode.cmd", true, shell)
            org.junit.Assert.assertTrue(command, command.contains("cmd.exe") && command.endsWith("--continue"))
        }
    }

    @Test
    fun unsupportedWslPathsNeverFallBackToLinuxCli() {
        for (path in listOf("opencode", "//server/share/opencode.exe", "\\\\wsl$\\Ubuntu\\opencode.exe")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                OpenCodeCommand.tui(path, false, OpenCodeCommand.Shell.WSL)
            }
        }
    }

    @Test
    fun interopUsesSystemCmdAndReportsUnavailableMounts() {
        val command = OpenCodeCommand.tui("D:/tools/cli.cmd", true, OpenCodeCommand.Shell.WSL, "D:/A&B")
        org.junit.Assert.assertTrue(command, command.contains("/System32/cmd.exe"))
        org.junit.Assert.assertTrue(command, command.contains("WSL interop"))
        org.junit.Assert.assertTrue(command, command.contains("'/mnt/d/A&B'"))
    }

    @Test
    fun plainTuiCommandHasNoHostOrPortFlags() {
        assertEquals("opencode", OpenCodeCommand.tui("opencode", cont = false))
    }

    @Test
    fun continueFlagAddsContinue() {
        assertEquals("opencode --continue", OpenCodeCommand.tui("opencode", cont = true))
    }

    @Test
    fun pathWithSpacesIsQuoted() {
        assertEquals(
            "\"/opt/my tools/opencode\" --continue",
            OpenCodeCommand.tui("/opt/my tools/opencode", cont = true)
        )
    }

    @Test
    fun windowsPathUsesForwardSlashes() {
        assertEquals(
            "C:/Users/me/.opencode/bin/opencode.exe --continue",
            OpenCodeCommand.tui("C:\\Users\\me\\.opencode\\bin\\opencode.exe", cont = true)
        )
    }

    @Test
    fun windowsPathWithSpacesUsesForwardSlashesAndStaysQuoted() {
        assertEquals(
            "\"C:/Program Files/opencode/opencode.exe\" --continue",
            OpenCodeCommand.tui("C:\\Program Files\\opencode\\opencode.exe", cont = true)
        )
    }

    @Test
    fun windowsPathWithSpacesNeedsTheCallOperatorOnPowerShell() {
        assertEquals(
            "& \"C:/Program Files/opencode/opencode.exe\" --continue",
            OpenCodeCommand.tui(
                "C:\\Program Files\\opencode\\opencode.exe",
                cont = true,
                shell = OpenCodeCommand.Shell.POWERSHELL
            )
        )
    }

    @Test
    fun windowsPathWithoutSpacesIsNotPrefixedOnPowerShell() {
        assertEquals(
            "C:/Users/me/.opencode/bin/opencode.exe --continue",
            OpenCodeCommand.tui(
                "C:\\Users\\me\\.opencode\\bin\\opencode.exe",
                cont = true,
                shell = OpenCodeCommand.Shell.POWERSHELL
            )
        )
    }

    @Test
    fun windowsPathIsMountedUnderMntForWsl() {
        assertEquals(
            "/mnt/c/Users/me/.opencode/bin/opencode.exe --continue",
            OpenCodeCommand.tui(
                "C:\\Users\\me\\.opencode\\bin\\opencode.exe",
                cont = true,
                shell = OpenCodeCommand.Shell.WSL
            )
        )
        assertEquals(
            "\"/mnt/c/Program Files/opencode/opencode.exe\" --continue",
            OpenCodeCommand.tui(
                "C:\\Program Files\\opencode\\opencode.exe",
                cont = true,
                shell = OpenCodeCommand.Shell.WSL
            )
        )
    }

    @Test
    fun shellPathIsDetected() {
        assertEquals(OpenCodeCommand.Shell.UNKNOWN, OpenCodeCommand.detectShell(null))
        assertEquals(OpenCodeCommand.Shell.UNKNOWN, OpenCodeCommand.detectShell(""))
        assertEquals(OpenCodeCommand.Shell.CMD, OpenCodeCommand.detectShell("C:\\Windows\\System32\\cmd.exe"))
        assertEquals(OpenCodeCommand.Shell.POWERSHELL, OpenCodeCommand.detectShell("powershell.exe"))
        assertEquals(
            OpenCodeCommand.Shell.POWERSHELL,
            OpenCodeCommand.detectShell("C:\\Program Files\\PowerShell\\7\\pwsh.exe")
        )
        assertEquals(
            OpenCodeCommand.Shell.POSIX,
            OpenCodeCommand.detectShell("C:\\Program Files\\Git\\bin\\bash.exe")
        )
        assertEquals(
            OpenCodeCommand.Shell.POSIX,
            OpenCodeCommand.detectShell("\"C:\\cygwin\\bin\\bash.exe\" --login -i")
        )
        assertEquals(OpenCodeCommand.Shell.WSL, OpenCodeCommand.detectShell("wsl.exe"))
        assertEquals(
            OpenCodeCommand.Shell.WSL,
            OpenCodeCommand.detectShell("C:\\Windows\\System32\\bash.exe")
        )
    }
}
