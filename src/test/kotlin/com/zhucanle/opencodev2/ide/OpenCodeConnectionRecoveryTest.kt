package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.intellij.history.Label
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.api.models.SessionStepEndedEvent
import com.zhucanle.opencodev2.ide.diff.DiffViewerService
import com.zhucanle.opencodev2.ide.diagnostics.FailureKind
import com.zhucanle.opencodev2.ide.diagnostics.ConnectionState
import com.zhucanle.opencodev2.ide.integration.FakeOpenCodeServer
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.terminal.TerminalTextWriter
import com.zhucanle.opencodev2.ide.ui.OpenCodeConnectDialog.ConnectionInfo
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import com.zhucanle.opencodev2.ide.web.OpenCodeWebVirtualFile
import com.zhucanle.opencodev2.ide.web.WebEditorState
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

    fun testRemoteMappingScopesRequestsAndRebasesStepFiles() {
        val dir = Files.createTempDirectory("mapped").toFile()
        try {
            service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw",
                false, dir.path, "/srv/repo"))
            retries.remove().run()
            awaitConnection()
            assertEquals(listOf("directory=/srv/repo", "directory=/srv/repo"), server.workspaceQueries.toList())
            assertEquals(dir.path, manager.activeBasePath)
            manager.onTurnStart("mapped")
            service.handleEvent(SessionStepEndedEvent("mapped",
                files = listOf("/srv/repo/a.kt", "/srv/other/b.kt", "dir\\alias.kt")))
            assertEquals(setOf("a.kt"), manager.onTurnEnd("mapped")?.serverEditedFiles)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testRejectedInfoStopsRetriesAndOffersManualRecovery() {
        server.requireAuth("opencode", "different")
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "wrong", false))
        retries.remove().run()
        assertAuthenticationPaused()
        service.connectToSse()
        assertFalse(service.connected)
        assertEmpty(notifications)
        assertEquals(listOf("info"), server.requests.toList())
    }

    fun testForbiddenSessionStopsAtOwnershipProbe() {
        server.setSessions("{}", 403)
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        retries.remove().run()
        assertAuthenticationPaused()
        assertEquals(listOf("info", "session"), server.requests.toList())
    }

    private fun assertAuthenticationPaused(): Runnable {
        val warnings = captureWarnings()
        checkNotNull(notifications.poll(3, java.util.concurrent.TimeUnit.SECONDS)).run()
        assertTrue(warnings.single().contains("rejected the credentials"))
        val prompt = notifications.poll(3, java.util.concurrent.TimeUnit.SECONDS)
        assertNotNull("Offer a manual retry or a new connection", prompt)
        assertFalse(service.connected)
        assertEmpty("Rejected credentials must never be retried automatically", retries)
        return checkNotNull(prompt)
    }

    fun testRejectedHandshakeRequiresNewGenerationAndDropsStalePrompt() {
        server.handshakeStatus = 401
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        assertEmpty(notifications)
        retries.remove().run()
        val oldPrompt = assertAuthenticationPaused()
        server.handshakeStatus = 200
        server.requireAuth("opencode", "updated")
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "updated", false))
        oldPrompt.run()
        retries.remove().run()
        awaitConnection()
        assertNotNull(notifications.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEmpty(notifications)
        assertEquals(listOf("info", "session", "event", "info", "session", "event"), server.requests.toList())
    }

    fun testCredentialRevocationStopsEstablishedRemoteRecovery() {
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        retries.remove().run()
        awaitConnection()
        assertNotNull(notifications.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        server.setSessions("{}", 403)
        server.closeStreams()
        checkNotNull(retries.poll(3, java.util.concurrent.TimeUnit.SECONDS)).run()
        assertAuthenticationPaused()
        assertEquals(listOf("info", "session", "event", "info", "session"), server.requests.toList())
    }

    fun testInitialRemoteServerFailureWarnsOnceThenOffersRecovery() {
        val warnings = captureWarnings()
        server.setSessions("{}", 500)
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        retries.remove().run()
        assertFalse(service.connected)
        assertEquals("The first failure must be visible", 1, notifications.size)
        notifications.remove().run()
        assertTrue(warnings.single().contains("HTTP 500"))
        repeat(4) { retries.remove().run() }
        assertEmpty("Retries must not spam notifications", notifications)
        retries.remove().run()
        assertEquals("Repeated failures must offer recovery", 1, notifications.size)
        service.disconnectAndReset()
        notifications.forEach { it.run() }
        retries.remove().run()
        assertEquals(6, server.requests.count { it == "info" })
    }

    fun testInitialNetworkFailureWarnsWithoutReportingBadCredentials() {
        val warnings = captureWarnings()
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", closedPort, "pw", false))
        retries.remove().run()
        assertFalse(service.connected)
        notifications.remove().run()
        assertTrue(warnings.single().contains("Retrying automatically"))
        assertEquals(1, retries.size)
    }

    fun testSuccessfulRetrySuppressesQueuedInitialFailure() {
        val warnings = captureWarnings()
        server.setSessions("{}", 503)
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        retries.remove().run()
        val delayedWarning = notifications.remove()
        server.setSessions("""{"data":[]}""")
        retries.remove().run()
        awaitConnection()
        delayedWarning.run()
        assertEmpty(warnings)
    }

    private fun captureWarnings(): List<String> {
        val warnings = mutableListOf<String>()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "OpenCodeV2" && notification.type == NotificationType.WARNING) {
                    warnings.add(notification.content)
                    notification.expire()
                }
            }
        })
        return warnings
    }

    fun testDiscoveryJobFailureIsLoggedWithoutSensitiveDetails() {
        val warnings = mutableListOf<String>()
        val instance = OpenCodeService(project, ConnectionAdapters(
            schedule = { _, task -> retries.add(task) },
            binary = { "cli" },
            discover = { throw IllegalStateException("sensitive fixture") }
        ), manager)
        try {
            instance.processConnectionChoice(ConnectionInfo(true, "", 0, null, false))
            LoggedErrorProcessor.executeWith<RuntimeException>(object : LoggedErrorProcessor() {
                override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
                    warnings.add("$message $t")
                    return false
                }
            }) { retries.remove().run() }
            assertTrue(warnings.any { "IllegalStateException" in it })
            assertFalse(warnings.any { "sensitive fixture" in it })
        } finally {
            Disposer.dispose(instance)
        }
    }

    fun testSuccessfulHttpWithJsonInsteadOfEventStreamIsNotConnected() {
        server.handshakeStatus = 202
        service.processConnectionChoice(ConnectionInfo(false, "127.0.0.1", server.activePort, "pw", false))
        retries.remove().run()
        assertNotNull(retries.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("An invalid event stream must report the failure", 1, notifications.size)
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

    fun testEmptyRediscoveryRecordsFailure() = checkRediscovery(false, false)

    fun testThrowingRediscoveryRecordsFailure() = checkRediscovery(true, false)

    fun testDelayedRediscoveryCannotOverwriteRecoveredStream() = checkRediscovery(false, true)

    private fun checkRediscovery(fail: Boolean, recover: Boolean) {
        var initial = true
        val instance = OpenCodeService(project, ConnectionAdapters(
            schedule = { _, job -> retries.add(job) },
            ui = { notifications.add(it) },
            binary = { "local-cli" },
            discover = {
                if (initial) {
                    initial = false
                    ServiceEndpoint("127.0.0.1", server.activePort, "local")
                } else if (fail) error("private") else null
            },
            openWeb = { _, _, _, complete -> complete(true) }
        ), manager)
        try {
            server.setSessions("{}", 500)
            instance.processConnectionChoice(ConnectionInfo(true, "", 0, null, true))
            retries.remove().run()
            notifications.remove().run()
            repeat(3) { retries.remove().run() }
            if (recover) {
                server.setSessions("""{"data":[]}""")
                retries.remove().run()
                val deadline = System.currentTimeMillis() + 3000
                while (!instance.connected && System.currentTimeMillis() < deadline) Thread.sleep(10)
                assertTrue(instance.connected)
            }
            if (!fail) notifications.remove().run()
            val stats = instance.connectionStats()
            assertEquals(if (recover) FailureKind.CONNECTION else FailureKind.DISCOVERY, stats.failure?.kind)
            assertEquals(if (recover) ConnectionState.CONNECTED else ConnectionState.RETRY_WAIT, stats.state)
        } finally {
            Disposer.dispose(instance)
        }
    }

    fun testLateLocalRediscoveryCannotBypassAuthenticationPause() {
        val original = ServiceEndpoint("127.0.0.1", server.activePort, "original")
        val replacement = original.copy(port = 1234, password = "replacement")
        val endpoints = ArrayDeque(listOf(original, replacement))
        val opened = mutableListOf<String>()
        val instance = OpenCodeService(project, ConnectionAdapters(
            schedule = { _, job -> retries.add(job) },
            ui = { notifications.add(it) },
            binary = { "local-cli" },
            discover = { endpoints.removeFirst() },
            openWeb = { _, file, _, complete ->
                opened.add(file.targetUrl)
                complete(true)
            }
        ), manager)
        try {
            server.setSessions("{}", 500)
            instance.processConnectionChoice(ConnectionInfo(true, "", 0, null, true))
            retries.remove().run()
            notifications.remove().run()
            repeat(2) { retries.remove().run() }
            retries.remove().run() // Rediscovery has finished but its EDT publication is delayed.
            assertEmpty(endpoints)
            val publishReplacement = notifications.remove()
            server.setSessions("{}", 403)
            retries.remove().run()
            assertEquals("Credential warning and manual recovery", 2, notifications.size)
            publishReplacement.run()
            assertEquals(listOf("http://127.0.0.1:${server.activePort}"), opened)
            assertEmpty("A late endpoint must not start a new connection", retries)
        } finally {
            Disposer.dispose(instance)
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
            openWeb = { _, file, _, complete ->
                val uri = java.net.URI(file.targetUrl)
                web.add(ServiceEndpoint(uri.host, uri.port, file.getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY)))
                val check = checkNotNull(file.lifecycle).checkAfterClose()
                close = { check(WebEditorState.CLOSED) }
                complete(true)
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
