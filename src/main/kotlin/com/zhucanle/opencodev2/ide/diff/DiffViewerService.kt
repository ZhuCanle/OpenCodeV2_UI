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
                if (pending.isNotEmpty()) showMultiFileDiff(pending)
            }
        }
    }

    /**
     * Show diffs for multiple entries in a chain.
     * Note: entries should have resolvedBefore pre-populated on a background thread.
     */
    open fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int? = null) {
        if (entries.isEmpty()) return
        val batch = DiffReviewBatch(entries)
        if (batch.remaining(project.service()).isEmpty()) return
        reviewGeneration.incrementAndGet()
        activeBatch = WeakReference(batch)
        showBatch(batch, initialIndex ?: 0)
    }

    internal fun advance(batch: DiffReviewBatch, index: Int) {
        if (!isActive(batch)) return
        batch.remaining(project.service<SessionManager>())
        showBatch(batch, index)
    }

    // A sibling can finish after navigation or a same-batch rebuild. Reconcile the live
    // chain, but never revive a closed review or supersede a pending history reopen.
    internal fun afterDecision(batch: DiffReviewBatch, entry: DiffEntry): () -> Unit {
        val generation = reviewGeneration.get()
        val manager = project.service<SessionManager>()
        val scope = manager.reviewScope
        return {
            val index = batch.indexOf(entry)
            if (index >= 0 && generation == reviewGeneration.get() && manager.isCurrentScope(scope) && isActive(batch)) {
                val selected = batch.assignedEntry()
                val remaining = batch.remaining(manager)
                val preferred = remaining.indexOfFirst { it === selected }
                showBatch(batch, if (preferred >= 0) preferred else index)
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
        if (index >= 0) showBatch(batch, index)
    }

    private fun showBatch(batch: DiffReviewBatch, index: Int) {
        displayToken = Any()
        closeLastOpenedDiff()
        val requests = batch.requests(project)
        if (requests.isEmpty()) {
            activeBatch = null
            return
        }

        // Chain index is passed through the constructor: DiffRequestChain.setIndex() is deprecated.
        val chain = SimpleDiffRequestChain(requests, index.coerceIn(0, requests.lastIndex))

        // Track the opened diff file for cleanup
        val connection = project.messageBus.connect(this)
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                if (file.javaClass.name.contains("DiffVirtualFile")) {
                    lastOpenedDiffFile = WeakReference(file)
                    connection.disconnect()
                }
            }
        })

        logger.info("[DiffViewer] Showing ${requests.size} files")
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
