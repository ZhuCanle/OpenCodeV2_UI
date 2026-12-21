package com.zhucanle.opencodev2.ide.diagnostics

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService

import com.zhucanle.opencodev2.ide.OpenCodeService
import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.zhucanle.opencodev2.ide.diff.DiffViewerService
import com.zhucanle.opencodev2.ide.integration.FakeOpenCodeServer
import com.zhucanle.opencodev2.ide.session.CacheStats
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.session.TurnSnapshot
import com.zhucanle.opencodev2.ide.session.VfsStats
import com.zhucanle.opencodev2.ide.terminal.TerminalEngineChoice.CLASSIC
import com.zhucanle.opencodev2.ide.terminal.TerminalEngineChoice.REWORKED
import com.zhucanle.opencodev2.ide.terminal.TerminalFallback
import com.zhucanle.opencodev2.ide.terminal.TerminalStatus
import com.zhucanle.opencodev2.ide.ui.OpenCodeConnectDialog.ConnectionInfo

import java.awt.datatransfer.DataFlavor
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.swing.Action
import javax.swing.JScrollPane
import javax.swing.JTextArea

class OpenCodeDiagnosticsTest : BasePlatformTestCase() {
    // Each project exposes only already-created services. Any eager lookup fails the test.
    private fun scope(vararg services: Any): Project = Proxy.newProxyInstance(
        Project::class.java.classLoader, arrayOf(Project::class.java)
    ) { _, method, args ->
        when (method.name) {
            "getServiceIfCreated" -> services.singleOrNull { (args[0] as Class<*>).isInstance(it) }
            "isDisposed" -> false
            else -> error("Unexpected project access: ${method.name}")
        }
    } as Project

    fun testOpeningWithoutServices() {
        val text = OpenCodeDiagnostics(scope()).snapshot().render()
        assertTrue(text.contains("CLI version: unavailable"))
        assertTrue(text.contains("Actual engine: unavailable"))
        assertTrue(text.contains("Last failure: unavailable"))
    }

    fun testCopyExcludesSensitiveData() {
        for (secret in listOf("/home/private", "https://host", "ses_private", "token", "fatal: error", "body\nvalue")) {
            val report = DiagnosticsSnapshot("1.2.3+$secret", secret, ConnectionStats(version = "2.0.0-$secret")).render()
            assertFalse(report.contains(secret))
            assertTrue(report.contains("CLI version: unavailable"))
        }
    }

    fun testEngineFallbackAndMetrics() {
        val text = DiagnosticsSnapshot("1.4.0-SNAPSHOT", "2024.2.6", ConnectionStats(version = "2.0.29"),
            TerminalStatus(REWORKED, CLASSIC, TerminalFallback.API_UNAVAILABLE),
            vfs = VfsStats(10, 7, 3), cache = CacheStats(4, 123, 456)).render()
        for (line in listOf("Plugin version: 1.4.0-SNAPSHOT", "IDE version: 2024.2.6", "CLI version: 2.0.29",
            "Configured engine: REWORKED", "Actual engine: CLASSIC", "Fallback: API_UNAVAILABLE",
            "VFS received: 10", "VFS filtered: 7", "VFS effective: 3", "Snapshot count: 4",
            "Estimated bytes: 123", "Limit bytes: 456")) assertTrue(line, line in text.lines())
    }

