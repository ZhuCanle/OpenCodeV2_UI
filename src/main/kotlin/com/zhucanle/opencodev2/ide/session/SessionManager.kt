package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.diagnostics.ReviewStats
import com.zhucanle.opencodev2.ide.session.FileSnapshotStore.Companion.MAX_SNAPSHOT_BYTES
import com.zhucanle.opencodev2.ide.util.PathUtil
import com.zhucanle.opencodev2.ide.util.WorkspacePaths

import com.intellij.history.Label
import com.intellij.history.LocalHistory
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileEvent
import com.intellij.openapi.vfs.VirtualFileListener
import com.intellij.openapi.vfs.VirtualFileMoveEvent
import com.intellij.openapi.vfs.VirtualFilePropertyEvent
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.ExternalChangeAction
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.annotations.VisibleForTesting

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

internal sealed interface RefreshResult {
    data class Replaced(val entry: DiffEntry) : RefreshResult
    data object NoChange : RefreshResult
    data class Refused(val reason: StageResult) : RefreshResult
}

/**
 * Manages the diff state for a single AI "turn" (busy -> idle cycle).
 *
 * Design principles:
 * 1. Each turn is isolated by turnNumber
 * 2. State is snapshotted at turn end to avoid race conditions
 * 3. LocalHistory for reliable before-state restoration
 */
open class SessionManager(private val project: Project) : Disposable {

    private val logger = Logger.getInstance(SessionManager::class.java)

    // ==================== Turn State ====================

    /**
     * One active AI turn.
     *
     * A project can run several opencode sessions at the same time (the terminal TUI and the web UI,
     * for instance), so every turn owns its own change sets. Before, the state was global: the
     * second `session.execution.started` was ignored and its diffs were folded into the first turn.
     */
    private class TurnState(
        val number: Int,
        val label: Label?,
        val scopeVersion: Int,
        val turnVersion: Int,
        val gitCheckout: GitCheckoutBaseline?
    ) {
        val vfsChangedFiles = ConcurrentHashMap.newKeySet<String>()
        val serverEditedFiles = ConcurrentHashMap.newKeySet<String>()
        val aiCreatedFiles = ConcurrentHashMap.newKeySet<String>()
        val existedBefore = ConcurrentHashMap.newKeySet<String>()

        /** Known file contents at the start of this turn (the 'Before' baseline). */
        @Volatile
        var knownAtStart: Map<String, String> = emptyMap()
    }

    /** Monotonic counter shared by all sessions, so log lines stay unique. */
    private val turnCounter = AtomicInteger(0)

    /** Active turns, keyed by session id. */
    private val turns = ConcurrentHashMap<String, TurnState>()

    /**
     * Files changed while no turn was active (the gap between two turns). They are synced into
     * [lastKnownFileStates] at the next turn start, so the new turn's baseline includes them.
     */
    private val gapChangedFiles = ConcurrentHashMap.newKeySet<String>()

    // Guarded by scopeLock. Invalidate when a new recipient can need the same notification.
    private var lastRecordedPath: String? = null

    // A deletion or relocation invalidates creation evidence for every turn already started, even when
    // another session starts before the old diff arrives. Guarded by scopeLock.
    private val deletedThroughTurn = LinkedHashMap<String, Int>()
    private var evictedThroughTurn = 0

    // Guarded by scopeLock. Each concurrent read has its own identity, even for the same path.
    private class CacheRead(val path: String)
    private val activeCacheReads = mutableSetOf<CacheRead>()

    private fun evidenceKey(path: String) = if (PathUtil.isWindows()) path.lowercase() else path

    private fun creationRevoked(path: String, turn: Int): Boolean = synchronized(scopeLock) {
        if (turn <= evictedThroughTurn) return true
        if (deletedThroughTurn.isEmpty()) return false
        val absolute = absolutePathOf(path) ?: return true
        generateSequence(File(evidenceKey(absolute))) { it.parentFile }.any {
            turn <= (deletedThroughTurn[it.invariantSeparatorsPath] ?: 0)
        }
    }

    // Guarded by scopeLock. Never enumerate the disk or VFS children of a removed directory.
    private fun revokeCreation(absolute: String, path: String, directory: Boolean, publishedOnly: Boolean) {
        val scan = directory || PathUtil.isWindows()
        val base = currentBasePath()
        val coversBase = directory && base != null && PathUtil.isUnderVfsRoot(absolute, base)
        val ignoreCase = PathUtil.isWindows()
        val prefix = "$path/"
        fun affected(key: String): Boolean {
            if (coversBase && !File(key).isAbsolute) return true
            return key.equals(path, ignoreCase) || (directory && key.startsWith(prefix, ignoreCase))
        }
        fun revoke(entry: DiffEntry): Boolean {
            if (!entry.isNewFile) return false
            // Retain evidence only to cancel a matching deletion, never to authorize a later Reject.
            if (!publishedOnly) entry.sessionId?.let { latestExecution[it]?.removedAdditions?.put(entry.file, entry) }
            return true
        }
        if (scan) {
            pendingDiffs.entries.removeIf { affected(it.key) && revoke(it.value) }
        } else if (pendingDiffs[path]?.let(::revoke) == true) {
            pendingDiffs.remove(path)
        }
        if (publishedOnly) return
        activeCacheReads.removeIf { affected(it.path) }
        if (scan) lastKnownFileStates.invalidateMatching(::affected)
        else lastKnownFileStates.update(path, FileState.Unknown)
        fun invalidate(paths: MutableSet<String>) {
            if (scan) paths.removeIf(::affected) else paths.remove(path)
        }
        latestExecution.values.forEach { invalidate(it.created) }
        turns.values.forEach { invalidate(it.aiCreatedFiles) }
        val turn = turnCounter.get()
        if (turn == 0) return
        val key = evidenceKey(absolute)
        deletedThroughTurn.remove(key)
        deletedThroughTurn[key] = turn
        // Bound retained paths. Older in-flight turns lose deletion privileges on eviction.
        if (deletedThroughTurn.size > 4096) {
            val oldest = deletedThroughTurn.entries.first()
            evictedThroughTurn = oldest.value
            deletedThroughTurn.remove(oldest.key)
        }
    }

    private val lastKnownFileStates = FileSnapshotStore()
    private val vfsCounters = VfsCounters()

    internal fun vfsStats(): VfsStats = vfsCounters.snapshot()
    internal fun cacheStats(): CacheStats = lastKnownFileStates.stats()
    internal val pendingCount get() = pendingDiffs.size

    // All outcomes are published on the EDT. Keep totals across workspace resets.
    @Volatile internal var reviewStats = ReviewStats()
        private set

    // ==================== Pending Diffs ====================
    
    /** Pending diffs awaiting user action, keyed by relative file path */
    private val pendingDiffs = ConcurrentHashMap<String, DiffEntry>()

    // ==================== Change Scope ====================

    private val scopeLock = Any()
    private val scopeVersion = AtomicInteger(0)
    private val turnVersion = AtomicInteger(0)

    // Only lightweight edit tracking survives execution end, not the label or baseline cache.
    // The worker and the document listener serialize publication and vetoes under scopeLock.
    private class ReviewExecution(val number: Int) {
        val userEdits = mutableSetOf<String>()
        val published = mutableMapOf<String, DiffEntry>()
        val removedAdditions = mutableMapOf<String, DiffEntry>()
        val claims = mutableSetOf<String>()
        val changed = mutableSetOf<String>()
        val created = mutableSetOf<String>()
    }

