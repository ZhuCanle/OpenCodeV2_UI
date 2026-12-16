package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.api.models.FileDiff
import com.zhucanle.opencodev2.ide.util.PathUtil

import com.intellij.history.Label
import com.intellij.history.LocalHistory
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileEvent
import com.intellij.openapi.vfs.VirtualFileListener
import com.intellij.openapi.vfs.VirtualFileMoveEvent
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.annotations.VisibleForTesting

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the diff state for a single AI "turn" (busy -> idle cycle).
 *
 * Design principles:
 * 1. Each turn is isolated by turnNumber
 * 2. State is snapshotted at turn end to avoid race conditions
 * 3. LocalHistory for reliable before-state restoration
 */
open class SessionManager(private val project: Project) : Disposable {

    companion object {
        private const val MAX_SNAPSHOT_BYTES = 1024 * 1024
    }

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
        val userEditedFiles = ConcurrentHashMap.newKeySet<String>()
        val capturedBeforeContent = ConcurrentHashMap<String, String>()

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

    /**
     * VFS signals observed after a turn ended (typically the refresh the diff pipeline performs).
     * They only serve as affinity hints for late diffs and are cleared at the next turn start.
     */
    private val lateVfsChangedFiles = ConcurrentHashMap.newKeySet<String>()
    private val lateAiCreatedFiles = ConcurrentHashMap.newKeySet<String>()

    /** 
     * Cache of last known file content after a Reject operation.
     * Used as a reliable fallback for 'Before' content if LocalHistory fails/is empty 
     * and Server state is stale (e.g. Server thinks file is deleted).
     */
    private val lastKnownFileStates = ConcurrentHashMap<String, String>()

    // ==================== Pending Diffs ====================
    
    /** Pending diffs awaiting user action, keyed by relative file path */
    private val pendingDiffs = ConcurrentHashMap<String, DiffEntry>()

    // ==================== Change Scope ====================

    private val scopeLock = Any()
    private val scopeVersion = AtomicInteger(0)
    private val turnVersion = AtomicInteger(0)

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

    fun isCurrentScope(version: Int?): Boolean = version == null || version == scopeVersion.get()

