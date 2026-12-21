package com.zhucanle.opencodev2.ide.diff

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project

import java.util.IdentityHashMap

import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.session.SessionManager

/** The snapshots shown together, not the global history of unhandled files. */
internal class DiffReviewBatch(entries: List<DiffEntry>) {
    private val entries = entries.toMutableList()
    private val cache = IdentityHashMap<DiffEntry, SimpleDiffRequest>()

    fun indexOf(entry: DiffEntry) = entries.indexOfFirst { it === entry }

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

    fun requests(project: Project): List<SimpleDiffRequest> = entries.map { entry ->
        cache.getOrPut(entry) {
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(entry.file)
            val factory = DiffContentFactory.getInstance()
            val request = SimpleDiffRequest(
                entry.file,
                factory.create(project, entry.beforeContent, fileType),
                factory.create(project, entry.resolvedAfter, fileType),
                "Original",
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
            request
        }
    }
}
