package com.zhucanle.opencodev2.ide.diff

import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.components.service
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import java.lang.ref.WeakReference
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/**
 * Service for showing diffs using JetBrains native DiffManager.
 */
@Service(Service.Level.PROJECT)
open class DiffViewerService(private val project: Project) : Disposable {

    private val logger = Logger.getInstance(DiffViewerService::class.java)
    private var lastOpenedDiffFile: WeakReference<VirtualFile>? = null
    private var activeBatch: WeakReference<DiffReviewBatch>? = null
    private val reviewGeneration = AtomicLong()
    private var displayToken = Any()

    private var listeningForClose = false
    private var displayedIndex = 0

    private fun trackReviewClose() {
        if (listeningForClose) return
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    if (lastOpenedDiffFile?.get() === file && !source.isFileOpen(file)) {
                        logger.info("[DiffViewer] Review tab closed outside batch rebuild")
                    }
                }
            })
        listeningForClose = true
    }

    /** Path ownership can canonicalize external roots. Only identity checks belong on the EDT. */
    internal fun reopen(manager: SessionManager, load: () -> List<DiffEntry>): Future<*> {
        val generation = reviewGeneration.incrementAndGet()
        val scope = manager.reviewScope
        fun current() = !project.isDisposed && generation == reviewGeneration.get() && manager.isCurrentScope(scope)
        return AppExecutorUtil.getAppExecutorService().submit {
            if (!current()) return@submit
            val entries = load()
            ApplicationManager.getApplication().invokeLater {
                if (!current()) return@invokeLater
                val pending = entries.filter(manager::isPending)
                if (pending.isNotEmpty()) showMultiFileDiff(pending, 0)
            }
        }
    }

    /**
     * Show diffs for multiple entries in a chain.
     * Note: entries should have resolvedBefore pre-populated on a background thread.
     */
    open fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int? = null) {
        val manager = project.service<SessionManager>()
        val current = entries.filter(manager::isPending)
        if (current.isEmpty()) return
        val last = activeBatch?.get()
        val previous = last?.takeIf { initialIndex == null && isActive(it) }
        val selected = previous?.assignedEntry()
        val merged = previous?.withTurn(manager, current)
        val reason = when {
            initialIndex != null -> "explicit"
            last == null -> "new"
            previous == null -> "inactive"
            merged == null -> "different-or-mixed-session"
            else -> "merge"
        }
        val batch = DiffReviewBatch(merged ?: current)
        val pending = batch.remaining(manager)
        if (pending.isEmpty()) return
        val preferred = pending.indexOfFirst {
            selected != null && it.file == selected.file && it.sessionId == selected.sessionId
        }
        reviewGeneration.incrementAndGet()
        activeBatch = WeakReference(batch)
        showBatch(batch, initialIndex ?: preferred.coerceAtLeast(0), reason)
    }

    /** A later turn can undo the last change without producing any new diff. */
    internal fun pruneResolved() {
        val batch = activeBatch?.get()?.takeIf(::isActive) ?: return
        val manager = project.service<SessionManager>()
        if (!batch.hasResolvedEntries(manager)) return
        val selected = batch.assignedEntry()
        val index = selected?.let(batch::indexOf) ?: displayedIndex
        batch.remaining(manager)
        val preferred = selected?.let(batch::indexOf) ?: -1
        showBatch(batch, if (preferred >= 0) preferred else index, "prune")
    }

    internal fun advance(batch: DiffReviewBatch, index: Int) {
        if (!isActive(batch)) return
        batch.remaining(project.service<SessionManager>())
        showBatch(batch, index, "advance")
    }

    // A sibling can finish after navigation or a same-batch rebuild. Reconcile the live
    // chain, but never revive a closed review or supersede a pending history reopen.
    internal fun afterDecision(batch: DiffReviewBatch, entry: DiffEntry): () -> Unit {
        val generation = reviewGeneration.get()
        val manager = project.service<SessionManager>()
        val scope = manager.reviewScope
        return {
            val live = activeBatch?.get()
            if (live != null && live !== batch && live.indexOf(entry) >= 0 && manager.isCurrentScope(scope)) {
                // A later turn carried this exact snapshot while its decision was still in flight.
                pruneResolved()
            }
            val index = batch.indexOf(entry)
            if (index >= 0 && generation == reviewGeneration.get() && manager.isCurrentScope(scope) && isActive(batch)) {
                val selected = batch.assignedEntry()
                val remaining = batch.remaining(manager)
                val preferred = remaining.indexOfFirst { it === selected }
                showBatch(batch, if (preferred >= 0) preferred else index, "decision")
            }
        }
    }

    internal fun isActive(batch: DiffReviewBatch): Boolean {
        if (project.isDisposed || activeBatch?.get() !== batch) return false
        val opened = lastOpenedDiffFile ?: return batch.hasAssignedRequest()
        val file = opened.get() ?: return false
        return file.isValid && FileEditorManager.getInstance(project).isFileOpen(file)
    }

    internal fun reviewGuard(batch: DiffReviewBatch, entry: DiffEntry): () -> Boolean {
        val generation = reviewGeneration.get()
        val display = displayToken
        val assignment = batch.assignment(entry) ?: return { false }
        return {
            generation == reviewGeneration.get() && display === displayToken &&
                isActive(batch) && batch.assignment(entry) === assignment
        }
    }

    internal fun replace(batch: DiffReviewBatch, old: DiffEntry, next: DiffEntry) {
        val manager = project.service<SessionManager>()
        if (!isActive(batch) || !manager.isPending(next) || !batch.replace(old, next)) return
        batch.remaining(manager)
        val index = batch.indexOf(next)
        if (index >= 0) showBatch(batch, index, "refresh")
    }

    private fun showBatch(batch: DiffReviewBatch, index: Int, reason: String) {
        displayToken = Any()
        closeLastOpenedDiff()
        if (batch.size == 0) {
            logger.info("[DiffViewer] Closed empty batch reason=$reason")
            activeBatch = null
            return
        }

        // Chain index is passed through the constructor: DiffRequestChain.setIndex() is deprecated.
        displayedIndex = index.coerceIn(0, batch.size - 1)
        val chain = if (batch.size == 1) {
            SimpleDiffRequestChain(batch.requests(project))
        } else {
            SimpleDiffRequestChain.fromProducers(batch.producers(project), displayedIndex)
        }

        // Track the opened diff file for cleanup
        trackReviewClose()
        val connection = project.messageBus.connect(this)
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                if (file.javaClass.name.contains("DiffVirtualFile")) {
                    lastOpenedDiffFile = WeakReference(file)
                    connection.disconnect()
                }
            }
        })

        logger.info("[DiffViewer] Showing ${batch.size} files reason=$reason loaded=${batch.loadedCount}")
        showChain(batch, chain)

        // Cleanup listener if not triggered
        ApplicationManager.getApplication().invokeLater {
            try { connection.disconnect() } catch (_: Exception) {}
        }
    }

    internal open fun showChain(batch: DiffReviewBatch, chain: SimpleDiffRequestChain) {
        DiffManager.getInstance().showDiff(project, chain, DiffDialogHints.DEFAULT)
    }

    private fun closeLastOpenedDiff() {
        lastOpenedDiffFile?.get()?.takeIf { it.isValid }?.let { file ->
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) FileEditorManager.getInstance(project).closeFile(file)
            }
        }
        lastOpenedDiffFile = null
    }

    override fun dispose() {
        reviewGeneration.incrementAndGet()
        activeBatch = null
        closeLastOpenedDiff()
    }
}
