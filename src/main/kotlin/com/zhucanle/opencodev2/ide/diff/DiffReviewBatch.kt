package com.zhucanle.opencodev2.ide.diff

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolder

import java.util.IdentityHashMap

import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.session.SessionManager

/** The snapshots shown together, not the global history of unhandled files. */
internal class DiffReviewBatch(entries: List<DiffEntry>) {
    private val entries = entries.toMutableList()
    // Only the EDT owns the map. A late producer can finish its detached slot, never reinsert it.
    private val cache = IdentityHashMap<DiffEntry, Lazy<ReviewRequest>>()
    val size get() = entries.size
    val loadedCount get() = cache.values.count { it.isInitialized() }

    // Both editor tabs and standalone windows unassign their request on processor disposal.
    // A new assignment must never revive a callback from an earlier display of the same request.
    private class ReviewRequest(
        title: String,
        before: DiffContent,
        after: DiffContent,
        afterTitle: String
    ) : SimpleDiffRequest(title, before, after, "Original", afterTitle) {
        var assignment: Any? = null
            private set

        override fun onAssigned(isAssigned: Boolean) {
            assignment = if (isAssigned) Any() else null
            super.onAssigned(isAssigned)
        }
    }

    fun assignment(entry: DiffEntry): Any? = cache[entry]?.takeIf { it.isInitialized() }?.value?.assignment

    fun hasAssignedRequest() = assignedEntry() != null

    fun assignedEntry() = entries.firstOrNull { assignment(it) != null }

    fun hasResolvedEntries(manager: SessionManager) = entries.any { !manager.isPending(it) }

    fun indexOf(entry: DiffEntry) = entries.indexOfFirst { it === entry }

    /** Keep the previous slot for replacements, then append genuinely new paths. */
    fun withTurn(manager: SessionManager, incoming: List<DiffEntry>): List<DiffEntry>? {
        val session = incoming.first().sessionId ?: return null
        if (entries.any { it.sessionId != session } || incoming.any { it.sessionId != session }) return null
        val updates = incoming.associateByTo(linkedMapOf()) { it.file }
        val retained = entries.mapNotNull { updates.remove(it.file) ?: it.takeIf(manager::isPending) }
        Logger.getInstance(DiffReviewBatch::class.java).info(
            "[DiffViewer] Merge previous=$size appended=${updates.size} replaced=${incoming.size - updates.size} " +
                "removed=${size - retained.size}"
        )
        return retained + updates.values
    }

    fun replace(old: DiffEntry, next: DiffEntry): Boolean {
        val index = indexOf(old)
        if (index < 0 || old.file != next.file || old.scopeVersion != next.scopeVersion) return false
        entries[index] = next
        cache.remove(old)
        return true
    }

    fun remaining(manager: SessionManager): List<DiffEntry> {
        entries.removeAll {
            if (manager.isPending(it)) return@removeAll false
            cache.remove(it)
            true
        }
        return entries.toList()
    }

    fun producers(project: Project): List<DiffRequestProducer> = entries.map { entry ->
        val slot = slot(project, entry)
        object : DiffRequestProducer {
            override fun getName() = entry.file

            override fun process(context: UserDataHolder, indicator: ProgressIndicator): SimpleDiffRequest {
                indicator.checkCanceled()
                return slot.value
            }
        }
    }

    fun requests(project: Project): List<SimpleDiffRequest> = entries.map { slot(project, it).value }

    private fun slot(project: Project, entry: DiffEntry) = cache.getOrPut(entry) {
        lazy(LazyThreadSafetyMode.PUBLICATION) { request(project, entry) }
    }

    private fun request(project: Project, entry: DiffEntry): ReviewRequest {
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(entry.file)
        val factory = DiffContentFactory.getInstance()
        val request = ReviewRequest(
            entry.file,
            factory.create(project, entry.beforeContent, fileType),
            factory.create(project, entry.resolvedAfter, fileType),
            when {
                entry.refreshed -> "Modified (includes subsequent changes; Accept to stage)"
                entry.hasUserEdits -> "Modified (OpenCode + User)"
                else -> "Modified (OpenCode)"
            }
        )
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, listOf(
            AcceptFromDiffEditorAction(entry, this),
            RejectFromDiffEditorAction(entry, this)
        ))
        return request
    }
}
