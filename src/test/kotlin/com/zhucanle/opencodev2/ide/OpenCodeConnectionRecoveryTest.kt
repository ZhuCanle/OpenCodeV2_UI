package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.intellij.history.Label
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.diff.DiffViewerService
import com.zhucanle.opencodev2.ide.integration.FakeOpenCodeServer
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.terminal.TerminalTextWriter
import com.zhucanle.opencodev2.ide.ui.OpenCodeConnectDialog.ConnectionInfo
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import com.zhucanle.opencodev2.ide.web.OpenCodeWebVirtualFile
import java.io.File
import java.nio.file.Files

class OpenCodeConnectionRecoveryTest : BasePlatformTestCase() {
    private lateinit var server: FakeOpenCodeServer
    private lateinit var manager: SessionManager
    private lateinit var service: OpenCodeService

    override fun setUp() {
        super.setUp()
        server = FakeOpenCodeServer(0).also { it.start() }
        manager = object : SessionManager(project) {
            override fun createSystemLabel(name: String): Label? = null
        }
        service = OpenCodeService(
            project, ConnectionAdapters(ui = { notifications.add(it) }, schedule = { _, job -> retries.add(job) }), manager, DiffViewerService(project),
            OpenCodeApiClient("127.0.0.1", server.activePort)
        )
    }

    override fun tearDown() {
        try {
            Disposer.dispose(service)
            Disposer.dispose(manager)
            server.stop()
        } finally {
            super.tearDown()
        }
    }

    private val retries = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    private val notifications = java.util.concurrent.LinkedBlockingQueue<Runnable>()

