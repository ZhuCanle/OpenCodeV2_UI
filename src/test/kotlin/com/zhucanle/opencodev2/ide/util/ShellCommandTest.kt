package com.zhucanle.opencodev2.ide.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import java.io.File
import java.util.concurrent.TimeUnit

class ShellCommandTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun nativeShellsKeepLiteralArgumentsAndDirectory() {
        assumeFalse(PathUtil.isWindows())
        val dir = temp.newFolder("中文 A&B \$Team 'repo")
        val cli = File(dir, "opencode").apply {
            writeText(
                "#!/bin/sh\n" +
                    "if [ \"\$*\" = 'service status' ]; then echo http://127.0.0.1:45678; exit; fi\n" +
                    "pwd -P\nprintf '%s\\n' \"\$0\" \"\$#\" \"\$@\"\n"
            )
            check(setExecutable(true))
        }
        assertEquals(45678, OpenCodeServiceDiscovery.discover(cli.path)?.port)
        for (shell in listOf("/bin/bash", "/bin/zsh", "/bin/sh").filter { File(it).canExecute() }) {
            val command = OpenCodeCommand.tui(cli.path, true, OpenCodeCommand.detectShell(shell), dir.path)
            val result = run(listOf(shell, "-c", command))
            assertEquals(listOf(dir.canonicalPath, cli.path, "1", "--continue"), result.lines())
        }
    }

    @Test
    fun windowsWrapperAndDiscoveryUseTheSameScript() {
        assumeTrue(PathUtil.isWindows())
        val dir = temp.newFolder("中文 A&B \$Team 'repo")
        val cli = File(dir, "opencode.cmd").apply {
            writeText("@echo off\r\nif \"%1:%2:%3\"==\"service:status:\" echo http://127.0.0.1:45678\r\n" +
                "echo %1:%2:%3\r\n" +
                "if /i \"%CD%\\\"==\"%~dp0\" echo correct-root\r\n")
        }
        assertEquals(45678, OpenCodeServiceDiscovery.discover(cli.path)?.port)
        val shells = listOf(
            listOf("cmd.exe", "/d", "/c"),
            listOf("powershell.exe", "-NoProfile", "-EncodedCommand"),
            listOf("pwsh.exe", "-NoProfile", "-EncodedCommand"),
            listOf("C:/Program Files/Git/bin/bash.exe", "-s"),
            listOf("C:/cygwin64/bin/bash.exe", "-s"),
            listOf("wsl.exe", "--exec", "bash", "-s")
        )
        for (args in shells) {
            val shell = args.first()
            if (shell.contains('/') && !File(shell).exists()) continue
            if (shell == "pwsh.exe" && ProcessBuilder("where.exe", shell).start().waitFor() != 0) continue
            if (shell == "wsl.exe" && System.getenv("OPENCODE_TEST_WSL") != "1") continue
            val command = OpenCodeCommand.tui(cli.path, true, OpenCodeCommand.detectShell(shell), dir.path)
            // Avoid passing a line with embedded quotes through another CRT quoting layer.
            val result = when (args.last()) {
                "-s" -> run(args, command)
                "-EncodedCommand" -> run(args + java.util.Base64.getEncoder()
                    .encodeToString(command.toByteArray(Charsets.UTF_16LE)))
                else -> run(args + "%OPENCODE_TEST_LINE%", envLine = command)
            }
            assertTrue("$shell: $result", result.contains("--continue::") && result.contains("correct-root"))
        }
    }

    private fun run(args: List<String>, input: String? = null, envLine: String? = null): String {
        val builder = ProcessBuilder(args).redirectErrorStream(true)
        if (envLine != null) builder.environment()["OPENCODE_TEST_LINE"] = envLine
        val process = builder.start()
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { if (input != null) it.write("$input\n") }
            assertTrue(process.waitFor(20, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText().trim()
            assertEquals(output, 0, process.exitValue())
            return output
        } finally {
            process.destroyForcibly()
        }
    }
}
