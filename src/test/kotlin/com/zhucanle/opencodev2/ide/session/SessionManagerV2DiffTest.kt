package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.diff.DiffReviewBatch
import com.intellij.history.Label
import com.intellij.openapi.project.Project
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v2 diff pipeline tests.
 *
 * The v2 server only ships a unified-diff `patch` plus a `status`; there is no `before`/`after`
 * content on the wire. The "before" side must therefore be reconstructed from local snapshots
 * (captured content / LocalHistory / known state) and the "after" side from the file on disk.
 *
 * Uses the same mock-Project + SessionManager-subclass technique as `OpenCodeLogicTest`.
 */
class SessionManagerV2DiffTest {

    private lateinit var projectDir: File
    private lateinit var sm: V2TestSessionManager

    @Before
    fun setUp() {
        projectDir = Files.createTempDirectory("session-manager-v2-diff").toFile()
        val mockProject = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getBasePath" -> projectDir.absolutePath
                "isDisposed" -> false
                "toString" -> "MockProject"
                "hashCode" -> 12345
                "equals" -> false
                else -> null
            }
        } as Project
        sm = V2TestSessionManager(mockProject)
    }

    @After
    fun tearDown() {
        projectDir.deleteRecursively()
    }

    private fun writeDisk(relativePath: String, content: String) {
        val file = File(projectDir, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    @Test
    fun turnEndSkipsUnsafeSnapshotsAndStillProducesSourceDiff() {
        writeDisk("source.kt", "before")
        sm.updateKnownState(listOf("source.kt"))
        sm.onTurnStart("session")
        writeDisk("source.kt", "after")
        writeDisk("module/target/output.txt", "generated")
        writeDisk("archive.jar.original", "PK\u0000binary")
        writeDisk("large.log", "x".repeat(2 * 1024 * 1024))
        val paths = listOf("source.kt", "module/target/output.txt", "archive.jar.original", "large.log")
        paths.forEach { sm.onFileEdited("session", it) }

        val snapshot = checkNotNull(sm.onTurnEnd("session"))

        assertEquals(setOf("source.kt"), sm.getKnownFilePaths())
        val diffs = sm.getProcessedDiffs(
            listOf(FileDiff("source.kt", "", 1, 1, "modified")), snapshot
        )
        assertEquals(1, diffs.size)
        assertEquals("before", diffs.single().resolvedBefore)
        assertEquals("after", diffs.single().resolvedAfter)
    }

    @Test
    fun unsafeReplacementEvictsPreviouslyCachedText() {
        writeDisk("file.txt", "old text")
        sm.updateKnownState(listOf("file.txt"))
        writeDisk("file.txt", "\u0000binary")
        sm.updateKnownState(listOf("file.txt"))
        assertTrue(sm.getKnownFilePaths().isEmpty())
    }

    private fun snapshotWith(
        capturedBefore: Map<String, String> = emptyMap(),
        knownStates: Map<String, String> = emptyMap(),
        aiCreated: Set<String> = emptySet(),
        serverEdited: Set<String> = emptySet(),
        vfsChanged: Set<String> = emptySet()
    ): TurnSnapshot = TurnSnapshot(
        turnNumber = 1,
        vfsChangedFiles = vfsChanged + capturedBefore.keys + serverEdited + aiCreated,
        serverEditedFiles = serverEdited,
        aiCreatedFiles = aiCreated,
        userEditedFiles = emptySet(),
        baselineLabel = null,
        knownFileStates = knownStates,
        capturedBeforeContent = capturedBefore
    )

    @Test
    fun lateCreationRequiresACurrentClaimAndSupportsRescue() {
        val paths = setOf("new.kt", "other.kt", "rescued.kt")
        paths.forEach { writeDisk(it, "") }
        val entries = sm.getProcessedDiffs(
            paths.minus("rescued.kt").map { FileDiff(it, "", 0, 0, "added") },
            snapshotWith(serverEdited = paths - "other.kt"), extraAiCreatedFiles = paths
        )
        assertEquals(setOf("new.kt", "rescued.kt"), entries.map { it.file }.toSet())
        assertTrue(entries.all { it.isNewFile })
    }

    @Test
    fun deletedReportMustNotOfferToOverwriteARecreatedFile() {
        writeDisk("a.kt", "recreated by user")
        val snapshot = snapshotWith(capturedBefore = mapOf("a.kt" to "old"), serverEdited = setOf("a.kt"))
        val entries = sm.getProcessedDiffs(listOf(FileDiff("a.kt", "", 0, 1, "deleted")), snapshot)
        assertTrue(entries.none { it.canApply })
    }

    @Test
    fun deletionInvalidatesTheBaselineBeforeRecreation() {
        writeDisk("a.kt", "old")
        sm.updateKnownState(listOf("a.kt"))
        assertTrue(File(projectDir, "a.kt").delete())
        sm.updateKnownState(listOf("a.kt"))
        sm.onTurnStart("next")
        writeDisk("a.kt", "new")
        assertTrue(checkNotNull(sm.onTurnEnd("next")).knownFileStates.isEmpty())
    }

    @Test
    fun unsafeAfterIsNeitherTextNorDeletion() {
        writeDisk("large", "x".repeat(1024 * 1024 + 1))
        File(projectDir, "invalid").writeBytes(byteArrayOf(-1))
        File(projectDir, "directory").mkdir()
        val paths = setOf("large", "invalid", "directory")
        val snapshot = snapshotWith(capturedBefore = paths.associateWith { "old" }, serverEdited = paths)
        assertTrue(sm.getProcessedDiffs(listOf(FileDiff("large", "", 1, 1, "modified")), snapshot).isEmpty())
    }

    @Test
    fun fallbackCacheEvictsOldTextUnderWeightPressure() {
        val text = "x".repeat(1024 * 1024)
        val files = (0..16).map { "$it.txt" }
        files.forEach { writeDisk(it, text) }
        sm.updateKnownState(files)
        assertTrue(files.first() !in sm.getKnownFilePaths())
        assertTrue(files.last() in sm.getKnownFilePaths())
    }

    @Test
    fun displayedBatchExcludesHistoryAndReplacementSnapshots() {
        fun record(path: String) = sm.getProcessedDiffs(
            listOf(FileDiff(path, "", 1, 1, "modified")),
            snapshotWith(capturedBefore = mapOf(path to "before"), serverEdited = setOf(path))
        ).single()
        writeDisk("history.kt", "historical edit")
        record("history.kt")
        writeDisk("a.kt", "AI edit")
        writeDisk("b.kt", "AI edit")
        val a = record("a.kt")
        val b = record("b.kt")
        val batch = DiffReviewBatch(listOf(a, b))
        assertFalse(batch.replace(a.copy(), a.copy(refreshed = true)))
        assertSame(a, batch.remaining(sm).first())
        assertEquals(listOf(a, b), batch.remaining(sm))
        writeDisk("a.kt", "newer turn")
        record("a.kt")
        assertEquals(listOf(b), batch.remaining(sm))
        assertEquals(3, sm.getAllDiffEntries().size)
    }

    @Test
    fun overlappingTurnsDoNotReplaceOrRedisplayIdenticalPendingDiffs() {
        writeDisk("a.kt", "after")
        val snapshot = snapshotWith(capturedBefore = mapOf("a.kt" to "before"), serverEdited = setOf("a.kt"))
        val diff = FileDiff("a.kt", "first patch", 1, 1, "modified")
        val original = sm.getProcessedDiffs(listOf(diff), snapshot).single()
        val batch = DiffReviewBatch(listOf(original))

        val repeated = sm.getProcessedDiffs(
            listOf(diff.copy(patch = "different wire representation")), snapshot.copy(turnNumber = 2)
        )
        assertTrue(repeated.isEmpty())
        assertSame(original, sm.getDiffForFile("a.kt"))
        assertEquals(listOf(original), batch.remaining(sm))

        writeDisk("a.kt", "new edit")
        val changed = sm.getProcessedDiffs(listOf(diff), snapshot.copy(turnNumber = 3)).single()
        assertEquals("new edit", changed.resolvedAfter)
        assertTrue(batch.remaining(sm).isEmpty())
    }

    @Test
    fun changedBaselineAndClearedScopeCanBeDisplayedAgain() {
        writeDisk("a.kt", "after")
        val diff = listOf(FileDiff("a.kt", "", 1, 1, "modified"))
        val snapshot = snapshotWith(capturedBefore = mapOf("a.kt" to "before"), serverEdited = setOf("a.kt"))
        sm.getProcessedDiffs(diff, snapshot)
        val changedBaseline = snapshot.copy(capturedBeforeContent = mapOf("a.kt" to "another baseline"))
        assertEquals("another baseline", sm.getProcessedDiffs(diff, changedBaseline).single().resolvedBefore)
        sm.clear()
        assertEquals(1, sm.getProcessedDiffs(diff, snapshot).size)
    }

    @Test
    fun deletedEmptyFileIsStillAChange() {
        val snapshot = snapshotWith(capturedBefore = mapOf("empty.txt" to ""), serverEdited = setOf("empty.txt"))
        val entries = sm.getProcessedDiffs(
            listOf(FileDiff("empty.txt", "", 0, 0, "deleted")),
            snapshot
        )
        assertEquals(1, entries.size)
        assertEquals("", entries.single().resolvedBefore)
        assertTrue(sm.getProcessedDiffs(emptyList(), snapshot).isEmpty())
        assertSame(entries.single(), sm.getDiffForFile("empty.txt"))
    }

    @Test
    fun switchingDirectoryDiscardsPendingAndLateDiffResponses() {
        val other = File(projectDir, "other").apply { mkdirs() }
        writeDisk("a.kt", "AI edit")
        sm.onTurnStart("session")
        sm.onFileEdited("session", "a.kt")
        val snapshot = checkNotNull(sm.onTurnEnd("session")).copy(
            capturedBeforeContent = mapOf("a.kt" to "original")
        )
        val diffs = listOf(FileDiff("a.kt", "", 1, 1, status = "modified"))
        assertEquals(1, sm.getProcessedDiffs(diffs, snapshot).size)
        sm.activeBasePath = other.absolutePath
        assertTrue(sm.getAllDiffEntries().isEmpty())
        File(other, "a.kt").writeText("AI edit")
        assertTrue(sm.getProcessedDiffs(diffs, snapshot).isEmpty())
    }

    @Test
    fun customDirectoryDiffReadsTheSessionFileInsteadOfTheProjectFile() {
        val sessionDir = File(projectDir, "session").apply { mkdirs() }
        sm.activeBasePath = sessionDir.absolutePath
        writeDisk("a.kt", "unrelated project file")
        File(sessionDir, "a.kt").writeText("AI edit")
        val entries = sm.getProcessedDiffs(
            listOf(FileDiff("a.kt", "", 1, 1, status = "modified")),
            snapshotWith(capturedBefore = mapOf("a.kt" to "original"), serverEdited = setOf("a.kt"))
        )
        assertEquals("AI edit", entries.single().resolvedAfter)
        assertEquals(entries.single(), sm.getDiffForFile(File(sessionDir, "a.kt").absolutePath))
    }

    @Test
    fun missingFileWithCapturedContentIsNotAnAgentDeletion() {
        val entries = sm.getProcessedDiffs(
            emptyList(), snapshotWith(capturedBefore = mapOf("gone.kt" to "old"))
        )
        assertTrue(entries.isEmpty())
        assertTrue(sm.getAllDiffEntries().isEmpty())
    }

    @Test
    fun staleServerDiffWithLateVfsEventDoesNotBecomeAnAgentEdit() {
        writeDisk("a.kt", "new")
        val entries = sm.getProcessedDiffs(
            listOf(FileDiff("a.kt", "", 1, 1, status = "modified")),
            snapshotWith(knownStates = mapOf("a.kt" to "old")),
            extraVfsEvents = setOf("a.kt")
        )
        assertTrue(entries.isEmpty())
        assertTrue(sm.getAllDiffEntries().isEmpty())
    }

    @Test
    fun allClaimedFilesRemainPendingIncludingRescuedModificationAndDeletion() {
        writeDisk("a.kt", "new a")
        writeDisk("b.kt", "new b")
        writeDisk("new.kt", "created")
        val files = setOf("a.kt", "b.kt", "new.kt", "gone.kt")
        val entries = sm.getProcessedDiffs(
            listOf(FileDiff("a.kt", "", 1, 1, status = "modified"),
                FileDiff("new.kt", "", 1, 0, status = "added")),
            snapshotWith(
                capturedBefore = mapOf("a.kt" to "old a", "b.kt" to "old b", "gone.kt" to "old gone"),
                serverEdited = files,
                aiCreated = setOf("new.kt")
            )
        )
        assertEquals(files, entries.map { it.file }.toSet())
        assertEquals(files, sm.getAllDiffEntries().map { it.file }.toSet())
    }

    @Test
    fun addedStatusCannotOverrideAnOriginal() {
        writeDisk("new.kt", "fun new() {}")
        val d = FileDiff("new.kt", "@@ -0,0 +1 @@", 1, 0, status = "added")

        val entry = sm.getProcessedDiffs(
            listOf(d),
            snapshotWith(capturedBefore = mapOf("new.kt" to "original"), serverEdited = setOf("new.kt"))
        ).first { it.file == "new.kt" }

        assertEquals("original", entry.resolvedBefore)
        assertEquals("modified", entry.diff.status)
    }

    /**
     * A modified file resolves "before" from the snapshot and "after" from the current disk content,
     * because the wire no longer carries either side.
     */
    @Test
    fun modifiedFileUsesCapturedBeforeAndDiskAfter() {
        writeDisk("a.kt", "new")
        val d = FileDiff("a.kt", "@@ -1 +1 @@", 1, 1, status = "modified")

        val entry = sm.getProcessedDiffs(
            listOf(d),
            snapshotWith(capturedBefore = mapOf("a.kt" to "old"), serverEdited = setOf("a.kt"))
        ).first { it.file == "a.kt" }

        assertEquals("old", entry.beforeContent)
        assertEquals("new", entry.resolvedAfter)
    }

    /**
     * A deleted file keeps its snapshot "before" and reports an empty "after" (the file is gone).
     */
    @Test
    fun deletedFileUsesCapturedBeforeAndEmptyAfter() {
        val d = FileDiff("gone.kt", "@@ -1,3 +0,0 @@", 0, 3, status = "deleted")

        val entry = sm.getProcessedDiffs(
            listOf(d),
            snapshotWith(capturedBefore = mapOf("gone.kt" to "old"), serverEdited = setOf("gone.kt"))
        ).first { it.file == "gone.kt" }

        assertEquals("old", entry.beforeContent)
        assertEquals("", entry.resolvedAfter)
    }

    /**
     * A VFS event outside the project (another IDE window edited a file) must never reach the diff
     * pipeline: the window would otherwise show that other project's file as an agent diff.
     */
    @Test
    fun fileOutsideTheProjectIsNeverShown() {
        val otherProject = Files.createTempDirectory("other-project").toFile()
        try {
            val foreign = File(otherProject, "main.kt")
            foreign.writeText("foreign content")
            val d = FileDiff(foreign.absolutePath, "", 1, 1, status = "modified")

            val entries = sm.getProcessedDiffs(
                listOf(d),
                snapshotWith(vfsChanged = setOf(foreign.absolutePath))
            )

            assertTrue("foreign file leaked into the diff list: ${entries.map { it.file }}", entries.isEmpty())
        } finally {
            otherProject.deleteRecursively()
        }
    }

    /**
     * A `git pull` / `git merge` rewrites the working tree, but those files are not agent edits.
     * The server may still report them as session diffs, so the pipeline has to drop them.
     */
    @Test
    fun gitOperationFilesAreNotShown() {
        writeDisk("pulled.kt", "pulled content")
        sm.changeScope.classify(File(projectDir, ".git/MERGE_HEAD").path)
        assertEquals(
            ChangeScope.Verdict.IGNORE_GIT_OPERATION,
            sm.changeScope.classify(File(projectDir, "pulled.kt").path)
        )

        val d = FileDiff("pulled.kt", "", 2, 2, status = "modified")
        val entries = sm.getProcessedDiffs(
            listOf(d),
            snapshotWith(capturedBefore = mapOf("pulled.kt" to "old content"), serverEdited = setOf("pulled.kt"))
        )

        assertTrue("git operation diff leaked: ${entries.map { it.file }}", entries.isEmpty())
    }

    /** Binary files cannot be rendered as text diffs (a PNG reads back as garbage). */
    @Test
    fun binaryFilesAreNotShown() {
        writeDisk("logo.png", "\u0000\u0001binary")
        val d = FileDiff("logo.png", "", 1, 1, status = "modified")

        val entries = sm.getProcessedDiffs(
            listOf(d),
            snapshotWith(capturedBefore = mapOf("logo.png" to "\u0000old binary"), serverEdited = setOf("logo.png"))
        )

        assertTrue("binary diff leaked: ${entries.map { it.file }}", entries.isEmpty())
    }
}

/** Test double: keeps LocalHistory out of the picture (no IDE application in unit tests). */
private class V2TestSessionManager(project: Project) : SessionManager(project) {
    override fun createSystemLabel(name: String): Label? = null
}
