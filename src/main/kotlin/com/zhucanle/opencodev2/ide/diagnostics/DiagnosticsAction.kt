package com.zhucanle.opencodev2.ide.diagnostics

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction

class DiagnosticsAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.isDisposed == false
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (!project.isDisposed) DiagnosticsDialog(project).show()
    }
}
