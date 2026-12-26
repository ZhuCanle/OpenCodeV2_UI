package com.zhucanle.opencodev2.ide.terminal

import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.content.Content

import javax.swing.JComponent

/** Only public experimental interfaces. No symbolic references to post-242 terminal types. */
internal class ReworkedTerminal private constructor(
    private val api: Api,
    private val content: Content,
    private val view: Any,
    override val component: JComponent,
    override val preferredFocusableComponent: JComponent
) : TerminalBackend {
    override val status = TerminalStatus(TerminalEngineChoice.REWORKED, TerminalEngineChoice.REWORKED)

    override fun launch(command: String) {
        val builder = api.newSender.invoke(view)
        api.send.invoke(api.execute.invoke(builder), command)
    }

    override fun write(text: String): Boolean = try {
        val builder = api.newSender.invoke(view)
        api.trySend.invoke(api.paste.invoke(builder), text) == true
    } catch (_: ReflectiveOperationException) {
        false
    }

    // The public view has no per-instance equivalent of the Classic link filter.
    override fun installLinks(project: Project, directory: String) = false

    override fun dispose() = Disposer.dispose(content)

    /** Resolve the entire contract before creating a tab, including the cleanup paths. */
    private class Api(loader: ClassLoader) {
        private val manager = loader.loadClass("com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager")
        val instance = manager.getMethod("getInstance", Project::class.java)
        val newTab = manager.getMethod("createTabBuilder")
        private val builder = newTab.returnType
        val directory = builder.getMethod("workingDirectory", String::class.java)
        val name = builder.getMethod("tabName", String::class.java)
        val focus = builder.getMethod("requestFocus", Boolean::class.java)
        val defer = builder.getMethod("deferSessionStartUntilUiShown", Boolean::class.java)
        val create = builder.getMethod("createTab")
        val close = manager.getMethod("closeTab", create.returnType)
        val detach = manager.getMethod("detachTab", create.returnType)
        val content = create.returnType.getMethod("getContent")
        val view = create.returnType.getMethod("getView")
        val preferred = view.returnType.getMethod("getPreferredFocusableComponent")
        val newSender = view.returnType.getMethod("createSendTextBuilder")
        val execute = newSender.returnType.getMethod("shouldExecute")
        val paste = newSender.returnType.getMethod("useBracketedPasteMode")
        val send = newSender.returnType.getMethod("send", String::class.java)
        val trySend = newSender.returnType.getMethod("trySend", String::class.java)

        init {
            require(trySend.returnType == Boolean::class.java && content.returnType == Content::class.java)
        }

        fun open(project: Project, wd: String, title: String): ReworkedTerminal {
            val tabs = instance.invoke(null, project)
            val named = name.invoke(directory.invoke(newTab.invoke(tabs), wd), title)
            val existingEditors = EditorFactory.getInstance().allEditors.toSet()
            val tab = create.invoke(defer.invoke(focus.invoke(named, false), true))
            var attached = true
            try {
                val ui = content.invoke(tab) as Content
                val terminal = view.invoke(tab)
                val backend = ReworkedTerminal(this, ui, terminal, ui.component, preferred.invoke(terminal) as JComponent)
                // The alternate buffer editor is detached until a full-screen program starts.
                for (editor in EditorFactory.getInstance().allEditors) {
                    if (editor !in existingEditors) TerminalComposition.install(editor, backend.component, ui)
                }
                detach.invoke(tabs, tab)
                attached = false
                return backend
            } finally {
                if (attached) close.invoke(tabs, tab)
            }
        }
    }

    companion object {
        fun create(
            project: Project, wd: String, title: String, loader: ClassLoader,
            fallback: (TerminalFallback) -> TerminalBackend
        ): TerminalBackend {
            var reason = TerminalFallback.API_UNAVAILABLE
            return try {
                val api = Api(loader)
                reason = TerminalFallback.CREATION_FAILED
                api.open(project, wd, title)
            } catch (error: Throwable) {
                if (error !is Exception && error !is LinkageError) throw error
                fallback(reason)
            }
        }
    }
}