    private val latestExecution = ConcurrentHashMap<String, ReviewExecution>()

    // Order claims by start number and retain them after decisions to block older responses.
    private val fileClaims = LinkedHashMap<String, Int>()
    private var expiredThrough = 0

    // Guarded by scopeLock.
    private fun claim(path: String, execution: ReviewExecution) {
        val number = execution.number
        execution.claims.add(path)
        if (number <= expiredThrough || number <= (fileClaims[path] ?: 0)) return
        fileClaims.remove(path)
        fileClaims[path] = number
        if (fileClaims.size > 8192) {
            val oldest = fileClaims.entries.first()
            expiredThrough = maxOf(expiredThrough, oldest.value)
            fileClaims.remove(oldest.key)
        }
    }

    /** Late step files have already passed the same scope filter as active-turn edits. */
    internal fun reserveStepFiles(snapshot: TurnSnapshot) = synchronized(scopeLock) {
        if (snapshot.sessionId != null && isCurrentTurn(snapshot)) {
            val execution = latestExecution[snapshot.sessionId] ?: return@synchronized
            snapshot.serverEditedFiles.forEach { raw -> reviewKey(raw)?.let { claim(it, execution) } }
        }
    }

    internal fun isCurrentCandidate(snapshot: TurnSnapshot, path: String): Boolean = synchronized(scopeLock) {
        if (!isCurrentTurn(snapshot) || path in snapshot.userEditedFiles) return@synchronized false
        val session = snapshot.sessionId ?: return@synchronized true
        val execution = latestExecution[session] ?: return@synchronized false
        snapshot.turnNumber > expiredThrough && fileClaims[path] == snapshot.turnNumber &&
            path !in execution.userEdits
    }

    internal fun currentCandidates(snapshot: TurnSnapshot): Set<String> {
        if (!isCurrentTurn(snapshot)) return emptySet()
        return snapshot.serverEditedFiles.filterTo(linkedSetOf()) { path ->
            isCurrentCandidate(snapshot, path) && isOwnedChange(path)
        }
    }

    /**
     * Working directory of the active session. It differs from [Project.getBasePath] when a custom
     * base path is configured, and file changes under it still belong to this window.
     */
    @Volatile
    var activeBasePath: String? = null
        set(value) {
            synchronized(scopeLock) {
                val oldRoot = field ?: project.basePath
                val newRoot = value ?: project.basePath
                if (oldRoot != newRoot &&
                    (oldRoot == null || newRoot == null || !PathUtil.sameDirectory(oldRoot, newRoot))) {
                    clear()
                }
                field = value
            }
        }

    private fun currentBasePath(): String? = activeBasePath ?: project.basePath

    internal fun referencePath(file: String): String =
        currentBasePath()?.let { WorkspacePaths(it).reference(file) } ?: PathUtil.toSystemIndependentPath(file)

    internal fun reviewKey(file: String): String? = PathUtil.reviewKey(currentBasePath(), file)

    fun isCurrentScope(version: Int?): Boolean = version == null || version == scopeVersion.get()

    fun isCurrentTurn(snapshot: TurnSnapshot): Boolean = isCurrentScope(snapshot.scopeVersion) &&
        (snapshot.turnVersion == null || snapshot.turnVersion == turnVersion.get()) &&
        (snapshot.sessionId == null || latestExecution[snapshot.sessionId]?.number == snapshot.turnNumber)

    internal fun finishReview(snapshot: TurnSnapshot) {
        val session = snapshot.sessionId ?: return
        synchronized(scopeLock) {
            if (isCurrentTurn(snapshot)) latestExecution.remove(session)
        }
    }

    /** Which VFS changes this window may claim; see [ChangeScope]. */
    @VisibleForTesting
    internal val changeScope = ChangeScope(roots = { workspaceRoots() })

    /**
     * Directories whose file changes belong to this window: the project base path, the session's
     * custom working directory, and every attached content root (a multi-module project keeps its
     * modules outside `basePath`).
     */
    private fun workspaceRoots(): List<String> {
        val roots = mutableListOf<String>()
        project.basePath?.let { roots.add(it) }
        activeBasePath?.let { roots.add(it) }
        if (ApplicationManager.getApplication() != null) {
            runReadAction {
                if (!project.isDisposed) {
                    project.getService(ProjectRootManager::class.java)?.contentRoots?.forEach { roots.add(it.path) }
                }
            }
        }
        return roots
    }

    private fun absolutePathOf(filePath: String): String? {
        return PathUtil.resolveLiteralPath(currentBasePath(), filePath)
    }

    /** True when [filePath] (relative or absolute) belongs to this window's project. */
    internal fun isOwnedChange(filePath: String): Boolean =
        absolutePathOf(filePath)?.let { changeScope.isOwned(it) } ?: false

    private fun generated(path: String): Boolean =
        path.startsWith("target/") || path.startsWith("build/") || path.startsWith(".gradle/") ||
            "/target/" in path || "/build/" in path || "/.gradle/" in path

    internal open fun readSnapshot(path: String): FileState {
        val absolute = absolutePathOf(path) ?: return FileState.Unknown
        val relative = PathUtil.relativizeToProject(currentBasePath(), absolute)
        if (generated(relative)) return FileState.Unknown
        return FileSnapshotStore.read(File(absolute))
    }

