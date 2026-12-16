package com.zhucanle.opencodev2.ide.web

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil

import java.util.concurrent.TimeUnit

class OpenCodeWebFileEditorProvider : FileEditorProvider, DumbAware {
    companion object {
        internal fun editorState(project: Project, file: OpenCodeWebVirtualFile): WebEditorState {
            if (project.isDisposed) return WebEditorState.CLOSED
            val manager = FileEditorManager.getInstance(project)
            val editors = manager.getAllEditors(file)
            return when {
                editors.any { it is OpenCodeWebFileEditor && it.isValid && it.initialized } -> WebEditorState.LIVE
                manager.isFileOpen(file) -> WebEditorState.FAILED
                else -> WebEditorState.CLOSED
            }
        }

        fun scheduleDisposalCheck(file: OpenCodeWebVirtualFile, project: Project) {
            val lifecycle = file.lifecycle ?: return
            val check = lifecycle.checkAfterClose()
            lifecycle.pending = AppExecutorUtil.getAppScheduledExecutorService().schedule({
                ApplicationManager.getApplication().invokeLater {
                    if (file.lifecycle === lifecycle) check(editorState(project, file))
                }
            }, 5, TimeUnit.SECONDS)
        }
    }

    override fun accept(project: Project, file: VirtualFile): Boolean =
        file is OpenCodeWebVirtualFile && file.lifecycle != null && WebModeSupport.isJcefSupported()

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        require(file is OpenCodeWebVirtualFile)
        val editor = OpenCodeWebFileEditor(project, file)
        if (editor.initialized) {
            file.lifecycle?.editorCreated()
        } else {
            // A move can create a new editor after the original open callback has completed.
            // Wait until the editor manager has finished updating its split panes.
            ApplicationManager.getApplication().invokeLater {
                if (file.lifecycle != null && editorState(project, file) == WebEditorState.FAILED) {
                    file.lifecycle?.initializationFailed()
                }
            }
        }
        return editor
    }

    override fun getEditorTypeId(): String = "opencode-web-editor"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}
