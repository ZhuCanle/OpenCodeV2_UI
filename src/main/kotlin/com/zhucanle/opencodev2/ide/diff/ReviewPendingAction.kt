package com.zhucanle.opencodev2.ide.diff

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction

import com.zhucanle.opencodev2.ide.session.SessionManager

class ReviewPendingAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.service<SessionManager>()?.hasPendingDiffs() == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        review(project.service(), project.service())
    }

    internal fun review(manager: SessionManager, viewer: DiffViewerService) {
        val current = manager.getAllDiffEntries().filter { manager.isPending(it) }
        if (current.isNotEmpty()) viewer.showMultiFileDiff(current)
    }
}
