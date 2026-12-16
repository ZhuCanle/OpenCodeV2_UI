package com.zhucanle.opencodev2.ide

import org.junit.Assert.assertTrue
import org.junit.Test
import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.zhucanle.opencodev2.ide.connection.ConnectionManager
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import org.junit.Assert.assertEquals
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.openapi.util.Disposer
import com.zhucanle.opencodev2.ide.ui.OpenCodeConnectDialog.ConnectionInfo
import com.zhucanle.opencodev2.ide.web.OpenCodeWebVirtualFile
import com.zhucanle.opencodev2.ide.web.WebModeSupport
import com.zhucanle.opencodev2.ide.web.WebEditorState

class DelayedConnectionUiTest : BasePlatformTestCase() {
    fun testTerminalModeQueuesTheLocalTuiWithoutAnEditorAttempt() {
        val jobs = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val service = OpenCodeService(project, ConnectionAdapters(
            ui = ui::addLast, schedule = { _, job -> jobs.add(job) },
            binary = { "/cli" }, discover = { ServiceEndpoint("localhost", 1234, "local") },
            openWeb = { _, _, _, _ -> error("Unexpected Web attempt") }
        ))
        try {
            service.processConnectionChoice(ConnectionInfo(true, "", 0, null, false, project.basePath))
            jobs.removeFirst().run()
            ui.removeFirst().run()
            assertEquals(2, jobs.size)
        } finally {
            Disposer.dispose(service)
        }
    }

    fun testMissingWebEditorOn242ReportsFailureAsynchronouslyAndReleasesCredentials() {
        val file = OpenCodeWebVirtualFile("Web", "http://example.invalid:1234")
        val results = mutableListOf<Boolean>()
        file.register("secret", { error("Unexpected recreation") }) { error("Unexpected close") }
        try {
            WebModeSupport.openWebTab(project, file, { true }, results::add)
            assertEmpty(results)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(listOf(false), results)
            assertNull(file.lifecycle)
            assertNull(file.getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY))
        } finally {
            WebModeSupport.close(project, file)
        }
    }

    fun testFailedRecreationReleasesTheOriginalWebTabAndFallsBackOnce() {
        val jobs = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        lateinit var tab: OpenCodeWebVirtualFile
        val service = OpenCodeService(project, ConnectionAdapters(
            ui = ui::addLast, schedule = { _, job -> jobs.add(job) },
            binary = { "/cli" }, discover = { ServiceEndpoint("localhost", 1234, "local") },
            openWeb = { _, file, _, result -> tab = file; result(true) }
        ))
        try {
            service.processConnectionChoice(ConnectionInfo(true, "", 0, null, true, project.basePath))
            jobs.removeFirst().run()
            ui.removeFirst().run()
            assertEquals(1, jobs.size)
            val lifecycle = checkNotNull(tab.lifecycle)
            val stale = lifecycle.checkAfterClose()
            lifecycle.editorCreated()
            stale(WebEditorState.FAILED)
            lifecycle.checkAfterClose()(WebEditorState.LIVE)
            assertEquals("local", tab.getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY))
            val lastGoodPaneClosed = lifecycle.checkAfterClose()
            lastGoodPaneClosed(WebEditorState.FAILED)
            lastGoodPaneClosed(WebEditorState.FAILED)
            assertNull(tab.lifecycle)
            assertNull(tab.getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY))
            assertEquals(2, jobs.size)
        } finally {
            Disposer.dispose(service)
        }
    }

    fun testDelayedFailureFallsBackOnceOnlyForCurrentLocalConnection() {
        val jobs = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val results = mutableListOf<(Boolean) -> Unit>()
        val files = mutableListOf<OpenCodeWebVirtualFile>()
        val service = OpenCodeService(project, ConnectionAdapters(
            ui = ui::addLast, schedule = { _, job -> jobs.add(job) },
            binary = { "/cli" }, discover = { ServiceEndpoint("localhost", 1234, "local") },
            openWeb = { _, file, _, result -> files.add(file); results.add(result) }
        ))
        try {
            val local = ConnectionInfo(true, "", 0, null, true, project.basePath)
            service.processConnectionChoice(local)
            jobs.removeFirst().run()
            ui.removeFirst().run()
            assertEquals(1, jobs.size) // SSE only
            jobs.clear()
            service.processConnectionChoice(ConnectionInfo(false, "remote", 4321, "secret", true, project.basePath))
            assertNull(files.first().getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY))
            results.first()(false)
            results.last()(false)
            assertEquals("http://remote:4321", files.last().targetUrl)
            assertNull(files.last().getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY))
            assertEquals(1, jobs.size) // no local launch or discovery
            assertEquals(1, ui.size) // remote failure notification
            ui.clear()
            jobs.clear()
            service.processConnectionChoice(local)
            jobs.removeFirst().run()
            ui.removeFirst().run()
            results.last()(false)
            results.last()(false)
            assertEquals(2, jobs.size) // SSE + one TUI launch
        } finally {
            Disposer.dispose(service)
        }
    }
}

class OpenCodeServiceConnectionUiTest {

    @Test
    fun switchingToRemoteWebDropsQueuedDiscoveryPasteAndCloseCallbacks() {
        val ui = ArrayDeque<Runnable>()
        val jobs = ArrayDeque<Runnable>()
        val manager = ConnectionManager(ConnectionAdapters(ui = ui::addLast, schedule = { _, task ->
            jobs.addLast(task)
        })) { false }
        val effects = mutableListOf<String>()
        val local = manager.begin(local = true, web = false, directory = "/local")
        manager.worker(local) {
            manager.ui(local) { effects.add("discovered") }
        }
        jobs.removeFirst().run()
        manager.worker(local, 100) { effects.add("pasted") }
        manager.ui(local) { effects.add("closed") }
        val endpoint = ServiceEndpoint("remote", 42, "secret")
        val remote = manager.begin(false, true, "/remote", endpoint)
        jobs.removeFirst().run()
        ui.forEach { it.run() }
        ui.clear()
        assertTrue(effects.isEmpty())
        val restored = manager.restart(remote)
        assertEquals(endpoint, restored.endpoint)
        assertEquals("/remote", restored.directory)
        assertTrue(restored.web && !restored.local)
        manager.ui(restored) { effects.add("opened") }
        manager.worker(restored) { effects.add("reconnected") }
        manager.dispose()
        jobs.removeFirst().run()
        ui.removeFirst().run()
        assertTrue(effects.isEmpty())
    }

}