    fun testDialogCopiesDisplayedSnapshotUntilRefresh() {
        val service = project.getServiceIfCreated(OpenCodeService::class.java)
        val dialog = DiagnosticsDialog(project)
        try {
            fun hook(name: String) = dialog.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(dialog)
            val area = (hook("createCenterPanel") as JScrollPane).viewport.view as JTextArea
            val actions = (hook("createActions") as Array<*>).filterIsInstance<Action>()
            val copy = actions.single { it.getValue(Action.NAME) == "Copy Diagnostics" }
            val refresh = actions.single { it.getValue(Action.NAME) == "Refresh" }
            fun loaded() {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!refresh.isEnabled && System.nanoTime() < deadline) {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    Thread.sleep(10)
                }
                assertTrue(refresh.isEnabled && copy.isEnabled)
            }
            loaded()
            assertSame(service, project.getServiceIfCreated(OpenCodeService::class.java))
            val original = area.text
            assertTrue(original.contains("CLI version: unavailable"))
            val manager = SessionManager(project)
            project.replaceService(SessionManager::class.java, manager, testRootDisposable)
            val expired = DiffEntry("private.txt", FileDiff("private.txt", "secret", 1, 0, "added"))
            assertFalse(await { manager.acceptDiff(expired, it) })
            copy.actionPerformed(null)
            assertEquals(original, CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor))
            refresh.actionPerformed(null)
            loaded()
            assertTrue(area.text.contains("Snapshot count: 0"))
            assertTrue(area.text.contains("Last failure: ACCEPT_EXPIRED"))
            assertFalse(area.text.contains("private.txt"))
            assertFalse(area.text.contains("secret"))
            copy.actionPerformed(null)
            assertEquals(area.text, CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor))
        } finally {
            Disposer.dispose(dialog.disposable)
        }
    }

    fun testDiscoveryExceptionIsCategorizedWithoutRawError() {
        val jobs = ArrayDeque<Runnable>()
        val manager = SessionManager(project)
        val service = OpenCodeService(project, ConnectionAdapters(
            binary = { "cli" }, discover = { error("private path") }, schedule = { _, job -> jobs.add(job) }
        ), manager)
        try {
            service.processConnectionChoice(ConnectionInfo(true, "", 0, null, false))
            jobs.removeFirst().run()
            val report = OpenCodeDiagnostics(scope(service, manager)).snapshot().render()
            assertTrue(report.contains("Connection: FAILED"))
            assertTrue(report.contains("Last failure: DISCOVERY"))
            assertFalse(report.contains("private path"))
        } finally {
            Disposer.dispose(service)
            Disposer.dispose(manager)
        }
    }

    fun testRetryOnlyCountsStartedAttempts() {
        val server = FakeOpenCodeServer(0).also { it.start() }
        val jobs = ArrayDeque<Runnable>()
        val manager = SessionManager(project)
        val service = OpenCodeService(project, ConnectionAdapters(ui = {}, schedule = { _, job -> jobs.add(job) }),
            manager, DiffViewerService(project), OpenCodeApiClient("127.0.0.1", server.activePort))
        try {
            val diagnostics = OpenCodeDiagnostics(scope(service, manager))
            server.setSessions("{}", 500)
            service.connectToSse()
            val failed = diagnostics.snapshot().render()
            assertTrue(failed.contains("Retries: 0"))
            assertTrue(failed.contains("Last failure: CONNECTION"))
            assertTrue(failed.contains("CLI version: 2.0.29"))
            service.connectToSse()
            assertTrue(diagnostics.snapshot().render().contains("Retries: 1"))
            jobs.removeFirst().run()
            assertTrue(diagnostics.snapshot().render().contains("Retries: 1"))
            jobs.removeFirst().run()
            assertTrue(diagnostics.snapshot().render().contains("Retries: 2"))
            service.disconnectAndReset()
            jobs.removeFirst().run()
            val reset = diagnostics.snapshot().render()
            assertTrue(reset.contains("Retries: 2"))
            assertTrue(reset.contains("CLI version: unavailable"))
            assertEquals(3, server.requests.count { it == "info" })
        } finally {
            Disposer.dispose(service)
            Disposer.dispose(manager)
            server.stop()
        }
    }

    fun testRefreshAndProjectIsolationAcrossReviewOutcomes() {
        val dir = Files.createTempDirectory("private-review").toFile().canonicalFile
        val manager = SessionManager(project)
        val other = SessionManager(project)
        try {
            VfsRootAccess.allowRootAccess(testRootDisposable, dir.path)
            manager.activeBasePath = dir.path
            assertEquals(0, ProcessBuilder("git", "init", "-q").directory(dir).start().waitFor())
            fun pending(name: String) = dir.resolve(name).run {
                writeText("private content")
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(this)
                val files = setOf(name)
                manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")),
                    TurnSnapshot(1, files, files, files, emptySet(), null)).single()
            }
            val diagnostics = OpenCodeDiagnostics(scope(manager))
            val first = pending("secret.txt")
            val second = pending("another.txt")
            val before = diagnostics.snapshot()
            assertTrue(await { manager.acceptDiff(first, it) })
            assertFalse(await { manager.acceptDiff(first, it) })
            assertTrue(await { manager.rejectDiff(second, it) })
            assertFalse(await { manager.rejectDiff(second, it) })
            manager.clear()
            val text = diagnostics.snapshot().render()
            assertTrue(before.render().contains("Pending reviews: 2"))
            assertTrue(text.contains("Pending reviews: 0"))
            assertTrue(text.contains("Accept success/failure: 1/1"))
            assertTrue(text.contains("Reject success/failure: 1/1"))
            assertTrue(text.contains("Last failure: REJECT"))
            assertFalse(before.render().contains("secret.txt"))
            assertFalse(text.contains("private"))
            val isolated = OpenCodeDiagnostics(scope(other)).snapshot().render()
            assertTrue(isolated.contains("Accept success/failure: 0/0"))
            assertTrue(isolated.contains("Last failure: unavailable"))
        } finally {
            Disposer.dispose(manager)
            Disposer.dispose(other)
            dir.deleteRecursively()
        }
    }

    private fun await(start: ((Boolean) -> Unit) -> Unit): Boolean {
        var result: Boolean? = null
        start { result = it }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (result == null && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
        return checkNotNull(result)
    }
}
