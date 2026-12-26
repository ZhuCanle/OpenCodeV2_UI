package com.zhucanle.opencodev2.ide.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.InlayModel
import com.intellij.openapi.util.Disposer

import javax.swing.JComponent
import javax.swing.SwingUtilities

/** Native preedit text adds width to a full grid row without consuming any terminal cells. */
internal class TerminalComposition private constructor(
    private val editor: Editor,
    private val root: JComponent
) : InlayModel.Listener, Disposable {
    private var composition: Inlay<*>? = null

    override fun onAdded(inlay: Inlay<*>) {
        if (inlay.renderer.javaClass.name != IME_RENDERER || editor.isDisposed) return
        if (!SwingUtilities.isDescendingFrom(editor.contentComponent, root)) return
        val wrapsEnabled = editor.settings.isUseSoftWraps
        if (!wrapsEnabled && composition == null) return
        composition = inlay
        if (wrapsEnabled) editor.settings.isUseSoftWraps = false
    }

    override fun onRemoved(inlay: Inlay<*>) {
        if (composition !== inlay) return
        // Output replacement can remove the inlay while the caret model is updating.
        // A new preedit in the same event supersedes this restore without reflowing the grid.
        ApplicationManager.getApplication().invokeLater({
            if (composition === inlay) restore()
        }, ModalityState.stateForComponent(root))
    }

    private fun restore() {
        if (composition == null) return
        composition = null
        if (!editor.isDisposed) editor.settings.isUseSoftWraps = true
    }

    override fun dispose() = restore()

    companion object {
        // Match by name only: on IDEs with another renderer keep the native behavior.
        private const val IME_RENDERER = "com.intellij.openapi.editor.impl.InputMethodInlayRenderer"

        fun install(editor: Editor, root: JComponent, parent: Disposable) {
            val listener = TerminalComposition(editor, root)
            Disposer.register(parent, listener)
            editor.inlayModel.addListener(listener, listener)
        }
    }
}
