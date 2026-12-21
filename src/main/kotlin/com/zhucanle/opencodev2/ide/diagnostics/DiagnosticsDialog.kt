package com.zhucanle.opencodev2.ide.diagnostics

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.concurrency.AppExecutorUtil

import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action

internal class DiagnosticsDialog(private val project: Project) : DialogWrapper(project) {
    private val report = JBTextArea(20, 52).apply { isEditable = false }
    private val refresh = object : AbstractAction("Refresh") {
        override fun actionPerformed(e: ActionEvent?) = reload()
    }
    private val copy = object : AbstractAction("Copy Diagnostics") {
        override fun actionPerformed(e: ActionEvent?) {
            CopyPasteManager.getInstance().setContents(StringSelection(report.text))
        }
    }

    init {
        title = "OpenCode Diagnostics"
        setCancelButtonText("Close")
        copy.isEnabled = false
        init()
        reload()
    }

    override fun createCenterPanel() = JBScrollPane(report)
    override fun createActions(): Array<Action> = arrayOf(refresh, copy, cancelAction)

    private fun reload() {
        refresh.isEnabled = false
        AppExecutorUtil.getAppExecutorService().execute {
            if (project.isDisposed || isDisposed) return@execute
            val text = OpenCodeDiagnostics(project).snapshot().render()
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed || isDisposed) return@invokeLater
                report.text = text
                report.caretPosition = 0
                copy.isEnabled = true
                refresh.isEnabled = true
            }, ModalityState.any())
        }
    }
}