    fun isCurrentTurn(snapshot: TurnSnapshot): Boolean = isCurrentScope(snapshot.scopeVersion) &&
        (snapshot.turnVersion == null || snapshot.turnVersion == turnVersion.get())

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
        val normalized = PathUtil.toSystemIndependentPath(filePath)
        if (File(normalized).isAbsolute) return normalized
        return PathUtil.resolveToSystemIndependentPath(currentBasePath(), normalized)
    }

    /** True when [filePath] (relative or absolute) belongs to this window's project. */
    internal fun isOwnedChange(filePath: String): Boolean =
        absolutePathOf(filePath)?.let { changeScope.isOwned(it) } ?: false

    /**
     * Gate for every VFS callback: drops events from other projects, git metadata and working-tree
     * files rewritten by a git operation (merge, pull, rebase, stash).
     */
    private fun acceptsChange(file: VirtualFile?): Boolean {
        if (file == null || !file.isValid) return false
        return when (val verdict = changeScope.classify(file.path)) {
            ChangeScope.Verdict.TRACK -> true
            ChangeScope.Verdict.IGNORE_GIT_OPERATION -> {
                val relativePath = PathUtil.relativizeToProject(currentBasePath(), file.path)
                // A pending diff captured before the operation no longer matches the file on disk.
                pendingDiffs.remove(relativePath)
                logger.info("[Git] Ignoring change caused by a git operation: $relativePath")
                false
            }
            ChangeScope.Verdict.IGNORE_OUTSIDE -> {
                logger.debug("[Scope] Ignoring change outside the project: ${file.path}")
                false
            }
            ChangeScope.Verdict.IGNORE_METADATA -> false
        }
    }

    /**
     * Binary files cannot be rendered as text diffs: reading a PNG as text yields garbage, which is
     * how an image once ended up in the diff viewer. A NUL byte in the head of the file is the
     * usual binary marker (`git` uses the same rule).
     */
    private fun isBinaryFile(absolutePath: String): Boolean {
        val file = File(absolutePath)
        if (!file.isFile) return false
        return try {
            file.inputStream().use { input ->
                val buffer = ByteArray(1024)
                val read = input.read(buffer)
                read > 0 && buffer.copyOf(read).any { it == 0.toByte() }
            }
        } catch (e: Exception) {
            logger.debug("[Scope] Binary check failed for $absolutePath: ${e.message}")
            false
        }
    }

    private fun isSnapshotExcluded(file: File): Boolean {
        val relativePath = PathUtil.relativizeToProject(currentBasePath(), file.path)
        val segments = PathUtil.toSystemIndependentPath(relativePath).split('/')
        return segments.dropLast(1).any { it == "target" || it == "build" || it == ".gradle" } ||
            file.length() > MAX_SNAPSHOT_BYTES
    }

    /** Bound the actual read too: a log may grow after the size check. */
    private fun readSnapshotText(file: File): String? {
        if (!file.isFile || isSnapshotExcluded(file)) return null
        val bytes = file.inputStream().use { it.readNBytes(MAX_SNAPSHOT_BYTES + 1) }
        if (bytes.size > MAX_SNAPSHOT_BYTES || bytes.any { it == 0.toByte() }) return null
        return bytes.toString(Charsets.UTF_8)
    }

    // ==================== Document Listener ====================
    
    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (turns.isEmpty()) return
            val cmd = CommandProcessor.getInstance().currentCommandName
            if (!cmd.isNullOrEmpty()) {
                FileDocumentManager.getInstance().getFile(event.document)?.let { file ->
                    if (!acceptsChange(file)) return@let
                    val relativePath = PathUtil.relativizeToProject(currentBasePath(), file.path)
                    // A document change cannot be attributed to one session, so every active turn
                    // records it; each turn then filters its own diffs against that signal.
                    turns.values.forEach { it.userEditedFiles.add(relativePath) }
                    logger.info("[Turn ${turnNumbers()}] User edit detected: $relativePath")
                }
            }
        }
    }

    private val vfsListener = object : VirtualFileListener {
        override fun fileCreated(event: VirtualFileEvent) {
            if (!acceptsChange(event.file)) return
            onVfsChange(event.file)
            // Record creation event - will be cross-checked with serverEditedFiles later
            // to determine if it's truly AI-created or user-created
            val relPath = PathUtil.relativizeToProject(currentBasePath(), event.file.path)
            if (turns.isEmpty()) {
                lateAiCreatedFiles.add(relPath)
            } else {
                turns.values.forEach { it.aiCreatedFiles.add(relPath) }
            }
            logger.info("[Turn ${turnNumbers()}] VFS fileCreated: $relPath")
        }
        
        override fun beforeFileDeletion(event: VirtualFileEvent) {
            captureContentBeforeChange(event.file)
        }
        
        override fun beforeContentsChange(event: VirtualFileEvent) {
            captureContentBeforeChange(event.file)
        }
        
        override fun fileDeleted(event: VirtualFileEvent) {
            if (acceptsChange(event.file)) onVfsChange(event.file)
        }

        override fun contentsChanged(event: VirtualFileEvent) {
            if (acceptsChange(event.file)) onVfsChange(event.file)
        }

        override fun fileMoved(event: VirtualFileMoveEvent) {
            if (acceptsChange(event.file)) onVfsChange(event.file)
        }
        // fileCopied is rare for AI and caused compilation issues
    }

    /** Log-friendly numbers of the active turns (`-` when idle). */
    private fun turnNumbers(): String =
        turns.values.map { it.number }.sorted().joinToString(",").ifEmpty { "-" }

    internal fun captureContentBeforeChange(file: VirtualFile?) {
        if (file == null || !file.isValid || file.isDirectory) return
        if (!acceptsChange(file)) return
        if (file.length > MAX_SNAPSHOT_BYTES || isSnapshotExcluded(File(file.path))) return
        if (file.fileType.isBinary) {
            logger.info("[Turn ${turnNumbers()}] Skipping binary file: ${file.path}")
            return
        }

        val relativePath = PathUtil.relativizeToProject(currentBasePath(), file.path)

        // Capture only for the turns that still need this file: we want the ORIGINAL state before
        // the first modification in the turn. Captures outside a turn are discarded, exactly like
        // the old "clear at turn start" behaviour.
        val pendingTurns = turns.values.filter { !it.capturedBeforeContent.containsKey(relativePath) }
        if (pendingTurns.isEmpty()) return

        fun record(content: String) {
            pendingTurns.forEach { it.capturedBeforeContent.putIfAbsent(relativePath, content) }
        }

        try {
            // Try VFS first
            val content = VfsUtil.loadText(file)
            record(content)
            logger.info("[Turn ${turnNumbers()}] Captured before content for: $relativePath (${content.length} chars)")
        } catch (e: Exception) {
            logger.warn("[Turn ${turnNumbers()}] VfsUtil load failed for $relativePath: ${e.message}. Trying java.io.File...")
            // Fallback to java.io.File
            try {
                val ioFile = File(file.path)
                if (ioFile.exists()) {
                    readSnapshotText(ioFile)?.let { record(it) }
                    logger.info("[Turn ${turnNumbers()}] Captured via java.io.File for: $relativePath")
                } else {
                    logger.warn("[Turn ${turnNumbers()}] File not found on disk: $relativePath. Trying LocalHistory...")
                    // Fallback to LocalHistory (Last known state provided by IDE)
                    // This handles external deletions where VFS event comes after physical deletion.
                    val bytes = LocalHistory.getInstance().getByteContent(file) { true }
                    if (bytes != null && bytes.isNotEmpty() && bytes.size <= MAX_SNAPSHOT_BYTES) {
                        record(String(bytes, Charsets.UTF_8))
                        logger.info("[Turn ${turnNumbers()}] Captured via LocalHistory (Latest) for: $relativePath")
                    } else {
                        logger.warn("[Turn ${turnNumbers()}] LocalHistory lookup returned null or empty for $relativePath")
                    }
                }
            } catch (ioe: Exception) {
                logger.error("[Turn ${turnNumbers()}] Failed to capture content for $relativePath", ioe)
            }
        }
    }

    private fun onVfsChange(file: VirtualFile?) {
        if (file == null) return
        val relativePath = PathUtil.relativizeToProject(currentBasePath(), file.path)
        if (turns.isEmpty()) {
            // Gap: remember it so the next turn's baseline includes the change.
            if (gapChangedFiles.add(relativePath)) {
                lateVfsChangedFiles.add(relativePath)
                logger.info("[Turn -] Detected VFS change outside a turn: $relativePath")
            }
            return
        }
        turns.values.forEach { turn ->
            if (turn.vfsChangedFiles.add(relativePath)) {
                logger.info("[Turn #${turn.number}] Detected VFS change: $relativePath")
            }
        }
    }

    // ==================== Turn Lifecycle ====================

    /**
     * Called when a session becomes busy. Starts a turn for [sessionId].
     *
     * @return true when a new turn was started; false when that session already has one running
     */
    open fun onTurnStart(sessionId: String): Boolean {
        val version = scopeVersion.get()
        val generation = turnVersion.get()
        if (turns.containsKey(sessionId)) {
            logger.info("[Session $sessionId] onTurnStart: already busy, ignored")
            return false
        }

        // Gap state synchronization: files changed while no turn was active become the baseline of
        // the new turn (startOfTurnKnownState then includes user edits made during the gap).
        if (gapChangedFiles.isNotEmpty()) {
            val gap = gapChangedFiles.toList()
            logger.info("Syncing ${gap.size} gap-changed files to known state")
            updateKnownState(gap, version, generation)
            gapChangedFiles.removeAll(gap.toSet())
        }
        lateVfsChangedFiles.clear()
        lateAiCreatedFiles.clear()

        val number = turnCounter.incrementAndGet()
        val checkout = GitCheckoutBaseline.capture(currentBasePath())
        val state = TurnState(number, createSystemLabel("OpenCode Turn #$number Start"), version, generation, checkout)
        state.knownAtStart = HashMap(lastKnownFileStates)
        synchronized(scopeLock) {
            if (version != scopeVersion.get() || generation != turnVersion.get()) return false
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
    open fun onTurnEnd(sessionId: String): TurnSnapshot? {
        val state = turns.remove(sessionId)
        if (state == null) {
            logger.warn("[Session $sessionId] onTurnEnd: no active turn, ignored")
            return null
        }

        // Update lastKnownFileStates with the current content of the files this turn touched, so
        // the NEXT turn can use it as its 'Before' state (especially after a deletion, where
        // LocalHistory may have nothing).
        (state.vfsChangedFiles + state.serverEditedFiles + state.aiCreatedFiles).forEach { relativePath ->
            updateKnownState(listOf(relativePath), state.scopeVersion, state.turnVersion)
        }

        val snapshot = TurnSnapshot(
            turnNumber = state.number,
            vfsChangedFiles = state.vfsChangedFiles.toSet(),
            serverEditedFiles = state.serverEditedFiles.toSet(),
            aiCreatedFiles = state.aiCreatedFiles.toSet(),
            userEditedFiles = state.userEditedFiles.toSet(),
            baselineLabel = state.label,
            knownFileStates = state.knownAtStart,
            capturedBeforeContent = HashMap(state.capturedBeforeContent),
            scopeVersion = state.scopeVersion,
            turnVersion = state.turnVersion,
            gitCheckout = state.gitCheckout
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
    fun onFileEdited(sessionId: String, filePath: String) {
        if (!isOwnedChange(filePath)) {
            logger.info("[Scope] Ignoring server-reported edit outside the project: $filePath")
            return
        }
        val relativePath = PathUtil.relativizeToProject(currentBasePath(), filePath)
        val state = turns[sessionId]
        if (state == null) {
            logger.debug("[Session $sessionId] Server reported an edit outside a turn: $relativePath")
            return
        }
        state.serverEditedFiles.add(relativePath)
        logger.info("[Turn #${state.number}] Server reported edit: $relativePath")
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
        if (!isCurrentTurn(snapshot)) return emptyList()
        val baseline = snapshot.gitCheckout
        val checkout = baseline?.latestCheckout()
        if (baseline == null || checkout == null) {
            return processDiffs(serverDiffs, snapshot, extraVfsEvents, extraAiCreatedFiles)
        }

        logger.info("[Turn #${snapshot.turnNumber}] Checkout detected; comparing against ${checkout.revision}")
        val claims = snapshot.serverEditedFiles.toMutableSet()
        val captured = snapshot.capturedBeforeContent.toMutableMap()
        val created = snapshot.aiCreatedFiles.toMutableSet()
        val adjusted = serverDiffs.associateBy { it.file }.toMutableMap()
        for (path in snapshot.serverEditedFiles) {
            val absolute = absolutePathOf(path) ?: continue
            if (!PathUtil.isUnder(baseline.root, absolute)) continue
            val target = baseline.readFile(checkout.revision, absolute)
            val original = baseline.readFile(baseline.revision, absolute)
            if (target == null || original == null) {
                claims.remove(path)
                adjusted.remove(path)
                continue
            }
            val file = File(absolute)
            val after = deriveAfter(path)
            val checkoutOnly = file.exists() == target.exists && after == target.content
            if (target == original) {
                // A -> B -> A may delete/recreate a tracked file. Its VFS creation flag and
                // server "added" status are not evidence that the agent created a new file.
                if (target.exists) {
                    created.remove(path)
                    val status = if (file.exists()) "modified" else "deleted"
                    adjusted[path] = FileDiff(path, "", 0, 0, status)
                }
                continue
            }
            if (checkoutOnly) {
                claims.remove(path)
                adjusted.remove(path)
                continue
            }
            val before = getSnapshotBeforeContent(path, snapshot)
            // VFS/Document baselines normalize CRLF even when Git checks out CRLF bytes.
            val normalizedBefore = before?.let { StringUtil.convertLineSeparators(it) }
            val cleanOriginal = normalizedBefore == StringUtil.convertLineSeparators(original.content) ||
                (!original.exists && before == null)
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
                !file.exists() -> "deleted"
                !target.exists -> "added"
                else -> "modified"
            }
            if (status == "added") created.add(path)
            adjusted[path] = FileDiff(path, "", 0, 0, status)
        }
        val rebased = snapshot.copy(
            serverEditedFiles = claims,
            capturedBeforeContent = captured,
            aiCreatedFiles = created
        )
        if (baseline.latestCheckout() != checkout || !isCurrentTurn(snapshot)) return emptyList()
        val entries = processDiffs(adjusted.values.toList(), rebased, extraVfsEvents, extraAiCreatedFiles)
        if (baseline.latestCheckout() != checkout) {
            entries.forEach { pendingDiffs.remove(it.file, it) }
            return emptyList()
        }
        return entries
    }

    private fun processDiffs(
        serverDiffs: List<FileDiff>, 
        snapshot: TurnSnapshot, 
        extraVfsEvents: Set<String> = emptySet(),
        extraAiCreatedFiles: Set<String> = emptySet()
    ): List<DiffEntry> {
        val version = snapshot.scopeVersion ?: scopeVersion.get()
        val generation = snapshot.turnVersion ?: turnVersion.get()
        if (version != scopeVersion.get() || generation != turnVersion.get()) return emptyList()
        logger.info("[Turn #${snapshot.turnNumber}] Processing diffs (Server: ${serverDiffs.size})")
        logger.info("[Turn #${snapshot.turnNumber}] Snapshot state:")
        logger.info("[Turn #${snapshot.turnNumber}]   vfsChangedFiles: ${snapshot.vfsChangedFiles}")
        logger.info("[Turn #${snapshot.turnNumber}]   serverEditedFiles: ${snapshot.serverEditedFiles}")
        logger.info("[Turn #${snapshot.turnNumber}]   aiCreatedFiles: ${snapshot.aiCreatedFiles}")
        logger.info("[Turn #${snapshot.turnNumber}]   userEditedFiles: ${snapshot.userEditedFiles}")
        logger.info("[Turn #${snapshot.turnNumber}]   capturedBeforeContent keys: ${snapshot.capturedBeforeContent.keys}")
        logger.info("[Turn #${snapshot.turnNumber}]   extraVfsEvents: $extraVfsEvents")
        logger.info("[Turn #${snapshot.turnNumber}]   extraAiCreatedFiles: $extraAiCreatedFiles")

        // The v2 wire carries no "after" content, so the working tree is the source of truth.
        // Read each file at most once per pipeline run.
        val afterByFile = HashMap<String, String>()
        fun resolveAfter(file: String): String = afterByFile.getOrPut(file) { deriveAfter(file) }

        // Files a git operation rewrote are not agent edits. The server may still report them (its
        // diff is a plain working-tree comparison), so they are dropped before anything else.
        val gitTouchedKeys = changeScope.gitTouchedPaths()
            .map { PathUtil.relativizeToProject(currentBasePath(), it) }
            .toSet()

        val scopedServerDiffs = serverDiffs.filter { diff ->
            when {
                !isOwnedChange(diff.file) -> {
                    logger.info("[Scope] ${diff.file} -> SKIP: outside this project")
                    false
                }
                diff.file in gitTouchedKeys -> {
                    logger.info("[Git] ${diff.file} -> SKIP: rewritten by a git operation")
                    false
                }
                diff.file !in snapshot.serverEditedFiles -> {
                    logger.info("[Scope] ${diff.file} -> SKIP: no current-turn agent edit claim")
                    false
                }
                else -> true
            }
        }

        // 0. Pre-Filter: Detect and discard "Stale No-Op" Server Diffs
        // If Server returns a diff that results in NO CHANGE (Before == After),
        // but VFS detected a physical change, it means the Server Diff is stale/wrong.
        // We discard it so that the Rescue logic (Step 1) can generate a correct Synthetic Diff from disk.
        val validServerDiffs = scopedServerDiffs.filter { diff ->
            val file = diff.file
            val isVfsTouched = file in snapshot.vfsChangedFiles || 
                              file in snapshot.aiCreatedFiles || 
                              file in snapshot.capturedBeforeContent.keys ||
                              file in extraVfsEvents ||
                              file in extraAiCreatedFiles

            if (!isVfsTouched) return@filter true // Keep purely server-side diffs (no VFS conflict)

            // Resolve before content using the diff as hint
            val before = resolveBeforeContent(file, diff, snapshot)
            val after = resolveAfter(file)

            if (before != null && before == after) {
                logger.warn("[PreFilter] $file -> DISCARD: Server diff implies no change (len=${before.length}), but VFS changed. Triggering Rescue.")
                return@filter false
            }
            true
        }

        // 1. VFS Rescue: Find files changed/deleted locally but missed by Server
        // Only rescue files explicitly attributed to the agent in this turn.
        val rescueCandidates = snapshot.vfsChangedFiles + snapshot.capturedBeforeContent.keys + extraVfsEvents
        val serverFileNames = validServerDiffs.map { it.file }.toSet()

        val vfsMissing = rescueCandidates.filter { vfsFile ->
            // A cached before-image and a missing file also occur after checkout. Neither VFS
            // activity nor deletion alone establishes that the agent edited this file.
            if (vfsFile !in snapshot.serverEditedFiles) {
                logger.info("[Rescue] $vfsFile -> SKIP: No current-turn agent edit claim")
                return@filter false
            }
            // Skip if Server already returned this file
            if (vfsFile in serverFileNames) {
                logger.info("[Rescue] $vfsFile -> SKIP: Already in server diffs")
                return@filter false
            }

            // Files outside the project and files a git operation rewrote are never agent edits.
            if (!isOwnedChange(vfsFile)) {
                logger.info("[Rescue] $vfsFile -> SKIP: Outside this project")
                return@filter false
            }
            if (vfsFile in gitTouchedKeys) {
                logger.info("[Rescue] $vfsFile -> SKIP: Rewritten by a git operation")
                return@filter false
            }

            // Skip IDE internal files
            if (vfsFile.startsWith(".idea/") || vfsFile.contains("idea-sandbox")) {
                logger.info("[Rescue] $vfsFile -> SKIP: IDE internal file")
                return@filter false
            }

            // CRITICAL: Skip if user edited this file - user operations should NOT be rescued as AI diffs
            if (vfsFile in snapshot.userEditedFiles) {
                logger.info("[Rescue] $vfsFile -> SKIP: User edited this file")
                return@filter false
            }

            val absPath = PathUtil.resolveToSystemIndependentPath(currentBasePath(), vfsFile) ?: return@filter false
            val exists = File(absPath).exists()

            // Determine if this is truly an AI operation by checking various signals
            val isServerClaimed = vfsFile in snapshot.serverEditedFiles
            val isVfsCreated = vfsFile in snapshot.aiCreatedFiles || vfsFile in extraAiCreatedFiles
            // Check if we can resolve the before content (from Capture, LocalHistory, or KnownState)
            val hasCapturedBefore = getSnapshotBeforeContent(vfsFile, snapshot) != null

            // Rescue conditions (conservative, requires evidence of AI involvement):
            //
            // For DELETION (!exists), a current-turn server claim is required above.
            // Captured content supplies the before-image; it is not evidence of AI involvement.
            //
            // For CREATION (exists && isVfsCreated):
            //   - MUST have Server claim (session.step.ended files[]) to distinguish from user-created files
            //   - VFS alone cannot tell us if AI or User created the file
            //
            val shouldRescue = when {
                // Case 1: Deletion with captured content - safe to rescue
                !exists && hasCapturedBefore -> {
                    logger.info("[Rescue] $vfsFile -> RESCUE: Deleted + Has captured content (${snapshot.capturedBeforeContent[vfsFile]?.length} chars)")
                    true
                }
                // Case 2: Deletion with Server claim - safe to rescue
                !exists && isServerClaimed -> {
                    logger.info("[Rescue] $vfsFile -> RESCUE: Deleted + Server claimed")
                    true
                }
                // Case 3: Creation with BOTH VFS and Server claim - safe to rescue
                exists && isVfsCreated && isServerClaimed -> {
                    logger.info("[Rescue] $vfsFile -> RESCUE: Created (VFS) + Server claimed")
                    true
                }
                // Case 4: Modification (Exists + Server Claimed + NOT Created)
                // This covers the case where Server edited the file, we saw the VFS change, 
                // but Server API failed to return a diff.
                exists && !isVfsCreated && isServerClaimed -> {
                     logger.info("[Rescue] $vfsFile -> RESCUE: Modified + Server claimed")
                     true
                }
                // Default: Not enough evidence, skip
                else -> {
                    logger.info("[Rescue] $vfsFile -> SKIP: Insufficient AI affinity (exists=$exists, serverClaimed=$isServerClaimed, vfsCreated=$isVfsCreated, hasCaptured=$hasCapturedBefore)")
                    false
                }
            }
            shouldRescue
        }.toSet()

        logger.info("[Turn #${snapshot.turnNumber}] Rescue candidates: $vfsMissing")

        val allDiffs = validServerDiffs + vfsMissing.mapNotNull { createSyntheticDiff(it, snapshot) }
        
        if (allDiffs.isEmpty()) {
            logger.info("[Turn #${snapshot.turnNumber}] No diffs after rescue.")
            return emptyList()
        }

        // 2. Resolve Content & Create Entries
        val entries = allDiffs.map { diff ->
            val resolvedBefore = resolveBeforeContent(diff.file, diff, snapshot)
            DiffEntry(
                file = diff.file,
                diff = diff,
                hasUserEdits = diff.file in snapshot.userEditedFiles,
                isCreatedExplicitly = diff.file in snapshot.aiCreatedFiles,
                resolvedBefore = resolvedBefore,
                resolvedAfter = resolveAfter(diff.file),
                scopeVersion = version
            )
        }

        // 3. Filtering (Safety, Content & Server Consistency)
        val filteredEntries = entries.filter { entry ->
            val file = entry.file
            val before = entry.beforeContent
            val after = entry.resolvedAfter

            // A. User Safety (Highest Priority)
            // If the user edited the file during this turn, we MUST NOT show the AI's diff
            // to avoid overwriting user work or showing confusing conflict states.
            if (entry.hasUserEdits) {
                logger.info("[DiffFilter] $file -> SKIP: User edited this file.")
                return@filter false
            }

            // A.2 Binary files: a text diff would show decoded bytes as garbage.
            val absolutePath = absolutePathOf(file)
            if (absolutePath != null && isBinaryFile(absolutePath)) {
                logger.info("[DiffFilter] $file -> SKIP: Binary file.")
                return@filter false
            }

            // B. Server Consistency Check (Prevent Stale Diffs)
            // Server API may return stale/cached diffs from previous turns.
            // CRITICAL RULE: Diffs from Server API MUST have a corresponding session.step.ended event OR be a VFS Rescue.
            //
            // Why: serverEditedFiles contains real-time SSE events for THIS turn.
            // If Server API returns a diff without SSE claim, it's stale data from a previous turn.
            //
            // This also applies to synthetic diffs: VFS events can originate from checkout,
            // delayed refresh, or external tools and do not establish agent involvement.
            val isServerClaimed = file in snapshot.serverEditedFiles
            val isVfsTouched = file in snapshot.vfsChangedFiles || 
                              file in snapshot.aiCreatedFiles || 
                              file in snapshot.capturedBeforeContent.keys ||
                              file in extraVfsEvents
            
            if (!isServerClaimed) {
                logger.info("[DiffFilter] $file -> SKIP: No current-turn agent edit claim.")
                return@filter false
            }

            // C. Content Filter (Ghost Diffs)
            // If the resolved content is identical, there's nothing to accept/reject.
            // This filters out "noise" where VFS triggered but content didn't actually change,
            // or where Server sent a diff that matches current state.
            val deletedKnownFile = entry.diff.deleted && entry.resolvedBefore != null &&
                absolutePath != null && !File(absolutePath).exists()
            if (before == after && !deletedKnownFile && !entry.isNewFile) {
                logger.info("[DiffFilter] $file -> SKIP: Identical content (len=${before.length}).")
                return@filter false
            }

            logger.info("[DiffFilter] $file -> SHOW: Changed (B:${before.length} -> A:${after.length}, serverClaimed=$isServerClaimed, vfsTouched=$isVfsTouched)")
            true
        }

        // 4. Publish only new review snapshots. Concurrent sessions can report the same edit;
        // keep the original entry identity so an already open review remains actionable.
        return synchronized(scopeLock) {
            if (version != scopeVersion.get() || generation != turnVersion.get()) return emptyList()
            filteredEntries.filter { entry ->
                val pending = pendingDiffs[entry.file]
                val duplicate = pending != null &&
                    pending.resolvedBefore == entry.resolvedBefore &&
                    pending.resolvedAfter == entry.resolvedAfter &&
                    pending.diff.newFile == entry.diff.newFile &&
                    pending.diff.deleted == entry.diff.deleted &&
                    pending.isNewFile == entry.isNewFile
                if (duplicate) {
                    logger.info("[DiffFilter] ${entry.file} -> SKIP: Identical pending review snapshot.")
                } else {
                    pendingDiffs[entry.file] = entry
                }
                !duplicate
            }
        }
    }

    /**
     * Create a synthetic FileDiff for a file that VFS detected but Server didn't return.
     * This is the "Rescue" mechanism for files that the Server API missed.
     *
     * v2 carries no before/after content and no patch for rescued files, so the returned diff is
     * classified from `File.exists()` (+ VFS creation evidence) and content is re-derived by the
     * caller from local snapshots and the working tree.
     */
    private fun createSyntheticDiff(relativePath: String, snapshot: TurnSnapshot): FileDiff? {
        logger.info("[SyntheticDiff] Creating for: $relativePath")

        val absPath = PathUtil.resolveToSystemIndependentPath(currentBasePath(), relativePath)
        if (absPath == null) {
            logger.info("[SyntheticDiff] $relativePath -> SKIP: Cannot resolve path")
            return null
        }

        val file = File(absPath)
        val fileExists = file.exists()

        val afterContent = deriveAfter(relativePath)

        var beforeContent = getSnapshotBeforeContent(relativePath, snapshot)
        logger.info("[SyntheticDiff] $relativePath -> beforeContent from snapshot: ${beforeContent?.let { "${it.length} chars" } ?: "null"}")

        if (beforeContent == null) {
            // Determine what to do based on the scenario
            val isServerClaimed = relativePath in snapshot.serverEditedFiles
            val isVfsCreated = relativePath in snapshot.aiCreatedFiles

            when {
                // New file created by AI (VFS + Server confirm): before should be empty
                isVfsCreated && isServerClaimed -> {
                    logger.info("[SyntheticDiff] $relativePath -> New file (VFS + Server), before = empty")
                    beforeContent = ""
                }
                // File deleted but no captured content: we CANNOT rescue safely
                // because we don't know what the original content was.
                // NOTE: This case should NOT happen if Rescue logic is correct,
                // because we only rescue deletions when we HAVE captured content.
                !fileExists -> {
                    logger.warn("[SyntheticDiff] $relativePath -> SKIP: Deleted but no captured before content (this should not happen)")
                    return null
                }
                // File exists but we don't know the before state: skip to be safe
                else -> {
                    logger.info("[SyntheticDiff] $relativePath -> SKIP: Unknown before state (exists=$fileExists, serverClaimed=$isServerClaimed, vfsCreated=$isVfsCreated)")
                    return null
                }
            }
        }

        val finalBefore = beforeContent

        // Final sanity check: if before == after, no point creating this diff
        if (finalBefore == afterContent && fileExists && relativePath !in snapshot.aiCreatedFiles) {
            logger.info("[SyntheticDiff] $relativePath -> SKIP: before == after (no change)")
            return null
        }

        // Classify the change: the server never reported this file, so derive the status from disk.
        // "added" only when the file is VFS-new AND nothing existed before it, so that the status
        // stays consistent with `resolveBeforeContent` (a Replace must remain a modification).
        val status = when {
            !fileExists -> "deleted"
            finalBefore.isEmpty() && relativePath in snapshot.aiCreatedFiles -> "added"
            else -> "modified"
        }

        logger.info("[SyntheticDiff] $relativePath -> CREATED: status=$status, before=${finalBefore.length} chars, after=${afterContent.length} chars")
        // No patch and no line counts exist for a locally rescued change; content is re-derived
        // from the snapshot and the working tree by `getProcessedDiffs`.
        return FileDiff(relativePath, "", 0, 0, status)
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

    /**
     * Try to retrieve the "Before" content from the snapshot using all available sources.
     * Order:
     * 1. Pre-emptively Captured Content (Physical)
     * 2. LocalHistory Baseline (Time-based)
     * 3. Known State (Memory)
     */
    fun getSnapshotBeforeContent(relativePath: String, snapshot: TurnSnapshot): String? {
        val absPath = PathUtil.resolveToSystemIndependentPath(currentBasePath(), relativePath)

        // 1. Captured Content (Highest Priority)
        snapshot.capturedBeforeContent[relativePath]?.let {
            return it
        }
        
        // Note: We deliberately DO NOT check live capturedBeforeContent here.
        // Isolation requires we stick to the snapshot. Late events belong to the next turn.

        // 2. LocalHistory Baseline
        if (snapshot.baselineLabel != null && absPath != null) {
            try {
                snapshot.baselineLabel.getByteContent(absPath)?.let {
                    return String(it.bytes, Charsets.UTF_8)
                }
            } catch (e: Exception) {
                logger.info("[Turn #${snapshot.turnNumber}] LocalHistory lookup failed for $relativePath: ${e.message}")
            }
        }

        // 3. Known State
        return snapshot.knownFileStates[relativePath]
    }
    
    /**
     * VFS changes seen after the last turn ended (late refresh hints).
     *
     * Production reads the per-turn snapshot for turn data; these sets only carry the signals that
     * arrive once the turn is already closed.
     */
    fun getLiveVfsChangedFiles(): Set<String> = lateVfsChangedFiles.toSet()

    fun getLiveAiCreatedFiles(): Set<String> = lateAiCreatedFiles.toSet()
    
    fun getKnownFilePaths(): Set<String> {
        return lastKnownFileStates.keys.filter { isOwnedChange(it) }.toSet()
    }

    fun updateKnownState(files: List<String>, expectedVersion: Int? = null, expectedTurnVersion: Int? = null) {
        val version = expectedVersion ?: scopeVersion.get()
        val generation = expectedTurnVersion ?: turnVersion.get()
        if (!isCurrentScope(version) || generation != turnVersion.get()) return
        files.forEach { rawPath ->
            if (!isOwnedChange(rawPath)) {
                logger.debug("[Scope] Ignoring known state outside the project: $rawPath")
                return@forEach
            }
            val absPath = PathUtil.resolveToSystemIndependentPath(currentBasePath(), rawPath)
            if (absPath != null) {
                val file = File(absPath)
                if (file.exists() && file.isFile) {
                    val relativePath = PathUtil.relativizeToProject(currentBasePath(), absPath)
                    try {
                        val content = readSnapshotText(file)
                        // Ensure we store using the canonical relative path key
                        synchronized(scopeLock) {
                            if (!isCurrentScope(version) || generation != turnVersion.get()) return
                            if (content == null) {
                                lastKnownFileStates.remove(relativePath)
                            } else {
                                lastKnownFileStates[relativePath] = content
                            }
                        }
                        logger.debug("[Turn ${turnNumbers()}] Known state refreshed for $relativePath (cached=${content != null})")
                    } catch (e: Exception) {
                        logger.warn("[Turn ${turnNumbers()}] Failed to update known state for $relativePath: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Resolve the "before" content for a file using a snapshot's baseline.
     *
     * v2 carries no `before` content on the wire, so the previous state can only come from local
     * snapshots:
     * 1. `status == "added"` -> the file did not exist before this turn, so before is empty.
     * 2. Captured content / LocalHistory baseline / known state.
     * 3. `status == "deleted"` with nothing captured -> the file may still be on disk in a race, read it.
     * 4. Otherwise nothing is known about the previous state -> empty.
     */
    fun resolveBeforeContent(relativePath: String, diff: FileDiff, snapshot: TurnSnapshot): String? {
        val absPath = PathUtil.resolveToSystemIndependentPath(currentBasePath(), relativePath)

        // 1. Server status says the file was created in this turn: nothing existed before it.
        if (diff.newFile) {
            logger.info("[Turn #${snapshot.turnNumber}] Server status=added: $relativePath. Forcing before to empty.")
            return ""
        }

        // 2. Try to get content from snapshot sources (Capture, LocalHistory, KnownState)
        getSnapshotBeforeContent(relativePath, snapshot)?.let {
            logger.info("[Turn #${snapshot.turnNumber}] Resolved before content for $relativePath from snapshot (${it.length} chars)")
            return it
        }

        // 3. Deleted with no captured content: read the disk only when the file is still present.
        if (diff.deleted && absPath != null) {
            try {
                val file = File(absPath)
                if (file.exists()) {
                    logger.info("[Turn #${snapshot.turnNumber}] Server status=deleted but file still on disk. Using disk content as before.")
                    return file.readText()
                }
            } catch (e: Exception) {
                logger.warn("[Turn #${snapshot.turnNumber}] Failed to read disk fallback for $relativePath", e)
            }
        }

        // 4. Nothing is known about the previous state. Return null (not "") so callers can tell
        // "unknown" apart from a legitimately empty file and refuse destructive operations.
        logger.info("[Turn #${snapshot.turnNumber}] No before content could be resolved for $relativePath")
        return null
    }

    /**
     * Read a file's current on-disk content, the v2 source of truth for the diff "after" side.
     *
     * @return the file content, or an empty string when the file is missing or unreadable
     *         (a deleted file therefore reports an empty "after").
     */
    private fun deriveAfter(relativePath: String): String {
        val absPath = PathUtil.resolveLiteralPath(currentBasePath(), relativePath) ?: return ""
        val file = File(absPath)
        if (!file.exists() || !file.isFile) return ""
        return try {
            file.readText()
        } catch (e: Exception) {
            logger.warn("[SessionManager] Failed to read disk content for $relativePath: ${e.message}")
            ""
        }
    }

    // ==================== Accept/Reject Operations ====================

    /**
     * Accept a diff: stage the file via Git.
     */
    fun acceptDiff(entry: DiffEntry, onComplete: ((Boolean) -> Unit)? = null) {
        val path = entry.file
        val (basePath, version) = synchronized(scopeLock) {
            if (!isCurrentScope(entry.scopeVersion) || pendingDiffs[path] !== entry) {
                onComplete?.let { cb -> ApplicationManager.getApplication().invokeLater { cb(false) } }
                return
            }
            currentBasePath() to scopeVersion.get()
        }
        logger.info("[SessionManager] Accept: $path")

        AppExecutorUtil.getAppExecutorService().submit {
            if (!isCurrentScope(version) || pendingDiffs[path] !== entry) {
                onComplete?.let { cb -> ApplicationManager.getApplication().invokeLater { cb(false) } }
                return@submit
            }
            var success = false
            try {
                val absolutePath = PathUtil.resolveLiteralPath(basePath, path)
                val target = absolutePath?.let { PathUtil.checkedPath(workspaceRoots(), it) }
                val file = target?.toFile()
                val root = generateSequence(file?.parentFile) { it.parentFile }.firstOrNull { File(it, ".git").exists() }
                if (file != null && root != null) {
                    // Check the snapshot after the potentially slow index scan, immediately before add.
                    val staging = GitStageService {
                        val matches = if (entry.diff.deleted) !file.exists() else file.readText() == entry.resolvedAfter
                        matches && !project.isDisposed && isCurrentScope(version) && pendingDiffs[path] === entry &&
                            PathUtil.checkedPath(workspaceRoots(), absolutePath) == target
                    }
                    success = staging.stage(root, file.relativeTo(root).invariantSeparatorsPath)
                }
                if (!success) logger.warn("[SessionManager] Could not stage: $path")
            } catch (e: Exception) {
                logger.warn("[SessionManager] Accept failed: $path", e)
            }

            synchronized(scopeLock) {
                success = success && isCurrentScope(version) && pendingDiffs[path] === entry &&
                    pendingDiffs.remove(path, entry)
            }

            onComplete?.let { cb ->
                ApplicationManager.getApplication().invokeLater { cb(success && isCurrentScope(version)) }
            }
        }
    }

    /**
     * Reject a diff: restore file to its original state.
     */
    fun rejectDiff(entry: DiffEntry, onComplete: ((Boolean) -> Unit)? = null) {
        val app = ApplicationManager.getApplication()
        val (base, version) = synchronized(scopeLock) { currentBasePath() to scopeVersion.get() }
        AppExecutorUtil.getAppExecutorService().submit {
            val success = try {
                val absolute = PathUtil.resolveLiteralPath(base, entry.file)
                val target = absolute?.let { PathUtil.checkedPath(workspaceRoots(), it) }
                target != null && rejectChecked(entry, version, absolute, target)
            } catch (e: Exception) {
                logger.warn("[SessionManager] Reject failed: ${entry.file}", e)
                false
            }
            app.invokeLater {
                val current = success && isCurrentScope(version) && !project.isDisposed
                if (current) createSystemLabel("OpenCode Rejected: ${entry.file}")
                onComplete?.invoke(current)
            }
        }
    }

    private fun rejectChecked(entry: DiffEntry, version: Int, absolute: String, target: Path): Boolean {
        val path = entry.file
        val fs = LocalFileSystem.getInstance()
        val vf = fs.refreshAndFindFileByPath(absolute)
        fun stillCurrent(): Boolean {
            val pending = pendingDiffs[path]
            return !project.isDisposed && isCurrentScope(version) && isCurrentScope(entry.scopeVersion) &&
                (pending == null || pending == entry)
        }

        fun finish() = synchronized(scopeLock) {
            if (!stillCurrent()) return@synchronized
            pendingDiffs.remove(path, entry)
            if (entry.isNewFile) lastKnownFileStates.remove(path) else lastKnownFileStates[path] = entry.beforeContent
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
                return now.isRegularFile && before.fileKey() == now.fileKey() && before.size() == now.size() &&
                    before.lastModifiedTime() == now.lastModifiedTime()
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
                if (!sameTarget()) return false
                if (!restoreFile(target, entry.beforeContent.toByteArray(), ::canMutate)) return false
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

    private fun restoreFile(target: Path, bytes: ByteArray, canMutate: (() -> Boolean) -> Boolean): Boolean {
        val temporary = Files.createTempFile(target.parent, ".opencode-", ".tmp")
        val key = Files.readAttributes(temporary, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
        fun ownsTemporary(): Boolean {
            if (PathUtil.checkedPath(listOf(target.parent.toString()), temporary.toString()) != temporary) return false
            val attributes = Files.readAttributes(temporary, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            return attributes.isRegularFile && attributes.fileKey() == key
        }
        var moved = false
        try {
            if (!ownsTemporary()) return false
            Files.write(temporary, bytes, WRITE, NOFOLLOW_LINKS)
            Files.getFileAttributeView(target, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)?.let {
                val permissions = it.readAttributes().permissions()
                Files.getFileAttributeView(temporary, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
                    .setPermissions(permissions)
            }
            fun verifiedTemporary() = ownsTemporary() && matchesDiskBytes(temporary, bytes)
            if (!canMutate(::verifiedTemporary) || !ownsTemporary()) return false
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
        val relativePath = PathUtil.relativizeToProject(currentBasePath(), path)
        return pendingDiffs[relativePath]
    }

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
        turns.clear()
        gapChangedFiles.clear()
        lateVfsChangedFiles.clear()
        lateAiCreatedFiles.clear()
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
    val gitCheckout: GitCheckoutBaseline? = null
)