    private fun awaitConnection() {
        val deadline = System.currentTimeMillis() + 3000
        while (!service.connected && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(service.connected)
    }

    fun testStartupReadsInfoAndOwnershipOnlyOnce() {
        service.connectToSse()
        assertEquals(listOf("info", "session"), server.requests.filterNot { it == "event" })
    }

    fun testRejectedInfoSurfacesAuthenticationFailure() {
        server.requireAuth("opencode", "different")
        service.connectToSse()
        assertFalse(service.connected)
        assertEquals(1, notifications.size)
        assertEquals(listOf("info"), server.requests.toList())
    }

    fun testForbiddenSessionDoesNotAnnounceConnectionOrRetryWarning() {
        server.setSessions("{}", 403)
        service.connectToSse()
        retries.remove().run()
        assertEquals(1, notifications.size)
        assertFalse(service.connected)
        assertEquals(listOf("info", "session", "info", "session"), server.requests.toList())
    }

    fun testRemoteHeadlessWaitsForHandshakeAndReseedsAfterFailure() {
        server.handshakeStatus = 401
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        assertEmpty(notifications)
        retries.remove().run()
        val retry = checkNotNull(retries.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(service.connected)
        assertEquals("Only the credential warning is queued", 1, notifications.size)
        server.handshakeStatus = 200
        retry.run()
        awaitConnection()
        assertNotNull(notifications.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertNotNull(notifications.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("info", "session", "event", "info", "session", "event"), server.requests.toList())
    }

    fun testSuccessfulHttpWithJsonInsteadOfEventStreamIsNotConnected() {
        server.handshakeStatus = 202
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        retries.remove().run()
        assertNotNull(retries.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEmpty(notifications)
        assertFalse(service.connected)
    }

    fun testDisconnectDoesNotWaitForTurnIoOrPublishItsLateResult() {
        val busy = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val slow = object : SessionManager(project) {
            override fun createSystemLabel(name: String): Label? {
                busy.countDown()
                release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                done.countDown()
                return null
            }
        }
        val instance = OpenCodeService(
            project, ConnectionAdapters(), slow, initialClient = OpenCodeApiClient("127.0.0.1", server.activePort)
        )
        try {
            server.setSessions("""{"data":[{"id":"s"}]}""")
            instance.connectToSse()
            val deadline = System.currentTimeMillis() + 3000
            while (!instance.connected && System.currentTimeMillis() < deadline) Thread.sleep(10)
            server.broadcast("""{"type":"session.execution.started","data":{"sessionID":"s"}}""")
            assertTrue(busy.await(3, java.util.concurrent.TimeUnit.SECONDS))
            instance.disconnectAndReset()
            assertEquals("The EDT must not wait for the label", 1L, done.count)
            release.countDown()
            assertTrue(done.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(slow.onTurnStart("s"))
        } finally {
            release.countDown()
            Disposer.dispose(instance)
            Disposer.dispose(slow)
        }
    }

    fun testLateLocalDiscoveryAndPasteCannotReachNewRemoteWebConnection() {
        val writes = mutableListOf<String>()
        val web = mutableListOf<ServiceEndpoint>()
        var close: () -> Unit = {}
        val endpoint = ServiceEndpoint("127.0.0.1", server.activePort, "remote")
        val adapters = ConnectionAdapters(
            schedule = { _, task -> retries.add(task) },
            ui = { notifications.add(it) },
            binary = { "local-cli" },
            discover = { ServiceEndpoint("localhost", 12, "local") },
            writer = { TerminalTextWriter { writes.add(it) } },
            openWeb = { _, target, _, onClose ->
                web.add(target)
                close = onClose
                OpenCodeWebVirtualFile("Web", "http://127.0.0.1")
            }
        )
        val instance = OpenCodeService(project, adapters, manager)
        try {
            instance.processConnectionChoice(ConnectionInfo(true, "", 0, null, true, "/local"))
            retries.remove().run()
            instance.focusOrCreateTerminalAndPaste("old")
            instance.processConnectionChoice(ConnectionInfo(false, endpoint.host, endpoint.port, "remote", true, "/remote"))
            notifications.forEach { it.run() }
            notifications.clear()
            retries.remove().run()
            assertEmpty(writes)
            assertEquals(listOf(endpoint), web)
            assertEquals("/remote", manager.activeBasePath)
            server.requireAuth("opencode", "remote")
            retries.remove().run()
            val oldClose = close
            close()
            instance.focusOrCreateTerminal()
            retries.remove().run()
            notifications.remove().run()
            assertEquals(listOf(endpoint, endpoint), web)
            oldClose()
            instance.focusOrCreateTerminalAndPaste("disposed")
        } finally {
            Disposer.dispose(instance)
        }
        retries.forEach { it.run() }
        notifications.forEach { it.run() }
        assertEmpty(writes)
        assertEquals(2, web.size)
    }

    fun testDisconnectAllowsSameSessionToStartAFreshTurn() {
        assertTrue(manager.onTurnStart("session"))
        service.disconnectAndReset()
        assertTrue("An abandoned turn must not block the next task", manager.onTurnStart("session"))
    }

    fun testMalformedOwnershipResponseDoesNotOpenEventStream() {
        server.setSessions("{\"data\":{}}")
        service.connectToSse()
        assertFalse(service.connected)
        assertFalse(server.requests.contains("event"))
        server.setSessions("{\"data\":[]}")
        service.connectToSse()
        awaitConnection()
    }

    fun testStreamLossAllowsSameSessionToStartAFreshTurn() {
        service.connectToSse()
        awaitConnection()
        assertTrue(manager.onTurnStart("session"))
        loseStream()
        assertTrue(manager.onTurnStart("session"))
    }

    private fun loseStream() {
        server.closeStreams()
        assertNotNull(retries.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(service.connected)
    }

    fun testStreamLossPreservesCompletedDiffButDiscardsInFlightResponse() {
        service.connectToSse()
        awaitConnection()
        checkCompletedDiffSurvives { loseStream() }
    }

    fun testManualDisconnectPreservesCompletedDiffInCustomDirectory() {
        checkCompletedDiffSurvives { service.disconnectAndReset() }
    }

    private fun checkCompletedDiffSurvives(disconnect: () -> Unit) {
        val directory = Files.createTempDirectory("connection-pending").toFile()
        try {
            manager.activeBasePath = directory.path
            File(directory, "a.kt").writeText("AI edit")
            manager.onTurnStart("completed")
            manager.onFileEdited("completed", "a.kt")
            val snapshot = checkNotNull(manager.onTurnEnd("completed"))
                .copy(capturedBeforeContent = mapOf("a.kt" to "original"))
            val diffs = listOf(FileDiff("a.kt", "", 1, 1, "modified"))
            val pending = manager.getProcessedDiffs(diffs, snapshot).single()
            disconnect()
            assertSame(pending, manager.getDiffForFile("a.kt"))
            assertTrue(manager.isCurrentScope(pending.scopeVersion))
            assertTrue("An old API response must not replace the preserved snapshot",
                manager.getProcessedDiffs(diffs, snapshot).isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }
}
