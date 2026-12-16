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
import java.lang.ref.WeakReference

/**
 * Service for showing diffs using JetBrains native DiffManager.
 */
@Service(Service.Level.PROJECT)
open class DiffViewerService(private val project: Project) : Disposable {

    private val logger = Logger.getInstance(DiffViewerService::class.java)
    private var lastOpenedDiffFile: WeakReference<VirtualFile>? = null
    private var activeBatch: WeakReference<DiffReviewBatch>? = null

    /**
     * Show diffs for multiple entries in a chain.
     * Note: entries should have resolvedBefore pre-populated on a background thread.
     */
    open fun showMultiFileDiff(entries: List<DiffEntry>, initialIndex: Int? = null) {
        if (entries.isEmpty()) return
        val batch = DiffReviewBatch(entries)
        if (batch.remaining(project.service()).isEmpty()) return
        activeBatch = WeakReference(batch)
        showBatch(batch, initialIndex ?: 0)
    }

    internal fun advance(batch: DiffReviewBatch, index: Int) {
        if (activeBatch?.get() !== batch) return
        batch.remaining(project.service<SessionManager>())
        showBatch(batch, index)
    }

    private fun showBatch(batch: DiffReviewBatch, index: Int) {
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
        DiffManager.getInstance().showDiff(project, chain, DiffDialogHints.DEFAULT)

        // Cleanup listener if not triggered
        ApplicationManager.getApplication().invokeLater {
            try { connection.disconnect() } catch (_: Exception) {}
        }
    }

    private fun closeLastOpenedDiff() {
        lastOpenedDiffFile?.get()?.takeIf { it.isValid }?.let { file ->
            ApplicationManager.getApplication().invokeLater {
                FileEditorManager.getInstance(project).closeFile(file)
            }
        }
        lastOpenedDiffFile = null
    }

    override fun dispose() {
        activeBatch = null
        closeLastOpenedDiff()
    }
}
