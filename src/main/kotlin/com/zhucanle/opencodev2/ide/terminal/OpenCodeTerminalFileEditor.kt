package com.zhucanle.opencodev2.ide.terminal

import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile

import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/** One Swing terminal can only have one parent. The last active surviving pane takes it back. */
internal class TerminalHosts(private val backend: TerminalBackend) : Disposable {
    private val panes = linkedSetOf<OpenCodeTerminalFileEditor>()
    private var active: OpenCodeTerminalFileEditor? = null

    fun attach(pane: OpenCodeTerminalFileEditor) {
        panes.add(pane)
        if (active == null) activate(pane) else pane.showSwitch()
    }

    fun activate(pane: OpenCodeTerminalFileEditor) {
        if (active === pane || !panes.remove(pane)) return
        panes.add(pane)
        active?.showSwitch()
        active = pane
        pane.showTerminal(backend)
    }

    fun detach(pane: OpenCodeTerminalFileEditor) {
        if (!panes.remove(pane)) return
        pane.disconnect()
        if (active === pane) {
            active = null
            panes.lastOrNull()?.let(::activate)
        }
    }

    override fun dispose() {
        panes.forEach { it.disconnect() }
        panes.clear()
        active = null
        backend.dispose()
    }
}

/**
 * FileEditor implementation that wraps a terminal widget for display in the editor area.
 */
class OpenCodeTerminalFileEditor internal constructor(
    private val project: Project,
    private val virtualFile: OpenCodeTerminalVirtualFile,
    private var hosts: TerminalHosts?
) : UserDataHolderBase(), FileEditor {

    private val propertyChangeSupport = PropertyChangeSupport(this)
    private val isDisposed = AtomicBoolean(false)
    private val panel = JPanel(BorderLayout())
    private var focusTarget: JComponent? = null
    private val switch = JButton("Terminal active in another pane — show it here").apply {
        addActionListener {
            selectNotify()
            focusTarget?.requestFocusInWindow()
        }
    }

    init {
        hosts?.attach(this) ?: disconnect()
    }

    override fun getComponent(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent? = focusTarget

    override fun selectNotify() {
        hosts?.activate(this)
    }

    internal fun showTerminal(backend: TerminalBackend) {
        val reworked = backend.status.actual == TerminalEngineChoice.REWORKED
        display(backend.component, backend.preferredFocusableComponent, reworked)
    }

    internal fun showSwitch() = display(switch, switch)

    internal fun disconnect() {
        hosts = null
        display(JLabel("OpenCode Terminal disconnected. Please close and reopen.", SwingConstants.CENTER), null)
    }

    private fun display(content: JComponent, focus: JComponent?, reworked: Boolean = false) {
        panel.removeAll()
        if (reworked) {
            panel.add(JLabel("Reworked terminal: OpenCode file links are unavailable."), BorderLayout.NORTH)
        }
        panel.add(content, BorderLayout.CENTER)
        focusTarget = focus
        panel.revalidate()
        panel.repaint()
    }

    override fun getName(): String = "OpenCode Terminal"

    override fun setState(state: FileEditorState) {}

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = !isDisposed.get() && !project.isDisposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.addPropertyChangeListener(listener)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.removePropertyChangeListener(listener)
    }

    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? = null

    override fun getCurrentLocation(): FileEditorLocation? = null

    override fun dispose() {
        if (isDisposed.compareAndSet(false, true)) {
            hosts?.detach(this)
            for (listener in propertyChangeSupport.propertyChangeListeners) {
                propertyChangeSupport.removePropertyChangeListener(listener)
            }
        }
    }

    override fun getFile(): VirtualFile = virtualFile

}
