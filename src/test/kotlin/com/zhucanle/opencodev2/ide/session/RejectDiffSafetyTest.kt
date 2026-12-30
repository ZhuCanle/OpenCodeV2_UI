package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.impl.DiffWindow
import com.intellij.history.ByteContent
import com.intellij.history.Label
import com.intellij.openapi.application.ApplicationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileEvent
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.zhucanle.opencodev2.ide.OpenCodeService
import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.api.models.SessionExecutionEndedEvent
import com.zhucanle.opencodev2.ide.api.models.SessionExecutionStartedEvent
import com.zhucanle.opencodev2.ide.api.models.SessionStepEndedEvent
import com.zhucanle.opencodev2.ide.diff.DiffViewerService
import com.zhucanle.opencodev2.ide.diff.DiffReviewBatch
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RejectDiffSafetyTest : BasePlatformTestCase() {
    private lateinit var manager: SessionManager
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        manager = SessionManager(project)
        directory = Files.createTempDirectory("reject-safety").toFile().canonicalFile
        manager.activeBasePath = directory.path
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, directory.path)
    }

    override fun tearDown() {
        try {
            Disposer.dispose(manager)
            directory.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun reject(entry: DiffEntry): Boolean {
        return awaitResult { manager.rejectDiff(entry, it) }
    }

    private fun createFile(name: String, content: String): VirtualFile {
        val file = File(directory, name).apply {
            parentFile.mkdirs()
            writeText(content)
        }
        return checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file))
    }

    fun testRejectPreservesLaterSavedEdit() {
        val file = createFile("saved.txt", "AI edit")
        val entry = pending(file.name, "modified")
        runWriteAction { VfsUtil.saveText(file, "later user edit") }
        assertFalse(reject(entry))
        assertEquals("later user edit", VfsUtil.loadText(file))
    }

    private fun saveUserEdit(file: VirtualFile) {
        val documents = FileDocumentManager.getInstance()
        val document = checkNotNull(documents.getDocument(file))
        WriteCommandAction.runWriteCommandAction(project, "Edit file", null, Runnable {
            document.setText("saved by user")
        })
        documents.saveDocument(document)
        assertEquals("saved by user", File(file.path).readText())
    }

    fun testSavedEditAfterEndExcludesLateClaimDuringConcurrentExecution() {
        val file = createFile("late.txt", "AI edit")
        val other = createFile("other.txt", "independent edit")
        manager.onTurnStart("a")
        manager.onFileEdited("a", other.name)
        val ended = checkNotNull(manager.onTurnEnd("a"))
        manager.onTurnStart("b")
        saveUserEdit(file)
        val late = ended.copy(
            serverEditedFiles = setOf(file.name, other.name),
            capturedBeforeContent = mapOf(file.name to "original", other.name to "original")
        )
        manager.reserveStepFiles(late)
        assertEquals(listOf(other.name), manager.getProcessedDiffs(emptyList(), late).map { it.file })
        assertNull(manager.getDiffForFile(file.name))
        assertTrue(file.name in checkNotNull(manager.onTurnEnd("b")).userEditedFiles)
    }

    fun testSavedEditAfterCandidateSelectionCannotBecomeRejectable() {
        val file = createFile("fetch.txt", "AI edit")
        manager.onTurnStart("s")
        manager.onFileEdited("s", file.name)
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(
            capturedBeforeContent = mapOf(file.name to "original")
        )
        assertEquals(setOf(file.name), manager.currentCandidates(snapshot))
        saveUserEdit(file)
        assertEmpty(manager.getProcessedDiffs(emptyList(), snapshot))
        assertNull(manager.getDiffForFile(file.name))
    }

    fun testDotClaimAndAbsoluteWirePathCannotBypassSavedEdit() {
        val file = createFile(" file.txt", "AI edit")
        manager.onTurnStart("s")
        manager.onFileEdited("s", "./${file.name}")
        val snapshot = checkNotNull(manager.onTurnEnd("s"))
        saveUserEdit(file)
        val wire = listOf(FileDiff("./${file.name}", "", 1, 1, "modified"))
        assertEmpty(manager.getProcessedDiffs(wire, snapshot))
        assertNull(manager.getDiffForFile("./${file.name}"))
        assertEquals(setOf(file.name), snapshot.serverEditedFiles)
        manager.onTurnStart("next")
        manager.onFileEdited("next", "./${file.name}")
        val next = checkNotNull(manager.onTurnEnd("next")).copy(
            baselineLabel = null, knownFileStates = emptyMap(), vfsChangedFiles = emptySet()
        )
        val entry = manager.getProcessedDiffs(listOf(wire.single().copy(file = file.path)), next).single()
        assertSame(entry, manager.getDiffForFile("./${file.name}"))
        assertSame(entry, manager.getDiffForFile(file.path))
        assertNull(manager.getDiffForFile("file.txt"))
    }

    fun testRejectAfterAcceptCannotRestoreRemovedPendingEntry() {
        git("init")
        val file = createFile("accepted.txt", "AI edit")
        val entry = pending(file.name, "modified")
        assertTrue(accept(entry))
        assertNull(manager.getDiffForFile(file.name))
        assertFalse(reject(entry))
        assertEquals("AI edit", File(file.path).readText())
    }

    fun testRefreshTargetsLiteralNameInsteadOfCommandArgument() {
        val literal = if (File.separatorChar == '\\') " file.txt" else "\"file.txt\""
        val target = createFile(literal, "old")
        val other = createFile("file.txt", "old")
        File(target.path).writeText("updated literal")
        File(other.path).writeText("different sibling")
        val service = OpenCodeService(project)
        try {
            val refreshed = awaitResult { done ->
                ApplicationManager.getApplication().executeOnPooledThread {
                    service.forceVfsRefresh(setOf(literal), directory.path)
                    ApplicationManager.getApplication().invokeLater { done(true) }
                }
            }
            assertTrue(refreshed)
            assertEquals("updated literal".length.toLong(), target.length)
        } finally {
            Disposer.dispose(service)
        }
    }

    fun testRejectRequiresExactPublishedObject() {
        val file = createFile("identity.txt", "AI edit")
        val entry = pending(file.name, "modified")
        assertFalse(reject(entry.copy()))
        assertSame(entry, manager.getDiffForFile(file.name))
        assertEquals("AI edit", File(file.path).readText())
    }

    fun testLateCreationSurvivesAnotherSessionStartingBeforeRefresh() = checkLateCreation(true)

    fun testLateCreationSurvivesAnotherSessionStartingAfterRefresh() = checkLateCreation(false)

    private fun checkLateCreation(startBeforeRefresh: Boolean) {
        val name = "late.txt"
        val parent = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory))
        assertTrue(parent.children.isEmpty())
        manager.onTurnStart("a")
        manager.onFileEdited("a", name)
        val snapshot = checkNotNull(manager.onTurnEnd("a")).copy(baselineLabel = null)
        if (startBeforeRefresh) manager.onTurnStart("b")
        createFile(name, "AI edit")
        if (!startBeforeRefresh) manager.onTurnStart("b")
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        assertTrue(entry.isNewFile)
        assertFalse(name in checkNotNull(manager.onTurnEnd("b")).aiCreatedFiles)
        assertTrue(reject(entry))
    }

    fun testNewerClaimCannotBorrowAnotherExecutionsCreation() {
        val name = "overlap.txt"
        assertTrue(checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory)).children.isEmpty())
        manager.onTurnStart("a")
        manager.onFileEdited("a", name)
        val older = checkNotNull(manager.onTurnEnd("a"))
        manager.onTurnStart("b")
        createFile(name, "other session")
        manager.onFileEdited("b", name)
        val newer = checkNotNull(manager.onTurnEnd("b")).copy(baselineLabel = null, knownFileStates = emptyMap())
        val wire = listOf(FileDiff(name, "", 1, 0, "added"))
        assertEmpty(manager.getProcessedDiffs(wire, older))
        val entry = manager.getProcessedDiffs(wire, newer).single()
        assertFalse(entry.isNewFile)
        assertFalse(reject(entry))
        assertEquals("other session", File(directory, name).readText())
    }

    fun testAmbiguousCreationCannotAuthorizeDeletion() = checkUnattributedCreation(false)

    fun testReleasedClaimCannotDonateDelayedCreationToNextTurn() = checkUnattributedCreation(true)

    private fun checkUnattributedCreation(releaseFirst: Boolean) {
        val name = "ambiguous.txt"
        assertTrue(checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory)).children.isEmpty())
        manager.onTurnStart("a")
        manager.onFileEdited("a", name)
        val first = checkNotNull(manager.onTurnEnd("a"))
        if (releaseFirst) manager.finishReview(first)
        manager.onTurnStart("b")
        if (!releaseFirst) manager.onFileEdited("b", name)
        createFile(name, "unattributed")
        if (releaseFirst) manager.onFileEdited("b", name)
        val second = checkNotNull(manager.onTurnEnd("b")).copy(baselineLabel = null, knownFileStates = emptyMap())
        val entry = manager.getProcessedDiffs(
            listOf(FileDiff(name, "", 1, 0, "added")), second, extraAiCreatedFiles = setOf(name)
        ).single()
        assertFalse(entry.isNewFile)
        assertFalse(reject(entry))
        assertEquals("unattributed", File(directory, name).readText())
    }

    fun testIdeCreatedFileIsNotRefreshEvidence() {
        val parent = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory))
        val name = "mine.txt"
        manager.onTurnStart("s")
        manager.onFileEdited("s", name)
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(baselineLabel = null)
        runWriteAction { parent.createChildData(this, name) }
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        assertFalse(entry.isNewFile)
        assertFalse(reject(entry))
        assertTrue(File(directory, name).exists())
    }

    fun testSavedEditBetweenDiskReadAndPublicationVetoesEntry() {
        val file = createFile("publish.txt", "AI edit")
        manager.onTurnStart("s")
        manager.onFileEdited("s", file.name)
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(
            baselineLabel = object : Label by Label.NULL_INSTANCE {
                override fun getByteContent(path: String): ByteContent {
                    saveUserEdit(file)
                    return ByteContent(false, "original".toByteArray())
                }
            }
        )
        val entries = manager.getProcessedDiffs(listOf(FileDiff(file.name, "", 1, 1, "modified")), snapshot)
        assertEquals("saved by user", File(file.path).readText())
        assertEmpty(entries)
        assertNull(manager.getDiffForFile(file.name))
    }

    fun testExternalDocumentReloadDuringReviewIsNotAUserEdit() {
        val file = createFile("reload.txt", "before")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
        manager.onTurnStart("s")
        manager.onFileEdited("s", file.name)
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(
            capturedBeforeContent = mapOf(file.name to "before")
        )
        File(file.path).writeText("AI edit")
        file.refresh(false, false)
        assertEquals("AI edit", document.text)
        assertEquals("AI edit", manager.getProcessedDiffs(emptyList(), snapshot).single().resolvedAfter)
    }

    fun testReviewCleanupOnlyReleasesItsOwnExecutionAndScope() {
        fun turn(session: String): TurnSnapshot {
            assertTrue(manager.onTurnStart(session))
            return checkNotNull(manager.onTurnEnd(session))
        }
        val first = turn("s")
        val concurrent = turn("other")
        val next = turn("s")
        manager.finishReview(first)
        assertFalse(manager.isCurrentTurn(first))
        assertTrue(manager.isCurrentTurn(next))
        manager.finishReview(next)
        assertFalse(manager.isCurrentTurn(next))
        assertTrue(manager.isCurrentTurn(concurrent))
        manager.clear()
        val reset = turn("s")
        manager.finishReview(first)
        assertTrue(manager.isCurrentTurn(reset))
        assertFalse(manager.isCurrentTurn(concurrent))
        manager.abandonActiveTurns()
        assertFalse(manager.isCurrentTurn(reset))
    }

    fun testReviewTracksEditsDuringHttpAndUntilEdtThenReleases() {
        val duringFetch = createFile("during.txt", "AI edit")
        val beforeDisplay = createFile("queued.txt", "AI edit")
        val untouched = createFile("untouched.txt", "AI edit")
        val names = listOf(duringFetch.name, beforeDisplay.name, untouched.name)
        lateinit var snapshot: TurnSnapshot
        Disposer.dispose(manager)
        manager = object : SessionManager(project) {
            override fun onTurnEnd(sessionId: String, current: () -> Boolean): TurnSnapshot {
                snapshot = checkNotNull(super.onTurnEnd(sessionId, current)).copy(
                    capturedBeforeContent = names.associateWith { "original" }
                )
                return snapshot
            }
        }.apply { activeBasePath = directory.path }
        val fetching = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val client = object : OpenCodeApiClient("127.0.0.1", 1) {
            override fun getSessionDiff(sessionId: String, directory: String, fromMessageId: String?): List<FileDiff> {
                fetching.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                return names.map { FileDiff(it, "", 1, 1, "modified") }
            }
        }
        val shown = mutableListOf<String>()
        val viewer = object : DiffViewerService(project) {
            override fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int?) {
                shown.addAll(entries.map { it.file })
            }
        }
        val callbacks = LinkedBlockingQueue<Runnable>()
        val service = OpenCodeService(project, ConnectionAdapters(ui = { callbacks.add(it) }), manager, viewer, client)
        try {
            service.handleEvent(SessionExecutionStartedEvent("s"))
            service.handleEvent(SessionStepEndedEvent("s", "step", names))
            service.handleEvent(SessionExecutionEndedEvent("s", "succeeded"))
            callbacks.clear() // Ignore the outcome notification.
            assertTrue(fetching.await(5, TimeUnit.SECONDS))
            saveUserEdit(duringFetch)
            resume.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (callbacks.isEmpty() && System.nanoTime() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(10)
            }
            val display = checkNotNull(callbacks.poll())
            assertNull(manager.getDiffForFile(duringFetch.name))
            assertNotNull(manager.getDiffForFile(beforeDisplay.name))
            saveUserEdit(beforeDisplay)
            assertNull(manager.getDiffForFile(beforeDisplay.name))
            display.run()
            assertEquals(listOf(untouched.name), shown)
            assertFalse(manager.isCurrentTurn(snapshot))
            assertNotNull(manager.getDiffForFile(untouched.name))
        } finally {
            resume.countDown()
            Disposer.dispose(service)
        }
    }

    fun testRejectPreservesSameSizeRewriteBeforeRestore() = checkLateRewrite(created = false)

    fun testRejectPreservesSameSizeRewriteBeforeDelete() = checkLateRewrite(created = true)

    fun testFinalComparisonAllowsEdtProgressAndProtectsDocument() = checkSlowComparison(switchScope = false)

    fun testScopeSwitchDuringFinalComparisonCancelsRejectAndReleasesDocument() =
        checkSlowComparison(switchScope = true)

    private fun checkSlowComparison(switchScope: Boolean) {
        val vf = createFile("slow.txt", "AI edit")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(vf))
        val app = ApplicationManager.getApplication()
        val eventProcessed = CountDownLatch(1)
        var protectedOnEdt = false
        var comparisons = 0
        Disposer.dispose(manager)
        manager = object : SessionManager(project) {
            override fun matchesDiskBytes(target: Path, expected: ByteArray): Boolean {
                comparisons++
                if (app.isDispatchThread || app.isReadAccessAllowed) return false
                if (comparisons == 2) {
                    app.invokeLater {
                        // Acquiring the session lock must also be possible while the worker is stalled.
                        activeBasePath = if (switchScope) File(directory, "other").path else directory.path
                        protectedOnEdt = !document.isWritable
                        eventProcessed.countDown()
                    }
                    if (!eventProcessed.await(3, TimeUnit.SECONDS)) return false
                }
                return super.matchesDiskBytes(target, expected)
            }
        }.apply { activeBasePath = directory.path }
        val entry = pending(vf.name, "modified")
        assertEquals(!switchScope, reject(entry))
        assertTrue(protectedOnEdt)
        assertTrue(document.isWritable)
        val expected = if (switchScope) "AI edit" else "original"
        assertEquals(expected, document.text)
        assertEquals(expected, File(vf.path).readText())
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith(".opencode-") })
    }

    fun testRejectRefusesTemporaryRewriteDuringTargetComparison() {
        val vf = createFile("restore.txt", "AI edit")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(vf))
        var rewritten = false
        Disposer.dispose(manager)
        manager = object : SessionManager(project) {
            override fun matchesDiskBytes(target: Path, expected: ByteArray): Boolean {
                if (target == File(vf.path).toPath()) {
                    directory.listFiles().orEmpty().singleOrNull { it.name.startsWith(".opencode-") }?.let {
                        val time = Files.getLastModifiedTime(it.toPath())
                        it.writeText("tampered")
                        Files.setLastModifiedTime(it.toPath(), time)
                        rewritten = true
                    }
                }
                return super.matchesDiskBytes(target, expected)
            }
        }.apply { activeBasePath = directory.path }
        val entry = pending(vf.name, "modified")
        val result = reject(entry)
        assertTrue(rewritten)
        assertEquals("AI edit", File(vf.path).readText())
        assertFalse(result)
        assertTrue(document.isWritable)
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith(".opencode-") })
    }

    fun testAddedWithoutCreationCannotTruncateOrStageAnUnknownOriginal() {
        git("init")
        val vf = createFile("unknown.txt", "AI edit")
        val snapshot = TurnSnapshot(1, emptySet(), setOf(vf.name), emptySet(), emptySet(), null)
        val entry = manager.getProcessedDiffs(listOf(FileDiff(vf.name, "", 1, 0, "added")), snapshot).single()
        assertFalse(reject(entry))
        assertFalse(accept(entry))
        assertEquals("AI edit", File(vf.path).readText())
        assertEquals("", git("ls-files"))
    }

    fun testLateCreationDoesNotDeleteAnOriginallyEmptyFile() {
        val vf = createFile("empty.txt", "AI edit")
        val snapshot = TurnSnapshot(1, emptySet(), setOf(vf.name), emptySet(), emptySet(), null,
            knownFileStates = mapOf(vf.name to ""))
        val entry = manager.getProcessedDiffs(listOf(FileDiff(vf.name, "", 1, 0, "added")), snapshot,
            extraAiCreatedFiles = setOf(vf.name)).single()
        assertEquals("modified", entry.diff.status)
        assertTrue(reject(entry))
        assertEquals("", File(vf.path).readText())
    }

    fun testLateDeleteThenCreateCannotProveANewFile() {
        val old = createFile("replacement.txt", "unknown original")
        val name = old.name
        manager.onTurnStart("s")
        manager.onFileEdited("s", name)
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(baselineLabel = null, knownFileStates = emptyMap())
        runWriteAction { old.delete(this) }
        val replacement = createFile(name, "AI edit")
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        assertFalse(reject(entry))
        assertEquals("AI edit", File(replacement.path).readText())
    }

    fun testAddedAfterTurnEndUsesRealRefreshEvidence() {
        val name = "late.txt"
        val parent = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory))
        assertTrue(parent.children.isEmpty())
        manager.onTurnStart("s")
        manager.onFileEdited("s", name)
        val snapshot = checkNotNull(manager.onTurnEnd("s"))
        val vf = createFile(name, "AI edit")
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        assertTrue(entry.isNewFile)
        assertTrue(reject(entry))
        assertFalse(vf.isValid)
    }

    private fun deleteDuringGapRead(victim: (VirtualFile) -> VirtualFile): TurnSnapshot {
        val file = createFile("src2/file.txt", "A")
        val removed = victim(file)
        Disposer.dispose(manager)
        var armed = false
        manager = object : SessionManager(project) {
            override fun readSnapshot(path: String): FileState {
                val state = super.readSnapshot(path)
                if (armed && path == file.path) {
                    armed = false
                    runWriteAction { removed.delete(this) }
                }
                return state
            }
        }.apply { activeBasePath = directory.path }
        val name = "src2/file.txt"
        manager.updateKnownState(listOf(name))
        assertTrue(name in manager.getKnownFilePaths())
        runWriteAction { VfsUtil.saveText(file, "B") }
        armed = true
        assertTrue(manager.onTurnStart("next"))
        assertFalse(armed)
        if (file.isValid) {
            runWriteAction { VfsUtil.saveText(file, "C") }
            manager.onFileEdited("next", name)
        }
        return checkNotNull(manager.onTurnEnd("next")).copy(baselineLabel = null)
    }

    fun testGapReadSurvivesUnrelatedDirectoryDeletion() {
        val snapshot = deleteDuringGapRead { createFile("src/other.txt", "other").parent }
        val entry = manager.getProcessedDiffs(emptyList(), snapshot).single()
        assertTrue(reject(entry))
        assertEquals("B", File(directory, "src2/file.txt").readText())
    }

    fun testGapReadCannotReviveDeletedFile() {
        assertNull(deleteDuringGapRead { it }.knownFileStates["src2/file.txt"])
    }

    fun testGapReadCannotReviveDeletedSubtree() {
        assertNull(deleteDuringGapRead { it.parent }.knownFileStates["src2/file.txt"])
    }

    fun testRepeatedWritesDoNotHideNewTurnOrGitInvalidation() {
        val file = createFile("build.txt", "modified")
        val marker = createFile(".git/ORIG_HEAD", "revision")
        manager.clear()
        val event = VirtualFileEvent(this, file, file.parent, 1L, 2L)
        val start = manager.vfsStats()
        repeat(100) { manager.vfsListener.contentsChanged(event) }
        manager.onTurnStart("first")
        repeat(100) { manager.vfsListener.contentsChanged(event) }
        val first = checkNotNull(manager.onTurnEnd("first"))
        assertEquals("modified", first.knownFileStates[file.name])
        assertEquals(setOf(file.name), first.vfsChangedFiles)
        val end = manager.vfsStats()
        assertEquals(200L, end.received - start.received)
        assertEquals(2L, end.effective - start.effective)
        val entry = pending(file.name, "modified")
        manager.vfsListener.contentsChanged(event)
        assertSame(entry, manager.getDiffForFile(file.name))
        manager.vfsListener.contentsChanged(VirtualFileEvent(this, marker, marker.parent, 1L, 2L))
        manager.vfsListener.contentsChanged(event)
        assertNull(manager.getDiffForFile(file.name))
        assertEquals(0, manager.cacheStats().count)
    }

    fun testBurstRetainsDeletionVeto() {
        val generated = createFile("module/build/generated.txt", "output")
        val parent = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory))
        assertEquals("module", parent.children.single().name)
        val event = VirtualFileEvent(this, generated, generated.parent, 1L, 2L)
        manager.onTurnStart("s")
        val start = manager.vfsStats()
        val original = createFile("created.txt", "same")
        val name = original.name
        manager.onFileEdited("s", name)
        repeat(2000) { manager.vfsListener.contentsChanged(event) }
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(baselineLabel = null)
        assertTrue(name in snapshot.aiCreatedFiles)
        assertTrue(name in manager.getKnownFilePaths())
        val cached = manager.cacheStats()
        assertEquals(1, cached.count)
        assertTrue(cached.estimatedBytes in 1..cached.limitBytes)
        runWriteAction { original.delete(this) }
        repeat(2000) { manager.vfsListener.contentsChanged(event) }
        val replacement = createFile(name, "same")
        val end = manager.vfsStats()
        assertEquals(4004L, end.received - start.received)
        assertEquals(4001L, end.filtered - start.filtered)
        assertEquals(3L, end.effective - start.effective)
        assertEquals(0L, manager.cacheStats().estimatedBytes)
        assertFalse(name in manager.getKnownFilePaths())
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        val canDeleteReplacement = reject(entry)
        assertFalse(canDeleteReplacement)
        assertEquals("same", VfsUtil.loadText(replacement))
        assertEquals(setOf(name), snapshot.vfsChangedFiles)
    }

    fun testLateDeletionRevokesFrozenCreation() = checkRecreatedAfterTurn(false)

    fun testNextTurnDoesNotRevalidateRevokedCreation() = checkRecreatedAfterTurn(true)

    private fun checkRecreatedAfterTurn(startNext: Boolean) {
        val name = "created.txt"
        val parent = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(directory))
        assertTrue(parent.children.isEmpty())
        manager.onTurnStart("s")
        val original = createFile(name, "AI edit")
        manager.onFileEdited("s", name)
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(baselineLabel = null)
        assertTrue(name in snapshot.aiCreatedFiles)
        runWriteAction { original.delete(this) }
        val replacement = createFile(name, "user replacement")
        if (startNext) manager.onTurnStart("next")
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        assertFalse(reject(entry))
        assertEquals("user replacement", File(replacement.path).readText())
    }

    private fun deleteDuringPathLookup(file: VirtualFile, transition: () -> Unit) {
        // Interleave after the listener samples its versions, before it acquires the publication lock.
        var armed = false
        val deleted = object : LightVirtualFile(file.name) {
            override fun getPath(): String {
                if (armed) {
                    armed = false
                    transition()
                }
                return file.path
            }
        }
        val event = VirtualFileEvent(this, deleted, file.parent, 1L, 2L)
        armed = true
        manager.vfsListener.fileDeleted(event)
        assertFalse(armed)
    }

    fun testDisconnectDuringDeletionRevokesPublishedCreation() {
        val file = createFile("published.txt", "same")
        val entry = pending(file.name, "added")
        val other = pending(createFile("other.txt", "other").name, "added")
        assertTrue(entry.isNewFile)
        val disk = File(file.path)
        assertTrue(disk.delete())
        deleteDuringPathLookup(file) {
            manager.abandonActiveTurns()
            assertSame(entry, manager.getDiffForFile(file.name))
        }
        disk.writeText("same")
        assertFalse(reject(entry))
        assertEquals("same", disk.readText())
        assertNull(manager.getDiffForFile(file.name))
        assertSame(other, manager.getDiffForFile(other.file))
    }

    fun testDeletionCannotRevokeCreationPublishedAfterScopeReset() {
        val file = createFile("published.txt", "same")
        val old = pending(file.name, "added")
        lateinit var current: DiffEntry
        deleteDuringPathLookup(file) {
            manager.clear()
            current = pending(file.name, "added")
        }
        assertFalse(reject(old))
        assertSame(current, manager.getDiffForFile(file.name))
    }

    fun testRenameRevokesPublishedCreation() = checkRelocation("rename")

    fun testMoveRevokesPublishedCreation() = checkRelocation("move")

    fun testDirectoryDeletionRevokesChildCreation() = checkRelocation("delete")

    fun testDirectoryRenameRevokesChildCreation() = checkRelocation("directory")

    private fun checkRelocation(operation: String) {
        val name = "src/a.txt"
        val vf = createFile(name, "same")
        val sibling = createFile("src2/a.txt", "other")
        val entry = pending(name, "added")
        val unrelated = pending("src2/a.txt", "added")
        manager.updateKnownState(listOf(name, "src2/a.txt"))
        runWriteAction {
            when (operation) {
                "rename" -> vf.rename(this, "b.txt")
                "move" -> vf.move(this, sibling.parent.createChildDirectory(this, "nested"))
                "delete" -> vf.parent.delete(this)
                else -> vf.parent.rename(this, "renamed")
            }
        }
        val replacement = createFile(name, "same")
        assertFalse(reject(entry))
        assertFalse(manager.isPending(entry))
        assertEquals("same", VfsUtil.loadText(replacement))
        assertTrue(manager.isPending(unrelated))
        assertEquals(setOf("src2/a.txt"), manager.getKnownFilePaths())
    }

    fun testDirectoryMoveVetoesFrozenAndLateCreationAtBothEnds() {
        val parent = createFile("src/marker", "").parent
        val target = createFile("dest/marker", "").parent
        assertEquals(1, parent.children.size)
        manager.onTurnStart("s")
        val names = setOf("src/a.txt", "dest/src/a.txt")
        createFile("src/a.txt", "same")
        names.forEach { manager.onFileEdited("s", it) }
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(baselineLabel = null)
        assertTrue("src/a.txt" in snapshot.aiCreatedFiles)
        runWriteAction { parent.move(this, target) }
        createFile("src/a.txt", "same")
        val entries = manager.getProcessedDiffs(names.map { FileDiff(it, "", 1, 0, "added") },
            snapshot.copy(aiCreatedFiles = names))
        assertFalse(entries.any { it.canApply || it.isNewFile })
        assertFalse(manager.getKnownFilePaths().any { it in names })
    }

    fun testDeletionAfterPublicationInvalidatesIdenticalRecreation() {
        val vf = createFile("published.txt", "same")
        val name = vf.name
        val snapshot = TurnSnapshot(1, setOf(name), setOf(name), setOf(name), emptySet(), null)
        val entry = manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 0, "added")), snapshot).single()
        assertTrue(entry.isNewFile)
        runWriteAction { vf.delete(this) }
        val replacement = createFile(name, "same")
        assertFalse(reject(entry))
        assertEquals("same", File(replacement.path).readText())
    }

    fun testVfsWriteAndDeleteUseFrozenTextInsteadOfReadingLiveDisk() {
        val saved = createFile("saved.txt", "baseline")
        val deleted = createFile("deleted.txt", "baseline")
        val names = setOf(saved.name, deleted.name)
        manager.updateKnownState(names.toList())
        manager.onTurnStart("s")
        names.forEach { manager.onFileEdited("s", it) }
        // An unrefreshed disk write must not become the turn's original during an EDT callback.
        names.forEach { File(directory, it).writeText("external") }
        runWriteAction {
            VfsUtil.saveText(saved, "AI edit")
            deleted.delete(this)
        }
        val snapshot = checkNotNull(manager.onTurnEnd("s")).copy(baselineLabel = null)
        assertTrue(snapshot.existedBefore.containsAll(names))
        val entries = manager.getProcessedDiffs(emptyList(), snapshot)
        assertEquals(names.associateWith { "baseline" }, entries.associate { it.file to it.resolvedBefore })
    }

    fun testRejectRefusesOversizedOriginalForDeletion() {
        val path = File(directory, "large.txt")
        val entry = malformedPending(path.name, "deleted", "é".repeat(512 * 1024 + 1))
        assertFalse(reject(entry))
        assertFalse(path.exists())
    }

    fun testRejectDeletesUnchangedNewFileAndRefreshesVfs() {
        val vf = createFile("created.txt", "AI edit")
        val disk = File(vf.path)
        val entry = pending(vf.name, "added")
        assertTrue(reject(entry))
        assertFalse(disk.exists())
        assertFalse(vf.isValid)
    }

    fun testRedirectDuringFinalComparisonCannotDeleteExternalFile() {
        if (File.separatorChar == '\\') return
        val vf = createFile("workspace/sub/new.txt", "AI edit")
        val parent = File(vf.path).parentFile.toPath()
        val moved = parent.resolveSibling("moved")
        val outside = File(directory, "outside").apply { mkdir() }
        val external = File(outside, "new.txt").apply { writeText("AI edit") }
        var comparisons = 0
        Disposer.dispose(manager)
        manager = object : SessionManager(project) {
            override fun matchesDiskBytes(target: Path, expected: ByteArray): Boolean {
                val matches = super.matchesDiskBytes(target, expected)
                if (++comparisons == 2) {
                    Files.move(parent, moved)
                    Files.createSymbolicLink(parent, outside.toPath())
                }
                return matches
            }
        }.apply { activeBasePath = File(directory, "workspace").path }
        val entry = pending("sub/new.txt", "added")
        try {
            val result = reject(entry)
            assertEquals(2, comparisons)
            assertTrue(external.isFile)
            assertEquals("AI edit", external.readText())
            assertFalse(result)
        } finally {
            if (Files.isSymbolicLink(parent)) Files.delete(parent)
        }
    }

    private fun checkLateRewrite(created: Boolean) {
        val prefix = "x".repeat(16 * 1024)
        val vf = createFile("late.txt", prefix + "AI edit")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(vf))
        val path = File(vf.path).toPath()
        val time = Files.getLastModifiedTime(path)
        val stamp = vf.modificationStamp
        val status = if (created) "added" else "modified"
        val entry = pending(vf.name, status)
        var rewritten = false
        ApplicationManager.getApplication().addApplicationListener(object : ApplicationListener {
            override fun beforeWriteActionStart(action: Any) {
                if (rewritten) return
                rewritten = true
                Files.writeString(path, prefix + "my edit")
                Files.setLastModifiedTime(path, time)
                assertEquals(time, Files.getLastModifiedTime(path))
                assertEquals(stamp, vf.modificationStamp)
            }
        }, testRootDisposable)
        val result = reject(entry)
        assertTrue("Expected a write action after background preparation", rewritten)
        assertFalse(result)
        assertTrue(document.isWritable)
        assertEquals(prefix + "my edit", Files.readString(path))
    }

    fun testRejectRefusesOversizedUtf8Snapshot() {
        val content = "é".repeat(512 * 1024 + 1)
        val vf = createFile("oversized.txt", content)
        val entry = malformedPending(vf.name, "modified", "original", content)
        assertFalse(reject(entry))
        assertEquals(content, File(vf.path).readText())
    }

    fun testRejectPreservesUnsavedEdit() {
        val file = createFile("unsaved.txt", "AI edit")
        val entry = pending(file.name, "modified")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
        runWriteAction { document.setText("unsaved user edit") }
        assertFalse(reject(entry))
        assertEquals("unsaved user edit", document.text)
        assertEquals("AI edit", VfsUtil.loadText(file))
    }

    fun testRejectDoesNotDeleteNewFileWithLaterEdits() {
        val file = createFile("new.txt", "AI edit")
        val entry = pending(file.name, "added")
        runWriteAction { VfsUtil.saveText(file, "AI edit plus user edit") }
        assertFalse(reject(entry))
        assertTrue(file.isValid)
        assertEquals("AI edit plus user edit", VfsUtil.loadText(file))
    }

    fun testUnchangedFileCanStillBeRejected() {
        val file = createFile("unchanged.txt", "AI edit")
        val entry = pending(file.name, "modified")
        assertTrue(reject(entry))
        assertEquals("original", VfsUtil.loadText(file))
    }

    fun testOldDiffCannotDeleteSameContentInAnotherWorkingDirectory() {
        createFile("a/new.txt", "AI edit")
        val other = createFile("b/new.txt", "AI edit")
        manager.activeBasePath = File(directory, "a").path
        val snapshot = TurnSnapshot(1, setOf("new.txt"), setOf("new.txt"), setOf("new.txt"),
            emptySet(), null)
        val entry = manager.getProcessedDiffs(
            listOf(FileDiff("new.txt", "", 1, 0, "added")), snapshot
        ).single()
        manager.activeBasePath = File(directory, "b").path
        assertFalse(reject(entry))
        var accepted: Boolean? = null
        manager.acceptDiff(entry) { accepted = it }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(false, accepted)
        assertTrue(other.isValid)
        assertEquals("AI edit", VfsUtil.loadText(other))
    }

    fun testRejectRecreatesDeletedEmptyFile() {
        val path = File(directory, "empty.txt").path
        val entry = pending("empty.txt", "deleted", "")
        assertTrue(reject(entry))
        assertTrue(File(path).isFile)
        assertEquals("", File(path).readText())
    }

    fun testOpenedCrLfFileCanBeRejectedWithoutEditingIt() {
        val file = createFile("windows.txt", "AI\r\nedit\r\n")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
        assertEquals("AI\nedit\n", document.text)
        val entry = pending(file.name, "modified", "original\r\n")
        assertTrue(reject(entry))
        assertEquals("original\r\n", File(file.path).readText())
    }

    fun testRejectRefusesDeletedFileWithUnknownOriginalContent() {
        val path = File(directory, "unknown.txt").path
        val entry = malformedPending("unknown.txt", "deleted", null)
        assertFalse(reject(entry))
        assertFalse(File(path).exists())
    }

    private fun git(vararg args: String): String {
        val process = ProcessBuilder("git", *args).directory(directory).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
        return output.trimEnd()
    }

    private fun pending(name: String, status: String, before: String = "original"): DiffEntry {
        val created = status == "added"
        val snapshot = TurnSnapshot(1, setOf(name), setOf(name), if (created) setOf(name) else emptySet(),
            emptySet(), null, capturedBeforeContent = if (created) emptyMap() else mapOf(name to before))
        return manager.getProcessedDiffs(listOf(FileDiff(name, "", 1, 1, status)), snapshot).single()
    }

    // The normal publisher rejects malformed snapshots. Inject only these impossible states so
    // the independent Reject guards are exercised rather than short-circuiting on a missing entry.
    private fun malformedPending(
        name: String,
        status: String,
        before: String?,
        after: String = "",
        scope: Int? = manager.reviewScope
    ): DiffEntry {
        val entry = DiffEntry(name, FileDiff(name, "", 0, 1, status), resolvedBefore = before,
            resolvedAfter = after, scopeVersion = scope)
        val field = SessionManager::class.java.getDeclaredField("pendingDiffs").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val pending = field.get(manager) as MutableMap<String, DiffEntry>
        pending[name] = entry
        assertTrue(manager.isPending(entry))
        return entry
    }

    private fun accept(entry: DiffEntry): Boolean = awaitResult { manager.acceptDiff(entry, it) }

    private fun stage(entry: DiffEntry): StageResult = awaitResult { manager.acceptWithResult(entry, it) }

    private fun refresh(entry: DiffEntry): RefreshResult = awaitResult { manager.refreshDiff(entry, it) }

    fun testRefreshPreservesBaseline() {
        git("init")
        val disk = File(directory, "review.txt").apply { writeText("A") }
        git("add", disk.name)
        disk.writeText("B")
        val old = pending(disk.name, "modified", "A")
        val sibling = pending(createFile("other.txt", "edit").name, "modified")
        val batch = DiffReviewBatch(listOf(old, sibling))
        val requests = batch.requests(project)
        disk.writeText("C")
        assertEquals(StageResult.CHANGED, stage(old))
        val next = (refresh(old) as RefreshResult.Replaced).entry
        assertFalse(manager.isPending(old))
        assertTrue(manager.isPending(next))
        assertTrue(next.refreshed)
        assertEquals("A", next.resolvedBefore)
        assertEquals("C", next.resolvedAfter)
        assertTrue(batch.replace(old, next))
        val updated = batch.requests(project)
        assertNotSame(requests.first(), updated.first())
        assertSame(requests.last(), updated.last())
        assertTrue(updated.first().contentTitles.last().orEmpty().contains("subsequent changes"))
        assertFalse(reject(next))
        assertFalse(accept(next))
        assertEquals("C", disk.readText())
        assertEquals("A", git("show", ":review.txt"))
        assertEquals(StageResult.SUCCESS, stage(next))
        assertEquals("C", git("show", ":review.txt"))
        assertEquals(listOf(sibling), batch.remaining(manager))
    }

    fun testRepeatRefreshAndReturnToBaselineNeverStage() {
        git("init")
        val disk = File(directory, "again.txt").apply { writeText("B") }
        val old = pending(disk.name, "modified", "A")
        disk.writeText("C")
        val next = (refresh(old) as RefreshResult.Replaced).entry
        disk.writeText("D")
        assertEquals(StageResult.CHANGED, stage(next))
        val latest = (refresh(next) as RefreshResult.Replaced).entry
        assertEquals("A", latest.resolvedBefore)
        assertEquals("D", latest.resolvedAfter)
        disk.writeText("A")
        assertEquals(RefreshResult.NoChange, refresh(latest))
        assertFalse(manager.hasPendingDiffs())
        assertEquals("", git("ls-files"))
    }

    fun testRefreshDistinguishesEmptyFromAbsentAndRefusesPreview() {
        val disk = File(directory, "empty.txt").apply { writeText("text") }
        val preview = malformedPending(disk.name, "modified", null)
        assertTrue(refresh(preview) is RefreshResult.Refused)
        val old = pending(disk.name, "modified", "")
        assertTrue(disk.delete())
        assertTrue(refresh(old) is RefreshResult.Refused)
        assertTrue(manager.isPending(old))
        disk.writeText("")
        assertEquals(RefreshResult.NoChange, refresh(old))
        disk.writeText("created")
        val added = pending(disk.name, "added")
        disk.writeText("")
        val empty = (refresh(added) as RefreshResult.Replaced).entry
        assertTrue(empty.isNewFile)
        assertFalse(empty.diff.deleted)
        assertTrue(disk.delete())
        assertEquals(RefreshResult.NoChange, refresh(empty))
    }

    fun testRefreshCannotPublishAfterDocumentSave() = checkRefreshRace { saveUserEdit(it) }

    fun testRefreshCannotPublishAfterExternalDeletion() = checkRefreshRace {
        assertTrue(File(it.path).delete())
    }

    fun testRefreshDoesNotTreatRecreationAsAnEdit() {
        val entry = pending("removed.txt", "deleted", "original")
        val disk = File(directory, entry.file)
        disk.writeText("")
        assertTrue(refresh(entry) is RefreshResult.Refused)
        assertTrue(manager.isPending(entry))
        disk.writeText("original")
        assertEquals(RefreshResult.NoChange, refresh(entry))
        assertFalse(manager.hasPendingDiffs())
    }

    fun testViewResolvesOnlyCurrentRegularFileWithoutChangingReview() {
        val file = createFile("view.txt", "B")
        val entry = pending(file.name, "modified")
        fun view() = awaitResult<List<VirtualFile>> { done ->
            manager.resolveReviewFile(entry) { done(listOfNotNull(it)) }
        }
        assertEquals(file, view().single())
        val disk = File(file.path)
        assertTrue(disk.delete())
        assertTrue(view().isEmpty())
        assertTrue(disk.mkdir())
        assertTrue(view().isEmpty())
        assertTrue(manager.isPending(entry))
        manager.clear()
        assertTrue(view().isEmpty())
    }

    fun testSupersededBatchCannotRetireReview() {
        val disk = File(directory, "batch.txt").apply { writeText("B") }
        val entry = pending(disk.name, "modified", "A")
        disk.writeText("A")
        var active = true
        val result = awaitResult<RefreshResult> {
            manager.refreshDiff(entry, { active }, it)
            active = false
        }
        assertEquals(RefreshResult.Refused(StageResult.EXPIRED), result)
        assertTrue(manager.isPending(entry))
    }

    fun testDiffViewerServiceClosedWindowCannotReplaceReview() = checkWindowRefresh("C", true)

    fun testDiffViewerServiceClosedWindowCannotRetireReview() = checkWindowRefresh("A", true)

    fun testDiffViewerServiceOpenWindowRefreshes() = checkWindowRefresh("C", false)

    private fun checkWindowRefresh(contents: String, close: Boolean) {
        val session = project.service<SessionManager>()
        session.activeBasePath = directory.path
        val disk = File(directory, "window.txt").apply { writeText("B") }
        val snapshot = TurnSnapshot(1, setOf(disk.name), setOf(disk.name), emptySet(), emptySet(), null,
            capturedBeforeContent = mapOf(disk.name to "A"))
        val entry = session.getProcessedDiffs(listOf(FileDiff(disk.name, "", 1, 1, "modified")), snapshot).single()
        val viewer = object : DiffViewerService(project) {
            lateinit var displayed: DiffReviewBatch
            lateinit var closeWindow: () -> Unit
            var shows = 0

            override fun showChain(batch: DiffReviewBatch, chain: SimpleDiffRequestChain) {
                shows++
                displayed = batch
                val window = object : DiffWindow(project, chain, DiffDialogHints.NON_MODAL) {
                    fun attach() {
                        init()
                        processor.updateRequest()
                        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                        assertSame(batch.requests(project).first(), processor.activeRequest)
                    }

                    fun closeWindow() {
                        if (!wrapper.isDisposed) Disposer.dispose(wrapper)
                    }
                }
                closeWindow = window::closeWindow
                Disposer.register(testRootDisposable) { window.closeWindow() }
                window.attach()
            }
        }
        Disposer.register(testRootDisposable, viewer)
        try {
            viewer.showMultiFileDiff(listOf(entry))
            val active = viewer.reviewGuard(viewer.displayed, entry)
            assertTrue(active())
            disk.writeText(contents)
            val result = awaitResult<RefreshResult> { done ->
                session.refreshDiff(entry, active) {
                    if (it is RefreshResult.Replaced) viewer.replace(viewer.displayed, entry, it.entry)
                    done(it)
                }
                if (close) viewer.closeWindow()
            }
            if (close) {
                assertEquals(RefreshResult.Refused(StageResult.EXPIRED), result)
                assertSame(entry, session.getDiffForFile(disk.name))
                assertEquals(1, viewer.shows)
                assertFalse(viewer.isActive(viewer.displayed))
                // Reassign the same cached request without changing the service generation.
                viewer.showChain(viewer.displayed, SimpleDiffRequestChain(viewer.displayed.requests(project)))
                assertTrue(viewer.reviewGuard(viewer.displayed, entry)())
            } else {
                val next = (result as RefreshResult.Replaced).entry
                assertTrue(session.isPending(next))
                assertTrue(viewer.reviewGuard(viewer.displayed, next)())
                assertEquals(2, viewer.shows)
            }
            assertFalse(active())
        } finally {
            session.activeBasePath = null
        }
    }

    fun testUnsavedEditAtPublicationVetoesRefresh() {
        val file = createFile("publication.txt", "B")
        val entry = pending(file.name, "modified", "A")
        runWriteAction { VfsUtil.saveText(file, "C") }
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
        val result = awaitResult<RefreshResult> { done ->
            manager.refreshDiff(entry, {
                ApplicationManager.getApplication().assertIsDispatchThread()
                runWriteAction { document.setText("unsaved") }
                true
            }, done)
        }
        assertEquals(RefreshResult.Refused(StageResult.UNSAVED), result)
        assertEquals("unsaved", document.text)
        assertEquals("C", File(file.path).readText())
        assertTrue(manager.isPending(entry))
    }

    fun testRefreshCannotPublishAfterScopeSwitch() = checkRefreshRace { manager.activeBasePath = null }

    fun testRefreshCannotOverwriteEqualReplacement() = checkRefreshRace {
        malformedPending(it.name, "modified", "original", "B")
    }

    private fun checkRefreshRace(interrupt: (VirtualFile) -> Unit) {
        val file = createFile("race.txt", "B")
        val app = ApplicationManager.getApplication()
        var interrupted = false
        Disposer.dispose(manager)
        manager = object : SessionManager(project) {
            override fun readStageSnapshot(target: File): FileState {
                check(!app.isDispatchThread && !app.isReadAccessAllowed)
                return super.readStageSnapshot(target).also {
                    app.invokeAndWait {
                        interrupt(file)
                        interrupted = true
                    }
                }
            }
        }.apply { activeBasePath = directory.path }
        val old = malformedPending(file.name, "modified", "original", "B")
        runWriteAction { VfsUtil.saveText(file, "C") }
        assertTrue(refresh(old) is RefreshResult.Refused)
        assertTrue(interrupted)
        assertFalse(manager.getDiffForFile(file.name)?.refreshed == true)
    }

    private fun <T : Any> awaitResult(start: ((T) -> Unit) -> Unit): T {
        var accepted: T? = null
        start {
            ApplicationManager.getApplication().assertIsDispatchThread()
            accepted = it
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (accepted == null && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(10)
        }
        return checkNotNull(accepted)
    }

    fun testRejectReservesBeforeDispatchAndReleasesOnFailure() {
        git("init")
        val file = createFile("locked.txt", "AI")
        val entry = pending(file.name, "modified")
        runWriteAction { VfsUtil.saveText(file, "later") }
        val result = awaitResult<Boolean> { done ->
            runWriteAction {
                manager.rejectDiff(entry, done)
                assertFalse(manager.canDecide(entry))
            }
        }
        assertFalse(result)
        assertTrue(manager.canDecide(entry))
        assertEquals(StageResult.CHANGED, stage(entry))
        assertTrue(manager.canDecide(entry))
        assertTrue(refresh(entry) is RefreshResult.Replaced)
    }

    fun testStagingExcludesRejectAndRefreshUntilGitFinishes() {
        git("init")
        createFile("a.txt", "AI")
        File(directory, ".gitattributes").writeText("a.txt filter=hold\n")
        git("config", "filter.hold.clean", "cat; touch entered; while test ! -f release; do sleep 0.05; done")
        val entry = pending("a.txt", "modified")
        val result = awaitResult<StageResult> { done ->
            manager.acceptWithResult(entry, done)
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!File(directory, "entered").exists() && System.nanoTime() < deadline) {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    Thread.sleep(10)
                }
                assertTrue(File(directory, "entered").exists())
                assertFalse(manager.canDecide(entry))
                assertFalse(reject(entry))
                assertTrue(refresh(entry) is RefreshResult.Refused)
                assertTrue(manager.isPending(entry))
            } finally {
                File(directory, "release").createNewFile()
            }
        }
        assertEquals(StageResult.SUCCESS, result)
        assertEquals("AI", git("show", ":a.txt"))
        assertEquals("AI", File(directory, "a.txt").readText())
    }

    private fun reviewTurn(session: String, vararg edits: Pair<String, String>): List<DiffEntry> {
        val before = edits.associate { (path, _) -> path to File(directory, path).readText() }
        assertTrue(manager.onTurnStart(session))
        for ((path, text) in edits) {
            createFile(path, text)
            manager.onFileEdited(session, path)
        }
        val snapshot = checkNotNull(manager.onTurnEnd(session)).copy(capturedBeforeContent = before)
        return manager.getProcessedDiffs(emptyList(), snapshot).also { manager.finishReview(snapshot) }
    }

    private fun reviewViewer(): DiffViewerService {
        project.replaceService(SessionManager::class.java, manager, testRootDisposable)
        val viewer = object : DiffViewerService(project) {
            override fun showChain(batch: DiffReviewBatch, chain: SimpleDiffRequestChain) {
                displayed = batch
                batch.requests(project)[chain.index].onAssigned(true)
            }
        }
        project.replaceService(DiffViewerService::class.java, viewer, testRootDisposable)
        return viewer
    }

    private lateinit var displayed: DiffReviewBatch

    fun testDelayedProducerCannotRecacheRemovedSnapshot() {
        createFile("a", "original")
        val entry = reviewTurn("s", "a" to "one").single()
        val batch = DiffReviewBatch(listOf(entry))
        val producer = batch.producers(project).single()
        assertTrue(reject(entry))
        assertEmpty(batch.remaining(manager))
        producer.process(com.intellij.openapi.util.UserDataHolderBase(), com.intellij.openapi.progress.EmptyProgressIndicator())
        assertEquals(0, batch.loadedCount)
    }

    fun testReviewKeepsSnapshotsWithoutRetainingWirePatch() {
        createFile("a", "after")
        val snapshot = TurnSnapshot(1, setOf("a"), setOf("a"), emptySet(), emptySet(), null,
            capturedBeforeContent = mapOf("a" to "before"))
        val wire = FileDiff("a", "-before\n+after", 1, 1, "modified")
        val entry = manager.getProcessedDiffs(listOf(wire), snapshot).single()
        assertEquals("before", entry.beforeContent)
        assertEquals("after", entry.resolvedAfter)
        assertEquals(wire.copy(patch = ""), entry.diff)
    }

    fun testFiveOpenFilesSurviveSingleFileTurnWithoutEagerDocuments() {
        project.replaceService(SessionManager::class.java, manager, testRootDisposable)
        val viewer = object : DiffViewerService(project) {
            override fun showChain(batch: DiffReviewBatch, chain: SimpleDiffRequestChain) {
                displayed = batch
                assertEquals(0, batch.loadedCount)
                val producer = chain.requests[chain.index]
                val request = producer.process(chain, com.intellij.openapi.progress.EmptyProgressIndicator())
                request.onAssigned(true)
                assertEquals(1, batch.loadedCount)
            }
        }
        Disposer.register(testRootDisposable, viewer)
        val names = listOf("a", "b", "c", "d", "e")
        names.forEach { createFile(it, "original") }
        viewer.showMultiFileDiff(reviewTurn("s", *names.map { it to "one" }.toTypedArray()).sortedBy { it.file }, 3)
        viewer.showMultiFileDiff(reviewTurn("s", "b" to "two"))
        assertEquals(names, displayed.remaining(manager).map { it.file })
        assertEquals("d", displayed.assignedEntry()?.file)
    }

    fun testLateDecisionPrunesOnlyTheCarriedSnapshot() {
        val viewer = reviewViewer()
        createFile("a", "original")
        createFile("b", "original")
        val first = reviewTurn("s", "a" to "one")
        viewer.showMultiFileDiff(first)
        val reconcile = viewer.afterDecision(displayed, first.single())
        viewer.showMultiFileDiff(reviewTurn("s", "b" to "two"))
        assertTrue(reject(first.single()))
        reconcile()
        assertEquals(listOf("b"), displayed.requests(project).map { it.title })
        assertEquals("b", displayed.assignedEntry()?.file)
    }

    fun testSessionChangeWithIdenticalDiffBreaksBaselineContinuity() {
        createFile("a", "original")
        reviewTurn("s", "a" to "one")
        createFile("a", "original")
        reviewTurn("other", "a" to "one")
        assertEquals("one", reviewTurn("s", "a" to "two").single().resolvedBefore)
    }

    fun testDeletingPendingAdditionCancelsReviewWithoutRestoringFile() {
        manager.onTurnStart("s")
        val file = createFile("added.txt", "one")
        manager.onFileEdited("s", file.name)
        val first = checkNotNull(manager.onTurnEnd("s")).copy(
            baselineLabel = null, aiCreatedFiles = setOf(file.name), existedBefore = emptySet()
        )
        val added = manager.getProcessedDiffs(listOf(FileDiff(file.name, "", 1, 0, "added")), first).single()
        assertTrue(added.isNewFile)
        manager.finishReview(first)
        manager.onTurnStart("s")
        manager.onFileEdited("s", file.name)
        runWriteAction { file.delete(this) }
        assertFalse(manager.isPending(added))
        val second = checkNotNull(manager.onTurnEnd("s")).copy(capturedBeforeContent = mapOf("added.txt" to "one"))
        assertEmpty(manager.getProcessedDiffs(listOf(FileDiff("added.txt", "", 0, 1, "deleted")), second))
        assertNull(manager.getDiffForFile("added.txt"))
    }

    fun testNewTurnRetainsSelectedPendingFileAndAppendsNewChanges() {
        val viewer = reviewViewer()
        listOf("a", "b", "c", "d", "e").forEach { createFile(it, "original") }
        val first = reviewTurn("s", "a" to "one", "b" to "one", "c" to "one").sortedBy { it.file }
        viewer.showMultiFileDiff(first, 1)
        val oldGuard = viewer.reviewGuard(displayed, first[1])
        assertTrue(reject(first[0]))
        viewer.showMultiFileDiff(reviewTurn("s", "d" to "two"))
        assertEquals(listOf("b", "c", "d"), displayed.remaining(manager).map { it.file })
        assertSame(first[1], displayed.assignedEntry())
        assertFalse(oldGuard())
        val updated = reviewTurn("s", "b" to "three").single()
        viewer.showMultiFileDiff(listOf(updated))
        assertEquals(listOf("b", "c", "d"), displayed.remaining(manager).map { it.file })
        assertSame(updated, displayed.assignedEntry())
        assertEquals("original", updated.resolvedBefore)
        assertFalse(reject(first[1]))
        assertTrue(reject(updated))
        assertEquals("original", File(directory, "b").readText())
        assertEmpty(reviewTurn("s", "d" to "original"))
        viewer.pruneResolved()
        assertEquals(listOf("c"), displayed.requests(project).map { it.title })
        viewer.showMultiFileDiff(reviewTurn("other", "e" to "another session"))
        assertEquals(listOf("e"), displayed.remaining(manager).map { it.file })
    }

    fun testCumulativeReviewPreservesRefreshProtection() {
        createFile("a", "original")
        val first = reviewTurn("s", "a" to "one").single()
        createFile("a", "manual")
        val refreshed = (refresh(first) as RefreshResult.Replaced).entry
        val next = reviewTurn("s", "a" to "two").single()
        assertEquals(refreshed.resolvedBefore, next.resolvedBefore)
        assertTrue(next.refreshed)
        assertFalse(reject(next))
        assertEquals("two", File(directory, "a").readText())
    }

    fun testCumulativeReviewStopsAtUserEditsAndSessionChanges() {
        createFile("a", "original")
        reviewTurn("s", "a" to "one")
        createFile("a", "manual")
        assertEquals("manual", reviewTurn("s", "a" to "two").single().resolvedBefore)
        assertEquals("two", reviewTurn("other", "a" to "three").single().resolvedBefore)
        assertEquals("two", reviewTurn("other", "a" to "four").single().resolvedBefore)
        assertEmpty(reviewTurn("other", "a" to "two"))
        assertNull(manager.getDiffForFile("a"))
    }

    fun testConcurrentSiblingAcceptReconcilesLatestPage() = checkSiblingAccept(false)

    fun testClosedBatchIgnoresSiblingAccept() = checkSiblingAccept(true)

    private fun checkSiblingAccept(close: Boolean) {
        git("init")
        project.replaceService(SessionManager::class.java, manager, testRootDisposable)
        val entries = listOf("a.txt", "b.txt").map {
            createFile(it, "AI")
            pending(it, "modified")
        }
        val viewer = object : DiffViewerService(project) {
            lateinit var displayed: DiffReviewBatch
            override fun showChain(batch: DiffReviewBatch, chain: SimpleDiffRequestChain) {
                displayed = batch
                batch.requests(project)[chain.index].onAssigned(true)
            }
        }
        project.replaceService(DiffViewerService::class.java, viewer, testRootDisposable)
        viewer.showMultiFileDiff(entries)
        val batch = viewer.displayed
        val requests = batch.requests(project)
        val first = viewer.afterDecision(batch, entries[0])
        requests[0].onAssigned(false)
        requests[1].onAssigned(true)
        val second = viewer.afterDecision(batch, entries[1])
        if (close) requests[1].onAssigned(false)
        assertTrue(accept(entries[0]))
        first()
        if (close) {
            assertFalse(viewer.isActive(batch))
            assertEquals(2, batch.requests(project).size)
            return
        }
        assertEquals(1, batch.requests(project).size)
        assertTrue(accept(entries[1]))
        second()
        assertFalse(viewer.isActive(batch))
    }

    fun testEditDuringIndexScan() {
        if (File.separatorChar == '\\') return
        git("init")
        val file = File(directory, "scan.txt").apply { writeText("original") }
        git("add", file.name)
        file.writeText("AI edit")
        val entry = pending(file.name, "modified")
        val hook = File(directory, "monitor")
        hook.writeText("#!/bin/sh\nprintf 'my edit' > scan.txt\nprintf 'token\\0/\\0'\n")
        assertTrue(hook.setExecutable(true))
        git("config", "core.fsmonitor", hook.path)
        val result = stage(entry)
        git("config", "--unset", "core.fsmonitor")
        assertEquals("my edit", file.readText())
        assertEquals(StageResult.CHANGED, result)
        assertEquals("original", git("show", ":scan.txt"))
        assertSame(entry, manager.getDiffForFile(file.name))
    }

    fun testSaveDuringFinalStageReadKeepsIndexUnchanged() = checkSaveDuringStageRead(true)

    fun testOpenAndSaveDuringFinalStageReadKeepsIndexUnchanged() = checkSaveDuringStageRead(false)

    private fun checkSaveDuringStageRead(openFirst: Boolean) {
        git("init")
        val file = createFile("save-race.txt", "AI edit")
        git("add", file.name)
        val documents = FileDocumentManager.getInstance()
        val opened = if (openFirst) checkNotNull(documents.getDocument(file)) else null
        assertSame(opened, documents.getCachedDocument(file))
        val app = ApplicationManager.getApplication()
        var reads = 0
        Disposer.dispose(manager)
        manager = object : SessionManager(project) {
            override fun readStageSnapshot(target: File): FileState {
                check(!app.isDispatchThread && !app.isReadAccessAllowed)
                val state = super.readStageSnapshot(target)
                if (++reads == 2) app.invokeAndWait { saveUserEdit(file) }
                return state
            }
        }.apply { activeBasePath = directory.path }
        val entry = pending(file.name, "modified")
        val result = stage(entry)
        assertEquals("saved by user", File(file.path).readText())
        assertEquals("AI edit", git("show", ":${file.name}"))
        assertEquals(StageResult.CHANGED, result)
        assertSame(entry, manager.getDiffForFile(file.name))
    }

    fun testUnsavedDocumentBlocksStaging() {
        git("init")
        val file = createFile("unsaved.txt", "AI edit")
        val entry = pending(file.name, "modified")
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
        runWriteAction { document.setText("unsaved edit") }
        assertEquals(StageResult.UNSAVED, stage(entry))
        assertEquals(RefreshResult.Refused(StageResult.UNSAVED), refresh(entry))
        assertEquals("unsaved edit", document.text)
        assertEquals("AI edit", File(file.path).readText())
        assertEquals("", git("ls-files"))
        assertSame(entry, manager.getDiffForFile(file.name))
    }

    fun testMissingRepositoryAndUnsafeReplacement() {
        val file = createFile("unsafe.txt", "AI edit")
        val entry = pending(file.name, "modified")
        assertEquals(StageResult.NO_REPOSITORY, stage(entry))
        val disk = File(file.path)
        assertTrue(disk.delete())
        assertTrue(disk.mkdir())
        assertEquals(StageResult.UNSAFE, stage(entry))
        assertSame(entry, manager.getDiffForFile(file.name))
    }

    fun testIgnoredPathKeepsReview() {
        git("init")
        createFile(".gitignore", "ignored.txt\n")
        val entry = pending(createFile("ignored.txt", "AI edit").name, "modified")
        assertEquals(StageResult.IGNORED, stage(entry))
        assertSame(entry, manager.getDiffForFile(entry.file))
        assertEquals("", git("ls-files"))
    }

    fun testNoisyFailedFilterDoesNotBlockOrExposeOutput() {
        if (File.separatorChar == '\\') return
        git("init")
        git("config", "filter.noisy.clean", "head -c 1048576 /dev/zero >&2; exit 1")
        git("config", "filter.noisy.required", "true")
        createFile(".gitattributes", "noisy.txt filter=noisy\n")
        val entry = pending(createFile("noisy.txt", "AI edit").name, "modified")
        assertEquals(StageResult.UNKNOWN, stage(entry))
        assertSame(entry, manager.getDiffForFile(entry.file))
        assertEquals("", git("ls-files"))
    }

    fun testAcceptStagesOnlyLiteralDashA() {
        git("init")
        createFile("-A", "AI edit")
        createFile("unrelated", "user edit")
        assertTrue(accept(pending("-A", "modified")))
        assertEquals("-A", git("diff", "--cached", "--name-only"))
    }

    fun testSingleUnmergedIndexStageIsNotResolvedByAccept() {
        git("init")
        val file = createFile("conflict.txt", "AI edit")
        val hash = git("hash-object", "-w", file.name)
        val update = ProcessBuilder("git", "update-index", "--index-info").directory(directory).start()
        update.outputStream.bufferedWriter().use { it.write("100644 $hash 2\t${file.name}\n") }
        assertEquals(0, update.waitFor())
        val entry = pending(file.name, "modified")
        assertEquals(StageResult.INDEX_CONFLICT, stage(entry))
        assertEquals("100644 $hash 2\t${file.name}", git("ls-files", "-u"))
    }

    fun testAcceptRefusesReplacingIndexedDirectoryWithFile() {
        git("init")
        val child = File(directory, "foo/a.txt")
        child.parentFile.mkdir()
        child.writeText("tracked")
        git("add", "foo/a.txt")
        assertTrue(child.parentFile.deleteRecursively())
        createFile("foo", "AI edit")
        val entry = pending("foo", "modified")
        assertEquals(StageResult.INDEX_CONFLICT, stage(entry))
        assertSame(entry, manager.getDiffForFile("foo"))
        assertEquals("foo/a.txt", git("ls-files"))
    }

    fun testAcceptRefusesReplacingIndexedAncestorWithDirectory() {
        git("init")
        val ancestor = File(directory, "foo")
        ancestor.writeText("tracked")
        git("add", "foo")
        assertTrue(ancestor.delete())
        createFile("foo/sub/a.txt", "AI edit")
        val entry = pending("foo/sub/a.txt", "modified")
        assertFalse(accept(entry))
        assertSame(entry, manager.getDiffForFile(entry.file))
        assertEquals("foo", git("ls-files"))
    }

    fun testAcceptAllowsIndexedSiblingsWithCommonPrefixes() {
        git("init")
        createFile("dir/sub/a", "original")
        createFile("dir/sub/ab", "original")
        createFile("dir/s", "original")
        git("add", "dir")
        File(directory, "dir/sub/ab").writeText("user edit")
        File(directory, "dir/sub/a").writeText("AI edit")
        assertTrue(accept(pending("dir/sub/a", "modified")))
        assertEquals("AI edit", git("show", ":dir/sub/a"))
        assertEquals("original", git("show", ":dir/sub/ab"))
    }

    fun testQueuedRejectRefusesScopeSwitchEvenForUnversionedEntry() {
        val file = createFile("queued.txt", "AI edit")
        val entry = malformedPending(file.name, "modified", "original", "AI edit", scope = null)
        val result = awaitResult { complete ->
            runWriteAction {
                manager.rejectDiff(entry, complete)
                manager.activeBasePath = File(directory, "other").path
                manager.activeBasePath = directory.path
            }
        }
        assertFalse(result)
        assertEquals("AI edit", File(file.path).readText())
    }

    fun testLargeDeletedDirectoryDoesNotBlockIndexInspection() {
        git("init")
        File(directory, "blob").writeText("x")
        val hash = git("hash-object", "-w", "blob")
        val update = ProcessBuilder("git", "update-index", "--index-info").directory(directory).start()
        update.outputStream.bufferedWriter().use { writer ->
            repeat(5000) { writer.write("100644 $hash\tfoo/${"a".repeat(100)}$it\n") }
        }
        assertEquals(0, update.waitFor())
        val entry = pending("foo", "deleted")
        val start = System.nanoTime()
        assertFalse(accept(entry))
        assertTrue("Index inspection hit the process timeout", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(4))
        assertSame(entry, manager.getDiffForFile("foo"))
        assertEquals(5000, git("ls-files").lines().size)
    }

    fun testIndexLockKeepsDeletionPending() {
        git("init")
        val file = File(directory, "removed.txt").apply { writeText("original") }
        git("add", "--", file.name)
        assertTrue(file.delete())
        val entry = pending(file.name, "deleted")
        assertTrue(File(directory, ".git/index.lock").createNewFile())
        assertEquals(StageResult.LOCKED, stage(entry))
        assertSame(entry, manager.getDiffForFile(file.name))
        assertEquals(file.name, git("ls-files"))
        assertTrue(File(directory, ".git/index.lock").delete())
        assertEquals(StageResult.SUCCESS, stage(entry))
        assertEquals("", git("ls-files"))
        assertNull(manager.getDiffForFile(file.name))
    }

    fun testAcceptUsesExactNameIncludingLeadingSpace() {
        git("init")
        createFile(" file.txt", "AI edit")
        createFile("file.txt", "AI edit")
        assertTrue(accept(pending(" file.txt", "modified")))
        assertEquals(" file.txt", git("diff", "--cached", "--name-only"))
    }

    fun testTimeoutStopsGitFilter() {
        if (File.separatorChar == '\\') return
        git("init")
        git("config", "filter.slow.clean", "echo $$ > filter.pid; exec sleep 20")
        createFile(".gitattributes", "slow.txt filter=slow\n")
        createFile("slow.txt", "AI edit")
        val entry = pending("slow.txt", "modified")
        try {
            assertEquals(StageResult.TIMEOUT, stage(entry))
            assertSame(entry, manager.getDiffForFile(entry.file))
        } finally {
            val pid = File(directory, "filter.pid").readText().trim().toLong()
            val child = ProcessHandle.of(pid).orElse(null)
            if (child != null && child.isAlive) {
                child.destroyForcibly()
                fail("Git filter survived the staging timeout")
            }
        }
        assertFalse(File(directory, ".git/index.lock").exists())
        assertEquals("", git("ls-files"))
    }

    fun testRejectRechecksRedirectedParentInsideWriteAction() {
        if (File.separatorChar == '\\') return
        val root = File(directory, "workspace").apply { mkdir() }
        manager.activeBasePath = root.path
        val parent = File(root, "sub").apply { mkdir() }
        val external = File(directory, "outside").apply { mkdir() }
        val entry = pending("sub/deleted.txt", "deleted")
        try {
            val result = awaitResult { complete ->
                runWriteAction {
                    manager.rejectDiff(entry, complete)
                    assertTrue(parent.delete())
                    Files.createSymbolicLink(parent.toPath(), external.toPath())
                }
            }
            assertFalse(File(external, "deleted.txt").exists())
            assertEquals(false, result)
        } finally {
            Files.deleteIfExists(parent.toPath())
        }
    }

    fun testAcceptRefusesAReplacedSnapshot() = checkAcceptRefusesLaterEdit(replaceSnapshot = true)

    fun testAcceptRefusesLaterDiskEditsEvenBeforeSnapshotReplacement() =
        checkAcceptRefusesLaterEdit(replaceSnapshot = false)

    private fun checkAcceptRefusesLaterEdit(replaceSnapshot: Boolean) {
        git("init")
        val file = createFile("changed.txt", "first turn")
        val snapshot = TurnSnapshot(1, setOf("changed.txt"), setOf("changed.txt"), emptySet(),
            emptySet(), null, capturedBeforeContent = mapOf("changed.txt" to "original"))
        val diff = FileDiff("changed.txt", "", 1, 1, "modified")
        val old = manager.getProcessedDiffs(listOf(diff), snapshot).single()
        File(file.path).writeText("second turn")
        val latest = if (replaceSnapshot) manager.getProcessedDiffs(listOf(diff), snapshot).single() else old
        assertEquals(if (replaceSnapshot) StageResult.EXPIRED else StageResult.CHANGED, stage(old))
        assertSame(latest, manager.getDiffForFile("changed.txt"))
        assertEquals("", git("diff", "--cached", "--name-only"))
    }
}
