package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.intellij.history.Label
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.google.gson.GsonBuilder
import com.zhucanle.opencodev2.ide.api.models.OpenCodeEvent
import com.zhucanle.opencodev2.ide.api.models.OpenCodeEventDeserializer
import com.zhucanle.opencodev2.ide.api.models.SessionCreatedEvent
import com.zhucanle.opencodev2.ide.api.models.SessionExecutionEndedEvent
import com.zhucanle.opencodev2.ide.api.models.SessionExecutionStartedEvent
import com.zhucanle.opencodev2.ide.api.models.SessionStepEndedEvent
import com.zhucanle.opencodev2.ide.diff.DiffViewerService
import com.zhucanle.opencodev2.ide.diff.DiffReviewBatch
import com.zhucanle.opencodev2.ide.diff.ReviewPendingAction
import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.session.TurnSnapshot
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Tests the session attribution of the turn events.
 *
 * `session.execution.started|succeeded|failed` carry no `location.directory` on the v2 wire, so the
 * SSE scope filter keeps them (`SseEventListener.isScopedTo`) and **every** open window receives
 * them. Without attribution a window started a turn for another project's session and then showed
 * that session's diff in its own frame — the "diff appears in the wrong project" bug.
 *
 * Ownership is seeded from the server's directory-scoped session list on connect
 * (the constructor parameter `ownedSessionIds` stands in for that list here) and extended by
 * the location-scoped `session.created` / `session.step.ended` frames.
 */
class OpenCodeServiceSessionScopeTest : BasePlatformTestCase() {

    /** Records the sessions a turn was started for; nothing else is needed for this test. */
    private class RecordingSessionManager(project: Project) : SessionManager(project) {
        val started = CopyOnWriteArrayList<String>()

        override fun onTurnStart(sessionId: String, current: () -> Boolean): Boolean {
            started.add(sessionId)
            return true
        }

        override fun onTurnEnd(sessionId: String, current: () -> Boolean): TurnSnapshot? = null

        override fun createSystemLabel(name: String): Label? = null
    }

    private lateinit var service: OpenCodeService
    private lateinit var sessionManager: RecordingSessionManager
    private lateinit var diffViewer: DiffViewerService

    override fun setUp() {
        super.setUp()
        sessionManager = RecordingSessionManager(project)
        diffViewer = DiffViewerService(project)
        service = OpenCodeService(
            project, ConnectionAdapters(),
            sessionManager,
            diffViewer,
            OpenCodeApiClient("127.0.0.1", 1),
            ownedSessionIds = listOf("ses_own")
        )
    }

    override fun tearDown() {
        try {
            Disposer.dispose(service)
        } finally {
            super.tearDown()
        }
    }

    private fun withManager(block: (SessionManager) -> Unit) {
        val dir = Files.createTempDirectory("review").toFile()
        val manager = object : SessionManager(project) {
            override fun createSystemLabel(name: String): Label? = null
        }
        try {
            manager.activeBasePath = dir.path
            dir.resolve("shared.kt").writeText("latest")
            dir.resolve("other.kt").writeText("other")
            block(manager)
        } finally {
            Disposer.dispose(manager)
            dir.deleteRecursively()
        }
    }

    fun testNewExecutionInvalidatesOnlyItsOwnPreviousResponse() = withManager { manager ->
        manager.onTurnStart("a")
        manager.onTurnStart("b")
        val first = checkNotNull(manager.onTurnEnd("a"))
        val other = checkNotNull(manager.onTurnEnd("b"))
        manager.onTurnStart("a")
        assertTrue(manager.isCurrentTurn(other))
        assertFalse(manager.isCurrentTurn(first))
    }

