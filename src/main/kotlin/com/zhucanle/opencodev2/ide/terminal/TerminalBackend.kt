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
    val status: TerminalStatus
    val component: JComponent
    val preferredFocusableComponent: JComponent?
    fun launch(command: String)
    fun installLinks(project: Project, directory: String): Boolean

    companion object {
        private val logger = Logger.getInstance(TerminalBackend::class.java)

        fun create(
            project: Project, directory: String, title: String,
            loader: ClassLoader = TerminalBackend::class.java.classLoader,
            createWidget: () -> TerminalWidget = {
                TerminalToolWindowManager.getInstance(project).createShellWidget(directory, title, true, true)
            }
        ): TerminalBackend {
            val configured = TerminalPreference.current(loader)
            fun openClassic(reason: TerminalFallback? = null) =
                classic(createWidget(), TerminalStatus(configured, TerminalEngineChoice.CLASSIC, reason))

            val backend = when (configured) {
                TerminalEngineChoice.CLASSIC -> openClassic()
                TerminalEngineChoice.UNAVAILABLE -> openClassic(TerminalFallback.PREFERENCE_UNAVAILABLE)
                TerminalEngineChoice.REWORKED -> ReworkedTerminal.create(project, directory, title, loader, ::openClassic)
            }
            backend.status.fallback?.let { logger.info("Using Classic terminal: $it") }
            try {
                if (!backend.installLinks(project, directory)) {
                    logger.info("Reworked terminal: OpenCode file links are unavailable")
                }
                return backend
            } catch (error: Throwable) {
                backend.dispose()
                throw error
            }
        }

        private fun classic(widget: TerminalWidget, status: TerminalStatus): TerminalBackend = try {
            ClassicTerminal(ShellTerminalWidget.toShellJediTermWidgetOrThrow(widget), status)
        } catch (error: Throwable) {
            Disposer.dispose(widget)
            throw error
        }
    }
}

private class ClassicTerminal(
    private val widget: ShellTerminalWidget,
    override val status: TerminalStatus
) : TerminalBackend {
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
