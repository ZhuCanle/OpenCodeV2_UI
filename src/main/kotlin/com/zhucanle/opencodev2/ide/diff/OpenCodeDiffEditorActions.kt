package com.zhucanle.opencodev2.ide.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages

import com.zhucanle.opencodev2.ide.api.models.DiffEntry
import com.zhucanle.opencodev2.ide.session.RefreshResult
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.session.StageResult

internal class AcceptFromDiffEditorAction(
    private val displayedEntry: DiffEntry,
    private val batch: DiffReviewBatch
) : AnAction() {
    init {
        templatePresentation.text = "Accept"
        templatePresentation.description = "Accept this change (git add)"
        templatePresentation.icon = AllIcons.Actions.Checked
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val sessionManager = project.service<SessionManager>()

        val entry = displayedEntry
        val viewer = project.service<DiffViewerService>()
        val active = viewer.reviewGuard(batch, entry)
        val previousIndex = batch.remaining(sessionManager).indexOfFirst { it === entry }
        if (!active() || previousIndex < 0) {
            Messages.showWarningDialog(project, StageResult.EXPIRED.message, "Accept Failed")
            return
        }
        sessionManager.acceptWithResult(entry) { result ->
            if (!active()) return@acceptWithResult
            when (result) {
                StageResult.SUCCESS -> viewer.advance(batch, previousIndex)
                StageResult.CHANGED -> offerRefresh(project, sessionManager, viewer, active)
                else -> Messages.showWarningDialog(project, result.message, "Accept Failed")
            }
        }
    }

    private fun offerRefresh(
        project: Project,
        manager: SessionManager,
        viewer: DiffViewerService,
        active: () -> Boolean
    ) {
        val entry = displayedEntry
        if (!manager.isPending(entry)) return
        val choice = Messages.showDialog(
            project, StageResult.CHANGED.message, "File Changed",
            arrayOf("Refresh Diff", "View File"), 0, Messages.getWarningIcon()
        )
        if (!active() || !manager.isPending(entry)) return
        when (choice) {
            0 -> manager.refreshDiff(entry, active) { result ->
                if (!active()) return@refreshDiff
                when (result) {
                    is RefreshResult.Replaced -> viewer.replace(batch, entry, result.entry)
                    RefreshResult.NoChange -> viewer.advance(batch, batch.indexOf(entry))
                    is RefreshResult.Refused -> Messages.showWarningDialog(
                        project, result.reason.message, "Cannot Refresh Diff"
                    )
                }
            }
            1 -> manager.resolveReviewFile(entry) { file ->
                if (!active() || !manager.isPending(entry)) return@resolveReviewFile
                if (file == null) {
                    Messages.showWarningDialog(
                        project, "The file is missing or its path is no longer safe to open.", "Cannot View File"
                    )
                } else {
                    FileEditorManager.getInstance(project).openFile(file, true)
                }
            }
        }
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        val enabled = project != null && project.service<SessionManager>().isPending(displayedEntry)
        e.presentation.isEnabled = enabled && displayedEntry.canApply
    }
}

internal class RejectFromDiffEditorAction(
    private val displayedEntry: DiffEntry,
    private val batch: DiffReviewBatch
) : AnAction() {
    private val filePath = displayedEntry.file
    init {
        templatePresentation.text = "Reject"
        templatePresentation.description = "Reject this change (restore original)"
        templatePresentation.icon = AllIcons.Actions.Rollback
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return

        val sessionManager = project.service<SessionManager>()
        val entry = displayedEntry
        if (entry.refreshed) return
        val viewer = project.service<DiffViewerService>()
        val active = viewer.reviewGuard(batch, entry)
        if (!active() || !sessionManager.isPending(entry)) {
            Messages.showWarningDialog(project, "This diff is out of date. Review the latest diff before rejecting.", "Reject Failed")
            return
        }

        // Build confirmation message based on file state
        val isNewFile = entry.isNewFile
        val hasUserEdits = entry.hasUserEdits
        
        val message = buildString {
            if (isNewFile) {
                append("Delete new file '${entry.file}'?\n\n")
                append("This file was created by OpenCode and will be removed.")
            } else {
                append("Reject changes to '${entry.file}'?\n\n")
                append("The file will be restored to its state before OpenCode modified it.")
            }
            
            // Per design doc: warn if user has edits in this file
            if (hasUserEdits) {
                append("\n\n")
                append("WARNING: You have also edited this file. Your changes will be lost!")
            }
        }

        val confirm = Messages.showYesNoDialog(
            project,
            message,
            if (hasUserEdits) "Confirm Reject (Data Loss Warning)" else "Confirm Reject",
            Messages.getQuestionIcon()
        )

        if (confirm != Messages.YES || !active()) return
        if (!sessionManager.isPending(entry)) {
            Messages.showWarningDialog(project, "This review has already changed or closed.", "Reject Failed")
            return
        }

        val before = batch.remaining(sessionManager)
        val previousIndex = before.indexOfFirst { it === entry }
        if (previousIndex < 0) return

        // Use the callback to navigate after reject completes (no more ProgressManager race)
        sessionManager.rejectDiff(entry) { success ->
            if (!active()) return@rejectDiff
            if (success) {
                viewer.advance(batch, previousIndex)
            } else {
                Messages.showWarningDialog(project,
                    "Could not restore $filePath. The file may have changed since this diff was captured. " +
                        "Review the current file before rejecting.", "Reject Failed")
            }
        }
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabled = !displayedEntry.refreshed && displayedEntry.canApply &&
            project?.service<SessionManager>()?.isPending(displayedEntry) == true
    }
}