    fun testOnlyDeliveredUserInboxItemPinsDiffRequest() = withManager { manager ->
        val requests = LinkedBlockingQueue<String>()
        val client = object : OpenCodeApiClient("127.0.0.1", 1) {
            override fun getSessionDiff(sessionId: String, directory: String, fromMessageId: String?): List<FileDiff> {
                requests.add(fromMessageId ?: "unpinned")
                return emptyList()
            }
        }
        val service = OpenCodeService(project, ConnectionAdapters(), manager, diffViewer, client)
        val gson = GsonBuilder().registerTypeAdapter(OpenCodeEvent::class.java, OpenCodeEventDeserializer()).create()
        fun inbox(event: String, role: String) {
            val json = """{"type":"session.inbox.$event","data":{"sessionID":"ses_own",
                "inboxID":"msg_$role","item":{"type":"$role"}}}"""
            service.handleEvent(gson.fromJson(json, OpenCodeEvent::class.java))
        }
        for (role in listOf("user", "assistant")) {
            inbox("enqueued", role)
            service.handleEvent(SessionExecutionStartedEvent("ses_own"))
            inbox("delivered", role)
            service.handleEvent(SessionStepEndedEvent("ses_own", "msg_assistant"))
            service.handleEvent(SessionExecutionEndedEvent("ses_own", "succeeded"))
            assertEquals(if (role == "user") "msg_user" else "unpinned", requests.poll(5, TimeUnit.SECONDS))
        }
    }

    fun testReversedCompletionPreservesNewerFileAndIndependentOlderFile() = withManager { manager ->
        manager.onTurnStart("a")
        manager.onFileEdited("a", "shared.kt")
        manager.onFileEdited("a", "other.kt")
        manager.onTurnStart("b")
        manager.onFileEdited("b", "shared.kt")
        val older = checkNotNull(manager.onTurnEnd("a")).copy(
            capturedBeforeContent = mapOf("shared.kt" to "old", "other.kt" to "before")
        )
        val newer = checkNotNull(manager.onTurnEnd("b")).copy(capturedBeforeContent = mapOf("shared.kt" to "middle"))
        val wire = listOf(FileDiff("shared.kt", "", 1, 1, "modified"))
        val latest = manager.getProcessedDiffs(wire, newer).single()
        val late = manager.getProcessedDiffs(wire, older)
        assertSame(latest, manager.getDiffForFile("shared.kt"))
        assertEquals(listOf("other.kt"), late.map { it.file })
    }

    fun testLateStepReservesFileBeforeNewerHttpResponse() = withManager { manager ->
        manager.onTurnStart("older")
        manager.onFileEdited("older", "shared.kt")
        val older = checkNotNull(manager.onTurnEnd("older"))
        val observed = LinkedBlockingQueue<Set<String>>()
        val client = object : OpenCodeApiClient("127.0.0.1", 1) {
            override fun getSessionDiff(sessionId: String, directory: String, fromMessageId: String?): List<FileDiff> {
                observed.add(manager.currentCandidates(older))
                return emptyList()
            }
        }
        val service = OpenCodeService(project, ConnectionAdapters(), manager, diffViewer, client)
        service.handleEvent(SessionExecutionStartedEvent("ses_own"))
        service.handleEvent(SessionExecutionEndedEvent("ses_own", "succeeded"))
        service.handleEvent(SessionStepEndedEvent("ses_own", "msg_step", listOf("shared.kt")))
        assertEquals(emptySet<String>(), observed.poll(5, TimeUnit.SECONDS))
    }

