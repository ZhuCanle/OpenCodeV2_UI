package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.util.PathUtil

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.VirtualFile

/**
 * Sends file path references to the OpenCode terminal.
 * 
 * - Editor selection: @path#Lstart-end (NO content, just the reference)
 * - Project View selection: @path for each file/directory
 *
 * Requires an active terminal; a web tab cannot receive TTY input.
 */
class SendSelectionToTerminalAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.BGT
    }
    
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val openCodeService = project.service<OpenCodeService>()

        val editor = e.getData(CommonDataKeys.EDITOR)
        val virtualFiles = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)

        val textToSend = StringBuilder()

        fun reference(file: VirtualFile): String? {
            val path = openCodeService.sessionManager.referencePath(file.path)
            if (path.any { it.isISOControl() || it in "\"\u2028\u2029" }) {
                NotificationGroupManager.getInstance().getNotificationGroup("OpenCodeV2")
                    .createNotification(
                        "Cannot send reference",
                        "The selected reference contains a double quote, line break or control character.",
                        NotificationType.WARNING
                    ).notify(project)
                return null
            }
            return formatPathReference(path)
        }

        if (editor != null) {
            e.getData(CommonDataKeys.VIRTUAL_FILE)?.let { file ->
                val referencePath = reference(file) ?: return
                if (editor.selectionModel.hasSelection()) {
                    // Editor selection: only @path#Lstart-end (NO content)
                    val selectionModel = editor.selectionModel
                    val document = editor.document
                    val startLine = document.getLineNumber(selectionModel.selectionStart) + 1
                    val endLine = document.getLineNumber(selectionModel.selectionEnd - 1) + 1

                    textToSend.append("@$referencePath#L$startLine-$endLine")
                } else {
                    // No selection: share current file reference
                    textToSend.append("@$referencePath")
                }
            }
        } else if (virtualFiles != null && virtualFiles.isNotEmpty()) {
            // Project View selection: @path per file/directory
            val focusedFile = e.getData(CommonDataKeys.VIRTUAL_FILE)
            val normalizedSelection = normalizeProjectSelection(virtualFiles, focusedFile)
            for (file in normalizedSelection) {
                val referencePath = reference(file) ?: return
                textToSend.append("@$referencePath ")
            }
        }

        if (textToSend.isNotEmpty()) {
            val payload = textToSend.toString().trimEnd() + " "
            openCodeService.focusOrCreateTerminalAndPaste(payload)
        }
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        if (project == null) {
            e.presentation.isEnabledAndVisible = false
            return
        }

        val editor = e.getData(CommonDataKeys.EDITOR)
        val virtualFiles = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)

        val hasEditorContext = editor != null && e.getData(CommonDataKeys.VIRTUAL_FILE) != null
        val hasFileSelection = virtualFiles != null && virtualFiles.isNotEmpty()

        e.presentation.isEnabledAndVisible = hasEditorContext || hasFileSelection
        if (!project.service<OpenCodeService>().canPaste()) {
            e.presentation.isEnabled = false
            e.presentation.description = "Open an OpenCode terminal to send references."
        }
    }

    private fun formatPathReference(path: String): String {
        return if (path.any { it.isWhitespace() || it == '#' }) {
            "\"$path\""
        } else {
            path
        }
    }

    private fun normalizeProjectSelection(
        selectedFiles: Array<VirtualFile>,
        focusedFile: VirtualFile?
    ): List<VirtualFile> {
        val all = LinkedHashMap<String, VirtualFile>()
        selectedFiles.forEach { all[it.path] = it }

        // Some IDE versions may provide descendants in VIRTUAL_FILE_ARRAY when a directory is selected.
        // If focused item is a directory but missing from array, add it to preserve directory semantics.
        if (focusedFile != null && focusedFile.isDirectory) {
            all.putIfAbsent(focusedFile.path, focusedFile)
        }

        val sorted = all.values.sortedBy { it.path.length }
        val kept = mutableListOf<VirtualFile>()
        for (candidate in sorted) {
            val candidatePath = PathUtil.toSystemIndependentPath(candidate.path)
            val hasParentSelected = kept.any { parent ->
                val parentPath = PathUtil.toSystemIndependentPath(parent.path)
                candidatePath == parentPath || candidatePath.startsWith("$parentPath/")
            }
            if (!hasParentSelected) {
                kept.add(candidate)
            }
        }
        return kept
    }
}