    // ==================== Document Listener ====================
    
    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (latestExecution.isEmpty() ||
                ApplicationManager.getApplication().hasWriteAction(ExternalChangeAction::class.java)) return
            val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
            applyChange(file, Change.USER_EDIT)
        }
    }

    private enum class Change { BEFORE, WRITE, CREATE, DELETE, USER_EDIT }

    @VisibleForTesting
    internal val vfsListener: VirtualFileListener = object : VirtualFileListener {
        override fun fileCreated(event: VirtualFileEvent) = record(event, Change.CREATE)
        override fun beforeFileDeletion(event: VirtualFileEvent) = record(event, Change.BEFORE)
        override fun beforeContentsChange(event: VirtualFileEvent) = record(event, Change.BEFORE)
        override fun fileDeleted(event: VirtualFileEvent) = record(event, Change.DELETE)
        override fun contentsChanged(event: VirtualFileEvent) = record(event, Change.WRITE)
        override fun fileMoved(event: VirtualFileMoveEvent) {
            relocate(event.file, event.oldParent, event.file.name)
        }

        override fun propertyChanged(event: VirtualFilePropertyEvent) {
            if (event.propertyName != VirtualFile.PROP_NAME) return
            relocate(event.file, event.parent ?: return, event.oldValue as? String ?: return)
        }

        private fun relocate(file: VirtualFile, parent: VirtualFile, oldName: String) {
            val version = scopeVersion.get()
            val generation = turnVersion.get()
            val old = PathUtil.resolveLiteralPath(parent.path, oldName) ?: return
            val removed = applyChange(file, Change.DELETE, version = version, generation = generation, location = old)
            val moved = applyChange(file, Change.DELETE, version = version, generation = generation)
            vfsCounters.record(removed || moved)
        }

        private fun record(event: VirtualFileEvent, change: Change) {
            vfsCounters.record(applyChange(event.file, change, change == Change.CREATE && event.isFromRefresh))
        }
    }

    /** Only lexical VFS checks here. Never resolve aliases, read text or acquire a read action under scopeLock. */
    private fun applyChange(
        file: VirtualFile, change: Change, refreshed: Boolean = false,
        version: Int = scopeVersion.get(), generation: Int = turnVersion.get(), location: String? = null
    ): Boolean {
        if (change != Change.DELETE && !file.isValid) return false
        val absolute = location ?: PathUtil.toSystemIndependentPath(file.path)
        val directory = file.isDirectory
        val gitMetadata = "/.git/" in absolute
        if (!gitMetadata && change != Change.DELETE && directory) return false
        val base = currentBasePath()
        val path = PathUtil.relativizeToProject(base, absolute)
        // These trees cannot produce snapshots. Keep Git markers, deletion vetoes and user edits independent.
        if (change != Change.DELETE && change != Change.USER_EDIT && generated(path) &&
            !gitMetadata && !pendingDiffs.containsKey(path)) return false
        if ((base == null || !PathUtil.isUnderVfsRoot(base, absolute)) &&
            workspaceRoots().none { PathUtil.isUnderVfsRoot(it, absolute) }) return false

        return synchronized(scopeLock) {
            if (version != scopeVersion.get()) return false
            if (generation != turnVersion.get()) {
                // Revoke only the retained review. Never replay an old callback into a new turn.
                if (change != Change.DELETE) return false
                revokeCreation(absolute, path, directory, publishedOnly = true)
                return true
            }
            val verdict = changeScope.classifyOwnedVfsPath(absolute)
            if (verdict == ChangeScope.Verdict.IGNORE_METADATA) return false
            if (change == Change.DELETE) revokeCreation(absolute, path, directory, publishedOnly = false)
            if (verdict == ChangeScope.Verdict.IGNORE_GIT_OPERATION) {
                pendingDiffs.remove(path)
                lastKnownFileStates.update(path, FileState.Unknown)
                if (change != Change.USER_EDIT) return true
            }
            if (directory) return true
            when (change) {
                Change.USER_EDIT -> {
                    // Late steps may claim any path, even during another session's execution.
                    latestExecution.values.forEach { execution ->
                        execution.userEdits.add(path)
                        val published = execution.published.remove(path)
                        if (published != null && pendingDiffs[path] === published) pendingDiffs.remove(path)
                    }
                    true
                }
                Change.BEFORE -> {
                    var added = false
                    turns.values.forEach {
                        if (path !in it.aiCreatedFiles && it.existedBefore.add(path)) added = true
                    }
                    added
                }
                else -> {
                    if (refreshed) noteCreation(path)
                    recordChangedPath(path) || change != Change.WRITE
                }
            }
        }
    }

    // A refresh may belong to an ended execution. Never grant ambiguous creation evidence.
    private fun noteCreation(path: String) {
        val claimedBy = fileClaims[path]
        val owner = if (claimedBy != null) {
            latestExecution.values.singleOrNull { path in it.claims }?.takeIf { it.number == claimedBy }
        } else {
            latestExecution.values.singleOrNull()
        } ?: return
        if (path !in owner.changed && !creationRevoked(path, owner.number)) {
            owner.created.add(path)
            turns.values.firstOrNull { it.number == owner.number }?.aiCreatedFiles?.add(path)
        }
    }

    // Only the set updates are idempotent. Git, user, creation and deletion evidence runs first.
    private fun recordChangedPath(path: String): Boolean {
        if (lastRecordedPath == path) return false
        lastRecordedPath = path
        if (latestExecution.isEmpty() && turns.isEmpty()) return gapChangedFiles.add(path)
        var added = false
        latestExecution.values.forEach { if (it.changed.add(path)) added = true }
        if (turns.isEmpty()) return gapChangedFiles.add(path) || added
        turns.values.forEach { if (it.vfsChangedFiles.add(path)) added = true }
        return added
    }

    // ==================== Turn Lifecycle ====================

    /**
     * Called when a session becomes busy. Starts a turn for [sessionId].
     *
     * @return true when a new turn was started; false when that session already has one running
     */
    open fun onTurnStart(sessionId: String, current: () -> Boolean = { true }): Boolean {
        val version = scopeVersion.get()
        val generation = turnVersion.get()
        val number = synchronized(scopeLock) {
            if (!current() || turns.containsKey(sessionId) ||
                version != scopeVersion.get() || generation != turnVersion.get()) {
                return false
            }
            lastRecordedPath = null
            turnCounter.incrementAndGet().also { latestExecution[sessionId] = ReviewExecution(it) }
        }

        // Gap state synchronization: files changed while no turn was active become the baseline of
        // the new turn (startOfTurnKnownState then includes user edits made during the gap).
        if (gapChangedFiles.isNotEmpty()) {
            val gap = gapChangedFiles.toList()
            logger.info("Syncing ${gap.size} gap-changed files to known state")
            updateKnownState(gap, version, generation)
            synchronized(scopeLock) {
                if (!current() || generation != turnVersion.get()) return false
                gapChangedFiles.removeAll(gap.toSet())
                lastRecordedPath = null
            }
        }
        if (!current() || generation != turnVersion.get()) return false
        val checkout = GitCheckoutBaseline.capture(currentBasePath())
        val state = TurnState(number, createSystemLabel("OpenCode Turn #$number Start"), version, generation, checkout)
        state.knownAtStart = lastKnownFileStates.snapshot()
        synchronized(scopeLock) {
            if (!current() || version != scopeVersion.get() || generation != turnVersion.get() ||
                latestExecution[sessionId]?.number != number) return false
            lastRecordedPath = null
            turns[sessionId] = state
        }

        logger.info("[Turn #$number] STARTED (session $sessionId)")
        return true
    }

    /**
     * Called when a session finishes working. Returns the snapshot of that session's turn.
     *
     * @return the state needed for diff processing, or null when [sessionId] had no active turn
     */
    open fun onTurnEnd(sessionId: String, current: () -> Boolean = { true }): TurnSnapshot? {
        val state = synchronized(scopeLock) {
            if (!current()) return null
            lastRecordedPath = null
            turns.remove(sessionId)
        }
        if (state == null) {
            logger.warn("[Session $sessionId] onTurnEnd: no active turn, ignored")
            return null
        }

        // Update lastKnownFileStates with the current content of the files this turn touched, so
        // the NEXT turn can use it as its 'Before' state (especially after a deletion, where
        // LocalHistory may have nothing).
        val snapshot = TurnSnapshot(
            sessionId = sessionId,
            turnNumber = state.number,
            vfsChangedFiles = state.vfsChangedFiles.toSet(),
            serverEditedFiles = state.serverEditedFiles.toSet(),
            aiCreatedFiles = state.aiCreatedFiles.toSet(),
            userEditedFiles = synchronized(scopeLock) {
                latestExecution[sessionId]?.takeIf { it.number == state.number }?.userEdits?.toSet().orEmpty()
            },
            baselineLabel = state.label,
            knownFileStates = state.knownAtStart,
            scopeVersion = state.scopeVersion,
            turnVersion = state.turnVersion,
            existedBefore = state.existedBefore.toSet(),
            gitCheckout = state.gitCheckout
        )
        updateKnownState(
            (snapshot.vfsChangedFiles + snapshot.serverEditedFiles + snapshot.aiCreatedFiles).toList(),
            snapshot = snapshot
        )

        logger.info(
            "[Turn #${state.number}] ENDED (session $sessionId): " +
                "vfs=${snapshot.vfsChangedFiles.size}, server=${snapshot.serverEditedFiles.size}, " +
                "captured=${snapshot.capturedBeforeContent.size}"
        )
        return snapshot
    }

    /**
     * Called when OpenCode edits a file (from the `session.step.ended` SSE event's `files[]`).
     */
    fun onFileEdited(sessionId: String, filePath: String, current: () -> Boolean = { true }) {
        val relativePath = reviewKey(filePath) ?: return
        if (!isOwnedChange(relativePath)) {
            if (logger.isDebugEnabled) logger.debug("[Scope] Ignoring server-reported edit outside the project: $filePath")
            return
        }
        val state = turns[sessionId]
        if (state == null) {
            if (logger.isDebugEnabled) logger.debug("[Session $sessionId] Edit outside a turn: $relativePath")
            return
        }
        synchronized(scopeLock) {
            if (!current() || turns[sessionId] !== state) return
            val execution = latestExecution[sessionId]?.takeIf { it.number == state.number } ?: return
            claim(relativePath, execution)
            state.serverEditedFiles.add(relativePath)
        }
        if (logger.isDebugEnabled) logger.debug("[Turn #${state.number}] Server reported edit: $relativePath")
    }

    init {
        // Skip listener registration in test mode if Application is not loaded
        if (ApplicationManager.getApplication() != null) {
            EditorFactory.getInstance().eventMulticaster.addDocumentListener(documentListener, this)
            VirtualFileManager.getInstance().addVirtualFileListener(vfsListener, this)
        }
    }

    // ==================== Test Hooks ====================
    
    protected open fun createSystemLabel(name: String): Label? {
        return try {
            LocalHistory.getInstance().putSystemLabel(project, name)
        } catch (e: Exception) {
            // Fallback for tests or when LocalHistory is unavailable
            null
        }
    }



    // ==================== Diff Processing ====================

    /**
     * Main entry point for processing diffs.
     * Handles Rescue, Resolution, and Filtering in one place (Single Responsibility).
     * @param extraVfsEvents Additional VFS events (e.g. from post-turn refresh) to consider for affinity.
     * @param extraAiCreatedFiles Additional AI created files (from post-turn refresh).
     */
    fun getProcessedDiffs(
        serverDiffs: List<FileDiff>,
        snapshot: TurnSnapshot,
        extraVfsEvents: Set<String> = emptySet(),
        extraAiCreatedFiles: Set<String> = emptySet()
    ): List<DiffEntry> {
        val files = snapshot.serverEditedFiles.mapNotNullTo(linkedSetOf(), ::reviewKey)
        val scoped = synchronized(scopeLock) {
            if (!isCurrentTurn(snapshot)) return emptyList()
            val execution = snapshot.sessionId?.let { latestExecution[it] }
            // Only synthetic snapshots lack an execution. Live turns must never use unscoped hints.
            val changed = execution?.changed ?: extraVfsEvents
            val created = execution?.created ?: extraAiCreatedFiles
            snapshot.copy(
                serverEditedFiles = files,
                vfsChangedFiles = snapshot.vfsChangedFiles + files.filter { it in changed },
                aiCreatedFiles = snapshot.aiCreatedFiles + files.filter { it in created }
            )
        }
        val normalized = serverDiffs.mapNotNull { diff ->
            val path = reviewKey(diff.file) ?: return@mapNotNull null
            if (path == diff.file) diff else diff.copy(file = path)
        }
        return resolveDiffs(normalized, scoped)
    }

    private fun resolveDiffs(serverDiffs: List<FileDiff>, snapshot: TurnSnapshot): List<DiffEntry> {
        val candidates = currentCandidates(snapshot)
        if (candidates.isEmpty()) return emptyList()
        val baseline = snapshot.gitCheckout
        val checkout = baseline?.latestCheckout()
        if (baseline == null || checkout == null) {
            return processDiffs(serverDiffs, snapshot, emptySet())
        }
        if (checkout !is GitCheckoutBaseline.History.Checkout) return emptyList()

        logger.info("[Turn #${snapshot.turnNumber}] Checkout detected; comparing against ${checkout.revision}")
        val claims = snapshot.serverEditedFiles.toMutableSet()
        val captured = snapshot.capturedBeforeContent.toMutableMap()
        val created = snapshot.aiCreatedFiles.toMutableSet()
        val checkoutAbsent = mutableSetOf<String>()
        val adjusted = serverDiffs.associateBy { it.file }.toMutableMap()
        val paths = candidates.associateWith { absolutePathOf(it) }
        val absolutePaths = paths.values.filterNotNull()
        val readTarget = baseline.treeReader(checkout.revision, absolutePaths)
        val readOriginal = if (checkout.revision == baseline.revision) null
            else baseline.treeReader(baseline.revision, absolutePaths)
        for ((path, absolute) in paths) {
            if (absolute == null) continue
            if (!PathUtil.isUnder(baseline.root, absolute)) continue
            val target = readTarget(absolute)
            val original = if (readOriginal == null || target == null) target else readOriginal(absolute)
            if (target == null || original == null) {
                claims.remove(path)
                adjusted.remove(path)
                continue
            }
            val after = readSnapshot(path)
            if (after == FileState.Unknown) {
                claims.remove(path)
                continue
            }
            val exists = after is FileState.Text
            val checkoutOnly = if (target.exists) after == FileState.Text(target.content) else !exists
            if (target == original) {
                // A -> B -> A may delete/recreate a tracked file. Its VFS creation flag and
                // server "added" status are not evidence that the agent created a new file.
                if (target.exists) {
                    created.remove(path)
                    val status = if (exists) "modified" else "deleted"
                    adjusted[path] = FileDiff(path, "", 0, 0, status)
                }
                continue
            }
            if (checkoutOnly) {
                claims.remove(path)
                adjusted.remove(path)
                continue
            }
            val prior = originalState(path, snapshot)
            val before = (prior as? FileState.Text)?.content
            // VFS/Document baselines normalize CRLF even when Git checks out CRLF bytes.
            val normalizedBefore = before?.let { StringUtil.convertLineSeparators(it) }
            val cleanOriginal = if (original.exists) {
                normalizedBefore == StringUtil.convertLineSeparators(original.content)
            } else {
                prior == null && path !in snapshot.existedBefore
            }
            val capturedAfterCheckout = target.exists &&
                normalizedBefore == StringUtil.convertLineSeparators(target.content)
            if (!cleanOriginal && !capturedAfterCheckout) {
                // Dirty carried-over content has no trustworthy post-checkout baseline. Never
                // offer a Reject that could replace it with a different branch's committed text.
                claims.remove(path)
                adjusted.remove(path)
                continue
            }
            captured[path] = target.content
            created.remove(path)
            val status = when {
                !exists -> "deleted"
                !target.exists -> "added"
                else -> "modified"
            }
            if (status == "added") {
                created.add(path)
                checkoutAbsent.add(path)
            }
            adjusted[path] = FileDiff(path, "", 0, 0, status)
        }
        val rebased = snapshot.copy(
            serverEditedFiles = claims,
            capturedBeforeContent = captured,
            aiCreatedFiles = created
        )
        if (baseline.latestCheckout() != checkout || !isCurrentTurn(snapshot)) return emptyList()
        val entries = processDiffs(adjusted.values.toList(), rebased, checkoutAbsent, checkout.revision)
        if (baseline.latestCheckout() != checkout) {
            synchronized(scopeLock) {
                entries.forEach { if (pendingDiffs[it.file] === it) pendingDiffs.remove(it.file) }
            }
            return emptyList()
        }
        return entries
    }

    private fun processDiffs(
        serverDiffs: List<FileDiff>,
        snapshot: TurnSnapshot,
        checkoutAbsent: Set<String>,
        checkoutRevision: String? = null
    ): List<DiffEntry> {
        val version = snapshot.scopeVersion ?: scopeVersion.get()
        val generation = snapshot.turnVersion ?: turnVersion.get()
        if (!isCurrentTurn(snapshot)) return emptyList()
        val gitTouched = changeScope.gitTouchedPaths().mapTo(mutableSetOf()) {
            PathUtil.relativizeToProject(currentBasePath(), it)
        }
        val reported = serverDiffs.associateBy { it.file }
        // Start from this turn's claims. Neither a late refresh nor an old wire diff is a claim.
        val filteredEntries = snapshot.serverEditedFiles.mapNotNull { path ->
            if (!isCurrentCandidate(snapshot, path) || !isOwnedChange(path) || path in gitTouched) return@mapNotNull null
            val wire = reported[path]
            val created = path in snapshot.aiCreatedFiles
            if (wire == null) {
                if (path.startsWith(".idea/") || path.contains("idea-sandbox")) return@mapNotNull null
                if (!created && path !in snapshot.vfsChangedFiles &&
                    path !in snapshot.capturedBeforeContent) return@mapNotNull null
            }
            val after = readSnapshot(path)
            if (after == FileState.Unknown) return@mapNotNull null
            // A file may have been recreated or removed since the server produced the diff.
            if (wire != null && wire.deleted != (after == FileState.Absent)) return@mapNotNull null
            val original = if (path in checkoutAbsent) FileState.Absent else originalState(path, snapshot)
            val before = (original as? FileState.Text)?.content
            val addition = after is FileState.Text && created && wire?.newFile != false &&
                !creationRevoked(path, snapshot.turnNumber) &&
                (original == FileState.Absent || (original == null && path !in snapshot.existedBefore))
            if (before == null && !addition && (wire == null || after == FileState.Absent)) return@mapNotNull null
            if (after is FileState.Text && before == after.content) return@mapNotNull null
            val status = when {
                after == FileState.Absent -> "deleted"
                addition -> "added"
                else -> "modified"
            }
            DiffEntry(
                file = path,
                // Reviews use the resolved snapshots; do not pin a third copy as a unified patch.
                diff = wire?.takeIf { it.status == status }?.copy(patch = "") ?: FileDiff(path, "", 0, 0, status),
                isCreatedExplicitly = addition,
                resolvedBefore = if (addition) "" else before,
                resolvedAfter = (after as? FileState.Text)?.content.orEmpty(),
                scopeVersion = version,
                sessionId = snapshot.sessionId,
                gitRevision = checkoutRevision ?: snapshot.gitCheckout?.revision
            )
        }

        // Preserve identity for duplicate reports only within the same review lineage.
        return synchronized(scopeLock) {
            if (version != scopeVersion.get() || generation != turnVersion.get()) return emptyList()
            filteredEntries.mapNotNull { incoming ->
                val path = incoming.file
                if (!isCurrentCandidate(snapshot, path)) return@mapNotNull null
                // A deletion can race the disk read above. Publish under the same lock as revocation.
                if (incoming.isNewFile && creationRevoked(path, snapshot.turnNumber)) return@mapNotNull null
                val pending = pendingDiffs[path]
                if (pending == null && incoming.diff.deleted && checkoutRevision == null) {
                    val removed = snapshot.sessionId?.let { latestExecution[it]?.removedAdditions?.get(path) }
                    if (removed?.continuesWith(incoming) == true) return@mapNotNull null
                }
                val entry = if (pending != null && checkoutRevision == null && pending.continuesWith(incoming)) {
                    if (pending.isNewFile && incoming.diff.deleted ||
                        !pending.isNewFile && !incoming.diff.deleted && pending.resolvedBefore == incoming.resolvedAfter) {
                        pendingDiffs.remove(path)
                        return@mapNotNull null
                    }
                    val status = when {
                        pending.isNewFile -> "added"
                        incoming.diff.deleted -> "deleted"
                        else -> "modified"
                    }
                    incoming.copy(
                        diff = FileDiff(path, "", 0, 0, status),
                        resolvedBefore = pending.resolvedBefore,
                        isCreatedExplicitly = pending.isNewFile,
                        refreshed = pending.refreshed
                    )
                } else incoming
                val duplicate = pending != null &&
                    pending.sessionId == entry.sessionId && pending.gitRevision == entry.gitRevision &&
                    pending.resolvedBefore == entry.resolvedBefore &&
                    pending.resolvedAfter == entry.resolvedAfter &&
                    pending.diff.newFile == entry.diff.newFile &&
                    pending.diff.deleted == entry.diff.deleted &&
                    pending.isNewFile == entry.isNewFile
                if (!duplicate) {
                    pendingDiffs[entry.file] = entry
                    snapshot.sessionId?.let { latestExecution[it]?.published?.put(entry.file, entry) }
                }
                entry.takeUnless { duplicate }
            }
        }
    }

    private fun DiffEntry.continuesWith(next: DiffEntry): Boolean {
        if (sessionId == null || sessionId != next.sessionId || scopeVersion != next.scopeVersion ||
            gitRevision != next.gitRevision || !canApply || !next.canApply) return false
        // Never roll back intervening edits. Absence is not equivalent to an empty file.
        return if (diff.deleted) next.isNewFile else !next.isNewFile && resolvedAfter == next.resolvedBefore
    }

    /**
     * Process incoming diffs using a turn snapshot.
     *
     * Kept as a thin test/back-compat seam over [getProcessedDiffs]; production code calls
     * [getProcessedDiffs] directly.
     */
    @VisibleForTesting
    fun processDiffs(serverDiffs: List<FileDiff>, snapshot: TurnSnapshot): List<DiffEntry> {
        return getProcessedDiffs(serverDiffs, snapshot)
    }

    /** Null means no evidence. Unknown means evidence exists but cannot safely be used. */
    private fun originalState(path: String, snapshot: TurnSnapshot): FileState? {
        fun checked(text: String) = if (FileSnapshotStore.validText(text)) FileState.Text(text) else FileState.Unknown
        snapshot.capturedBeforeContent[path]?.let { return checked(it) }
        val absolute = absolutePathOf(path)
        if (snapshot.baselineLabel != null && absolute != null) {
            try {
                snapshot.baselineLabel.getByteContent(absolute)?.let { content ->
                    if (content.isDirectory) return FileState.Unknown
                    // IDEA 242 also returns ByteContent(false, null) for a path missing at
                    // label time. This is no text evidence; still consult the frozen cache.
                    val bytes = content.bytes ?: return@let
                    val text = FileSnapshotStore.decode(bytes) ?: return FileState.Unknown
                    return checked(text)
                }
            } catch (e: Exception) {
                logger.debug("[Turn #${snapshot.turnNumber}] LocalHistory lookup failed for $path", e)
                return snapshot.knownFileStates[path]?.let(::checked) ?: FileState.Unknown
            }
        }
        return snapshot.knownFileStates[path]?.let(::checked)
    }

    fun getKnownFilePaths(): Set<String> {
        return lastKnownFileStates.snapshot().keys.filter { isOwnedChange(it) }.toSet()
    }

    fun updateKnownState(
        files: List<String>,
        expectedVersion: Int? = null,
        expectedTurnVersion: Int? = null,
        snapshot: TurnSnapshot? = null
    ) {
        val version = expectedVersion ?: snapshot?.scopeVersion ?: scopeVersion.get()
        val generation = expectedTurnVersion ?: snapshot?.turnVersion ?: turnVersion.get()
        if (!isCurrentScope(version) || generation != turnVersion.get()) return
        files.forEach { rawPath ->
            if (!isOwnedChange(rawPath)) {
                if (logger.isDebugEnabled) logger.debug("[Scope] Ignoring known state outside the project: $rawPath")
                return@forEach
            }
            val absolute = absolutePathOf(rawPath) ?: return@forEach
            val path = PathUtil.relativizeToProject(currentBasePath(), absolute)
            val read = CacheRead(path)
            synchronized(scopeLock) { activeCacheReads.add(read) }
            val state = try {
                readSnapshot(absolute)
            } catch (failure: Throwable) {
                synchronized(scopeLock) { activeCacheReads.remove(read) }
                throw failure
            }
            synchronized(scopeLock) {
                if (!activeCacheReads.remove(read)) return@forEach
                if (!isCurrentScope(version) || generation != turnVersion.get()) return
                if (snapshot != null && (!isCurrentTurn(snapshot) || snapshot.turnNumber <= expiredThrough ||
                        (fileClaims[path] ?: 0) > snapshot.turnNumber)) return@forEach
                lastKnownFileStates.update(path, state)
            }
        }
    }

    @VisibleForTesting
    fun resolveBeforeContent(relativePath: String, diff: FileDiff, snapshot: TurnSnapshot): String? {
        val original = originalState(relativePath, snapshot)
        if (original == null && diff.newFile && !creationRevoked(relativePath, snapshot.turnNumber) &&
            relativePath in snapshot.aiCreatedFiles &&
            relativePath in snapshot.serverEditedFiles && relativePath !in snapshot.existedBefore) return ""
        return (original as? FileState.Text)?.content
    }

    // ==================== Accept/Reject Operations ====================

    private val decisions = Collections.newSetFromMap(IdentityHashMap<DiffEntry, Boolean>())

    internal fun canDecide(entry: DiffEntry) = synchronized(scopeLock) {
        isPending(entry) && entry.canApply && entry !in decisions
    }

    // Reserve synchronously, including time spent queued. No lock spans Git, disk or EDT work.
    private fun <T> decide(
        entry: DiffEntry, failed: T, work: (String?, Int) -> T, complete: (T, Int) -> Unit
    ) {
        val app = ApplicationManager.getApplication()
        val (base, version) = synchronized(scopeLock) {
            if (!canDecide(entry)) {
                app.invokeLater { complete(failed, reviewScope) }
                return
            }
            val context = currentBasePath() to reviewScope
            decisions.add(entry)
            context
        }
        fun release() = synchronized(scopeLock) { decisions.remove(entry) }
        try {
            AppExecutorUtil.getAppExecutorService().execute {
                val result = try {
                    work(base, version)
                } catch (_: Exception) {
                    failed
                } finally {
                    release()
                }
                app.invokeLater { complete(result, version) }
            }
        } catch (_: RejectedExecutionException) {
            release()
            app.invokeLater { complete(failed, version) }
        }
    }

    /**
     * Accept a diff: stage the file via Git.
     */
    fun acceptDiff(entry: DiffEntry, onComplete: ((Boolean) -> Unit)? = null) {
        // Only the explicit editor action may stage a refreshed snapshot, never a bulk caller.
        if (entry.refreshed) {
            ApplicationManager.getApplication().invokeLater {
                reviewStats = reviewStats.accept(StageResult.UNSAFE)
                onComplete?.invoke(false)
            }
            return
        }
        acceptWithResult(entry) { onComplete?.invoke(it == StageResult.SUCCESS) }
    }

    internal fun acceptWithResult(entry: DiffEntry, complete: (StageResult) -> Unit) {
        fun finish(result: StageResult) {
            reviewStats = reviewStats.accept(result)
            complete(result)
        }
        val app = ApplicationManager.getApplication()
        if (!entry.canApply) {
            app.invokeLater { finish(if (isPending(entry)) StageResult.UNSAFE else StageResult.EXPIRED) }
            return
        }
        decide(entry, StageResult.UNKNOWN, { basePath, version ->
            fun current() = !project.isDisposed && isCurrentScope(version) && isPending(entry)
            val result = if (current()) stageChecked(entry, basePath, ::current) else StageResult.EXPIRED
            synchronized(scopeLock) {
                if (!current()) StageResult.EXPIRED else {
                    if (result == StageResult.SUCCESS) pendingDiffs.remove(entry.file, entry)
                    result
                }
            }
        }) { outcome, version ->
            val valid = !project.isDisposed && isCurrentScope(version) &&
                (outcome == StageResult.SUCCESS || isPending(entry))
            finish(if (valid) outcome else StageResult.EXPIRED)
        }
    }

    internal open fun readStageSnapshot(target: File): FileState = FileSnapshotStore.read(target)

    internal fun resolveReviewFile(entry: DiffEntry, complete: (VirtualFile?) -> Unit) {
        val (base, version) = synchronized(scopeLock) { currentBasePath() to reviewScope }
        fun current() = !project.isDisposed && isCurrentScope(version) && isPending(entry)
        AppExecutorUtil.getAppExecutorService().submit {
            val absolute = PathUtil.resolveLiteralPath(base, entry.file)
            val file = try {
                if (absolute != null && current()) findReviewFile(absolute) else null
            } catch (_: Exception) {
                null
            }
            ApplicationManager.getApplication().invokeLater {
                complete(file?.takeIf { current() && it.isValid && !it.isDirectory && it.path == absolute })
            }
        }
    }

    private fun findReviewFile(absolute: String): VirtualFile? {
        if (!changeScope.isOwned(absolute)) return null
        val target = PathUtil.checkedPath(workspaceRoots(), absolute) ?: return null
        if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) return null
        val fs = LocalFileSystem.getInstance()
        val file = fs.findFileByPath(absolute) ?: fs.refreshAndFindFileByPath(absolute)
        return file?.takeIf {
            PathUtil.checkedPath(workspaceRoots(), absolute) == target && Files.isRegularFile(target, NOFOLLOW_LINKS)
        }
    }

    internal fun refreshDiff(entry: DiffEntry, complete: (RefreshResult) -> Unit) =
        refreshDiff(entry, { true }, complete)

    internal fun refreshDiff(entry: DiffEntry, active: () -> Boolean, complete: (RefreshResult) -> Unit) {
        val (base, version) = synchronized(scopeLock) { currentBasePath() to reviewScope }
        fun current() = !project.isDisposed && isCurrentScope(version) && isPending(entry) &&
            synchronized(scopeLock) { entry !in decisions }
        if (!current()) {
            ApplicationManager.getApplication().invokeLater { complete(RefreshResult.Refused(StageResult.EXPIRED)) }
            return
        }
        AppExecutorUtil.getAppExecutorService().submit {
            val snapshot = try {
                if (current() && entry.canApply && FileSnapshotStore.validText(entry.beforeContent)) {
                    val absolute = PathUtil.resolveLiteralPath(base, entry.file)
                    val target = absolute?.let { PathUtil.checkedPath(workspaceRoots(), it) }
                    if (target != null && changeScope.isOwned(absolute)) readChecked(absolute, target) else null
                } else null
            } catch (_: Exception) {
                null
            }
            val result = when {
                snapshot == null -> RefreshResult.Refused(StageResult.UNSAFE)
                snapshot.status != StageResult.SUCCESS -> RefreshResult.Refused(snapshot.status)
                else -> refreshedReview(entry, snapshot.state)
            }
            ApplicationManager.getApplication().invokeLater {
                val expired = RefreshResult.Refused(StageResult.EXPIRED)
                if (!current() || !active()) return@invokeLater complete(expired)
                if (result is RefreshResult.Refused || snapshot == null) return@invokeLater complete(result)
                val status = documentStatus(snapshot.paths, snapshot.documents)
                if (status != StageResult.SUCCESS) return@invokeLater complete(RefreshResult.Refused(status))
                val published = synchronized(scopeLock) {
                    if (!current()) return@synchronized expired
                    if (result is RefreshResult.Replaced) pendingDiffs[entry.file] = result.entry
                    else pendingDiffs.remove(entry.file)
                    result
                }
                complete(published)
            }
        }
    }

    private fun refreshedReview(entry: DiffEntry, state: FileState): RefreshResult {
        val baseline = if (entry.isNewFile) FileState.Absent else FileState.Text(entry.beforeContent)
        if (state == baseline) return RefreshResult.NoChange
        // A missing modification or a recreated deletion is not evidence of an agent deletion or edit.
        if (state !is FileState.Text || entry.diff.deleted) return RefreshResult.Refused(StageResult.UNSAFE)
        return RefreshResult.Replaced(entry.copy(
            diff = FileDiff(entry.file, "", 0, 0, if (entry.isNewFile) "added" else "modified"),
            resolvedAfter = state.content,
            refreshed = true
        ))
    }

    private data class StageDocument(
        val file: VirtualFile?,
        val fileStamp: Long?,
        val document: Document?,
        val documentStamp: Long?,
        val unsaved: Boolean
    )

    private fun stageDocuments(paths: List<String>): List<StageDocument> = runReadAction {
        val fs = LocalFileSystem.getInstance()
        val documents = FileDocumentManager.getInstance()
        paths.map { path ->
            val file = fs.findFileByPathIfCached(path)
            val document = file?.let(documents::getCachedDocument)
            StageDocument(
                file, file?.modificationStamp, document, document?.modificationStamp,
                document != null && documents.isDocumentUnsaved(document)
            )
        }
    }

    private data class CheckedSnapshot(
        val status: StageResult,
        val state: FileState = FileState.Unknown,
        val paths: List<String> = emptyList(),
        val documents: List<StageDocument> = emptyList()
    )

    private fun documentStatus(paths: List<String>, before: List<StageDocument>): StageResult {
        val after = stageDocuments(paths)
        return when {
            after.any { it.unsaved } -> StageResult.UNSAVED
            before != after -> StageResult.CHANGED
            else -> StageResult.SUCCESS
        }
    }

    private fun readChecked(absolute: String, target: Path): CheckedSnapshot {
        val file = target.toFile()
        val paths = listOf(absolute, file.invariantSeparatorsPath).distinct()
        // A save during the unlocked disk read can leave a clean document and stale bytes.
        val before = stageDocuments(paths)
        if (before.any { it.unsaved }) return CheckedSnapshot(StageResult.UNSAVED)
        val attributes = fileAttributes(target)
        val actual = readStageSnapshot(file)
        if (actual == FileState.Unknown || PathUtil.checkedPath(workspaceRoots(), absolute) != target) {
            return CheckedSnapshot(StageResult.UNSAFE)
        }
        val latest = fileAttributes(target)
        val stable = when (actual) {
            FileState.Absent -> attributes == null && latest == null
            is FileState.Text -> attributes != null && latest != null && sameFile(attributes, latest)
            FileState.Unknown -> false
        }
        val status = documentStatus(paths, before)
        if (!stable && status == StageResult.SUCCESS) return CheckedSnapshot(StageResult.CHANGED)
        return CheckedSnapshot(status, actual, paths, before)
    }

    private fun fileAttributes(target: Path): BasicFileAttributes? = try {
        Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun sameFile(before: BasicFileAttributes, now: BasicFileAttributes) =
        before.isRegularFile && now.isRegularFile && before.fileKey() == now.fileKey() &&
            before.size() == now.size() && before.lastModifiedTime() == now.lastModifiedTime()

    private fun stageChecked(entry: DiffEntry, base: String?, current: () -> Boolean): StageResult {
        val absolute = PathUtil.resolveLiteralPath(base, entry.file) ?: return StageResult.UNSAFE
        val target = PathUtil.checkedPath(workspaceRoots(), absolute) ?: return StageResult.UNSAFE
        val file = target.toFile()
        val root = generateSequence(file.parentFile) { it.parentFile }.firstOrNull { File(it, ".git").exists() }
            ?: return StageResult.NO_REPOSITORY
        val expected = if (entry.diff.deleted) FileState.Absent else FileState.Text(entry.resolvedAfter)
        val staging = GitStageService {
            if (!current()) return@GitStageService StageResult.EXPIRED
            if (PathUtil.checkedPath(workspaceRoots(), absolute) != target) return@GitStageService StageResult.UNSAFE
            val snapshot = readChecked(absolute, target)
            when {
                !current() -> StageResult.EXPIRED
                snapshot.status != StageResult.SUCCESS -> snapshot.status
                snapshot.state != expected -> StageResult.CHANGED
                else -> StageResult.SUCCESS
            }
        }
        return staging.stage(root, file.relativeTo(root).invariantSeparatorsPath)
    }

    /**
     * Reject a diff: restore file to its original state.
     */
    fun rejectDiff(entry: DiffEntry, onComplete: ((Boolean) -> Unit)? = null) {
        fun finish(success: Boolean) {
            reviewStats = reviewStats.reject(success)
            onComplete?.invoke(success)
        }
        val app = ApplicationManager.getApplication()
        if (entry.refreshed || !isPending(entry)) {
            app.invokeLater { finish(false) }
            return
        }
        decide(entry, false, { base, version ->
            try {
                val absolute = PathUtil.resolveLiteralPath(base, entry.file)
                val target = absolute?.let { PathUtil.checkedPath(workspaceRoots(), it) }
                target != null && rejectChecked(entry, version, absolute, target)
            } catch (e: Exception) {
                logger.warn("[SessionManager] Reject failed: ${entry.file}", e)
                false
            }
        }) { success, version ->
            val current = success && isCurrentScope(version) && !project.isDisposed
            if (current) createSystemLabel("OpenCode Rejected: ${entry.file}")
            finish(current)
        }
    }

    private fun rejectChecked(entry: DiffEntry, version: Int, absolute: String, target: Path): Boolean {
        val path = entry.file
        if (entry.refreshed || !entry.canApply || !FileSnapshotStore.validText(entry.beforeContent)) return false
        val fs = LocalFileSystem.getInstance()
        val vf = fs.refreshAndFindFileByPath(absolute)
        fun stillCurrent() = !project.isDisposed && isCurrentScope(version) && isPending(entry)

        fun finish() = synchronized(scopeLock) {
            if (!stillCurrent()) return@synchronized
            pendingDiffs.remove(path, entry)
            val original = if (entry.isNewFile) FileState.Absent else FileState.Text(entry.beforeContent)
            lastKnownFileStates.update(PathUtil.relativizeToProject(currentBasePath(), absolute), original)
        }

        if (entry.diff.deleted) {
            if (vf != null || entry.isNewFile || entry.resolvedBefore == null) return false
            val bytes = entry.beforeContent.toByteArray()
            if (PathUtil.checkedPath(workspaceRoots(), absolute) != target || !stillCurrent()) return false
            Files.write(target, bytes, CREATE_NEW)
            finish()
            fs.refreshAndFindFileByPath(absolute)
            return true
        }

        if (vf == null || (!entry.isNewFile && entry.resolvedBefore == null)) return false
        val stamp = runReadAction { vf.modificationStamp }
        val before = Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (before.size() > MAX_SNAPSHOT_BYTES || entry.resolvedAfter.length > MAX_SNAPSHOT_BYTES) return false
        val expectedBytes = entry.resolvedAfter.toByteArray()
        if (before.size() != expectedBytes.size.toLong() || !matchesDiskBytes(target, expectedBytes)) return false
        val expectedDocument = StringUtil.convertLineSeparators(entry.resolvedAfter)
        val documents = FileDocumentManager.getInstance()
        // Pin even an unopened document so opening an editor during the disk operation uses the same guard.
        val document = runReadAction {
            vf.computeWithPreloadedContentHint(expectedBytes) { documents.getDocument(vf) }
        } ?: return false
        val app = ApplicationManager.getApplication()
        val documentStamp = document.modificationStamp
        fun unchanged() = stillCurrent() && vf.isValid && vf.path == absolute && vf.modificationStamp == stamp &&
            documents.getCachedDocument(vf) === document && document.modificationStamp == documentStamp &&
            !documents.isDocumentUnsaved(document)

        var guarded = false
        try {
            app.invokeAndWait {
                runWriteAction {
                    if (unchanged() && document.isWritable && document.text == expectedDocument) {
                        guarded = true
                        document.setReadOnly(true)
                    }
                }
            }
            if (!guarded) return false

            fun sameTarget(): Boolean {
                if (PathUtil.checkedPath(workspaceRoots(), absolute) != target) return false
                val now = Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                return sameFile(before, now)
            }

            fun canMutate(verifyReplacement: (() -> Boolean)? = null): Boolean {
                // Neither a read action nor scopeLock may span the potentially slow disk comparison.
                if (!sameTarget() || !matchesDiskBytes(target, expectedBytes) || !sameTarget()) return false
                if (verifyReplacement != null && (!verifyReplacement() || !sameTarget())) return false
                return runReadAction { unchanged() && !document.isWritable }
            }

            if (entry.isNewFile) {
                if (!canMutate()) return false
                Files.delete(target)
            } else {
                if (!sameTarget() || !stillCurrent()) return false
                if (!restoreFile(target, entry.beforeContent.toByteArray(), ::canMutate, ::stillCurrent)) return false
            }
            finish()
            // Only the worker waits for refresh. Keep the document protected until VFS has applied the change.
            vf.refresh(false, false)
            return true
        } finally {
            if (guarded) app.invokeAndWait {
                runWriteAction {
                    if (!document.isWritable && (!vf.isValid || vf.isWritable)) document.setReadOnly(false)
                }
            }
        }
    }

    private fun restoreFile(
        target: Path,
        bytes: ByteArray,
        canMutate: (() -> Boolean) -> Boolean,
        stillCurrent: () -> Boolean
    ): Boolean {
        val temporary = Files.createTempFile(target.parent, ".opencode-", ".tmp")
        val key = Files.readAttributes(temporary, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
        fun ownsTemporary(): Boolean {
            if (PathUtil.checkedPath(listOf(target.parent.toString()), temporary.toString()) != temporary) return false
            val attributes = Files.readAttributes(temporary, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            return attributes.isRegularFile && attributes.fileKey() == key
        }
        var moved = false
        try {
            if (!ownsTemporary() || !stillCurrent()) return false
            Files.write(temporary, bytes, WRITE, NOFOLLOW_LINKS)
            Files.getFileAttributeView(target, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)?.let {
                val permissions = it.readAttributes().permissions()
                Files.getFileAttributeView(temporary, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
                    .setPermissions(permissions)
            }
            fun verifiedTemporary() = ownsTemporary() && matchesDiskBytes(temporary, bytes)
            if (!canMutate(::verifiedTemporary) || !ownsTemporary() || !stillCurrent()) return false
            Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
            moved = true
            return true
        } finally {
            if (!moved && ownsTemporary()) Files.deleteIfExists(temporary)
        }
    }

    internal open fun matchesDiskBytes(target: Path, expected: ByteArray): Boolean {
        if (expected.size > MAX_SNAPSHOT_BYTES) return false
        Files.newInputStream(target, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var offset = 0
            while (offset < expected.size) {
                val count = minOf(buffer.size, expected.size - offset)
                if (input.readNBytes(buffer, 0, count) != count ||
                    !java.util.Arrays.equals(buffer, 0, count, expected, offset, offset + count)) return false
                offset += count
            }
            return input.read() == -1
        }
    }

    // ==================== Queries ====================

    fun getDiffForFile(path: String): DiffEntry? {
        val relativePath = reviewKey(path) ?: return null
        return pendingDiffs[relativePath]
    }

    internal fun hasPendingDiffs() = pendingDiffs.isNotEmpty()

    internal val reviewScope: Int get() = scopeVersion.get()

    internal fun isPending(entry: DiffEntry) =
        isCurrentScope(entry.scopeVersion) && pendingDiffs[entry.file] === entry

    /**
     * Every diff the user has not accepted or rejected yet, in a stable (path) order.
     *
     * The order matters: the diff viewer pages through this list by index, and a raw
     * `ConcurrentHashMap` iteration order made "next" jump to an arbitrary entry.
     */
    fun getAllDiffEntries(): List<DiffEntry> =
        pendingDiffs.values.filter { isOwnedChange(it.file) }.sortedBy { it.file }

    // ==================== Lifecycle ====================

    /** Drop incomplete work and in-flight pipelines, preserving already displayed review snapshots. */
    fun abandonActiveTurns() = synchronized(scopeLock) {
        turnVersion.incrementAndGet()
        latestExecution.clear()
        fileClaims.clear()
        expiredThrough = 0
        turns.clear()
        gapChangedFiles.clear()
        lastRecordedPath = null
        deletedThroughTurn.clear()
        evictedThroughTurn = 0
        lastKnownFileStates.clear()
    }

    fun clear() = synchronized(scopeLock) {
        scopeVersion.incrementAndGet()
        abandonActiveTurns()
        pendingDiffs.clear()
        changeScope.clear()
        turnCounter.set(0)
    }

    override fun dispose() {
        clear()
    }
}

/**
 * Immutable snapshot of a turn's state, captured at turn end.
 * Used to ensure diff processing uses the correct turn's data even if a new turn starts.
 */
data class TurnSnapshot(
    val turnNumber: Int,
    val vfsChangedFiles: Set<String>,
    val serverEditedFiles: Set<String>,
    val aiCreatedFiles: Set<String>,
    val userEditedFiles: Set<String>,
    val baselineLabel: Label?,
    val knownFileStates: Map<String, String> = emptyMap(),
    val capturedBeforeContent: Map<String, String> = emptyMap(),
    val scopeVersion: Int? = null,
    val turnVersion: Int? = null,
    val gitCheckout: GitCheckoutBaseline? = null,
    val existedBefore: Set<String> = emptySet(),
    val sessionId: String? = null,
    val userMessageId: String? = null
)
