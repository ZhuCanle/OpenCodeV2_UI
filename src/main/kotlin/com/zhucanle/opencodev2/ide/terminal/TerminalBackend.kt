package com.zhucanle.opencodev2.ide.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.intellij.util.concurrency.AppExecutorUtil

import org.jetbrains.plugins.terminal.ShellTerminalWidget
import org.jetbrains.plugins.terminal.TerminalToolWindowManager

import java.util.concurrent.TimeUnit
import javax.swing.JComponent

/** Owned by the terminal file, not an individual editor (moves recreate the editor). */
internal interface TerminalBackend : TerminalTextWriter, Disposable {
    val component: JComponent
    val preferredFocusableComponent: JComponent?
    fun launch(command: String)
    fun installLinks(project: Project, directory: String): Boolean

    companion object {
        private val logger = Logger.getInstance(TerminalBackend::class.java)

        fun create(
            project: Project, directory: String, title: String,
            experimental: Boolean = java.lang.Boolean.getBoolean("opencode.experimental.reworked"),
            createWidget: () -> TerminalWidget = {
                TerminalToolWindowManager.getInstance(project).createShellWidget(directory, title, true, true)
            }
        ): TerminalBackend {
            val backend = (if (experimental) ReworkedTerminal.tryCreate(project, directory, title) else null)
                ?: classic(createWidget())
            try {
                if (!backend.installLinks(project, directory)) {
                    logger.info("Experimental Reworked terminal: OpenCode file links are unavailable")
                }
                return backend
            } catch (error: Throwable) {
                backend.dispose()
                throw error
            }
        }

        private fun classic(widget: TerminalWidget): TerminalBackend = try {
            ClassicTerminal(ShellTerminalWidget.toShellJediTermWidgetOrThrow(widget))
        } catch (error: Throwable) {
            Disposer.dispose(widget)
            throw error
        }
    }
}

private class ClassicTerminal(private val widget: ShellTerminalWidget) : TerminalBackend {
    override val component get() = widget.component
    override val preferredFocusableComponent get() = widget.preferredFocusableComponent
    override fun launch(command: String) = widget.executeCommand(command)
    override fun write(text: String) = TtyTerminalTextWriter(widget.ttyConnector).write(text)

    override fun installLinks(project: Project, directory: String): Boolean {
        OpenCodeTerminalLinkFilter.install(project, widget, directory)
        return true
    }

    override fun dispose() {
        try {
            widget.processTtyConnector?.process?.takeIf { it.isAlive }?.let { process ->
                process.destroy()
                AppExecutorUtil.getAppExecutorService().execute {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
                }
            }
        } finally {
            widget.dispose()
        }
    }
}