    fun testReopenedReviewUsesCurrentEntriesAndReusesContentAcrossDecisions() = withManager { manager ->
        val paths = (1..100).map { "file$it.txt" }
        paths.forEach { java.io.File(manager.activeBasePath, it).writeText("after") }
        manager.onTurnStart("s")
        paths.forEach { manager.onFileEdited("s", it) }
        val snapshot = checkNotNull(manager.onTurnEnd("s"))
        val original = manager.getProcessedDiffs(emptyList(), snapshot.copy(
            capturedBeforeContent = paths.associateWith { "before" }
        ))
        assertEquals(100, original.size)
        val batch = DiffReviewBatch(original)
        val first = batch.requests(project)
        val replaced = original.first()
        val replacement = manager.getProcessedDiffs(emptyList(), snapshot.copy(
            serverEditedFiles = setOf(replaced.file), capturedBeforeContent = mapOf(replaced.file to "updated")
        )).single()
        assertEquals(99, batch.remaining(manager).size)
        val next = batch.requests(project)
        assertEquals(99, next.size)
        next.forEachIndexed { i, request ->
            assertSame(first[i + 1].contents.first(), request.contents.first())
            assertSame(first[i + 1].contents.last(), request.contents.last())
        }
        var reopened = emptyList<DiffEntry>()
        val viewer = object : DiffViewerService(project) {
            override fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int?) {
                reopened = entries
            }
        }
        val scan = ReviewPendingAction().review(manager, viewer)
        assertEmpty("Reopening must not scan and display synchronously on the EDT", reopened)
        scan.get(5, TimeUnit.SECONDS)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(100, reopened.size)
        assertSame(replacement, reopened.single { it.file == replaced.file })
        manager.clear()
        assertEmpty(batch.remaining(manager))
        assertEmpty(batch.requests(project))
    }

    fun testReopenScansOffEdtAndDropsReplacedEntriesAndSupersededRequests() = withManager { manager ->
        manager.onTurnStart("s")
        manager.onFileEdited("s", "shared.kt")
        manager.onFileEdited("s", "other.kt")
        val snapshot = checkNotNull(manager.onTurnEnd("s"))
        val original = manager.getProcessedDiffs(emptyList(), snapshot.copy(
            capturedBeforeContent = mapOf("shared.kt" to "old", "other.kt" to "before")
        ))
        val shown = mutableListOf<List<DiffEntry>>()
        val viewer = object : DiffViewerService(project) {
            override fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int?) {
                assertTrue(ApplicationManager.getApplication().isDispatchThread)
                shown.add(entries)
            }
        }
        fun scan() = viewer.reopen(manager) {
            assertFalse(ApplicationManager.getApplication().isDispatchThread)
            manager.getAllDiffEntries()
        }.get(5, TimeUnit.SECONDS)
        scan()
        scan()
        manager.getProcessedDiffs(emptyList(), snapshot.copy(
            serverEditedFiles = setOf("shared.kt"), capturedBeforeContent = mapOf("shared.kt" to "updated")
        ))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertSame(original.single { it.file == "other.kt" }, shown.single().single())
        scan()
        manager.clear()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(1, shown.size)
    }

    fun testTurnStartOfAnotherProjectIsIgnored() {
        service.handleEvent(SessionExecutionStartedEvent("ses_foreign"))

        assertEmpty("A window must not start a turn for another project's session", sessionManager.started)
    }

    fun testTurnEndOfAnotherProjectIsIgnored() {
        service.handleEvent(SessionExecutionEndedEvent("ses_foreign", "succeeded"))

        assertEmpty("A window must not end (and diff) another project's session", sessionManager.started)
    }

    fun testTurnStartOfAnOwnedSessionIsHandled() {
        service.handleEvent(SessionExecutionStartedEvent("ses_own"))

        assertEquals(listOf("ses_own"), sessionManager.started.toList())
    }

    fun testCreatedSessionIsAdopted() {
        // `session.created` is location-scoped, so receiving it proves the session is ours even
        // when it was created after the connection seeded the ownership list.
        service.handleEvent(SessionCreatedEvent("ses_new"))
        service.handleEvent(SessionExecutionStartedEvent("ses_new"))

        assertEquals(listOf("ses_new"), sessionManager.started.toList())
    }

    fun testStepEndedAdoptsTheSession() {
        // `session.step.ended` is location-scoped as well: it re-adopts a session after a reconnect.
        service.handleEvent(SessionStepEndedEvent("ses_resumed", files = emptyList()))
        service.handleEvent(SessionExecutionStartedEvent("ses_resumed"))

        assertEquals(listOf("ses_resumed"), sessionManager.started.toList())
    }
}
