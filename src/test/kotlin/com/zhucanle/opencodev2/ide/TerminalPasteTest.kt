package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.zhucanle.opencodev2.ide.terminal.TtyTerminalTextWriter
import com.zhucanle.opencodev2.ide.terminal.TerminalEngineChoice.CLASSIC
import com.zhucanle.opencodev2.ide.terminal.TerminalEngineChoice.REWORKED
import com.zhucanle.opencodev2.ide.terminal.TerminalEngineChoice.UNAVAILABLE
import com.zhucanle.opencodev2.ide.terminal.TerminalFallback
import com.zhucanle.opencodev2.ide.terminal.TerminalStatus
import com.zhucanle.opencodev2.ide.terminal.OpenCodeTerminalFileEditorProvider
import com.zhucanle.opencodev2.ide.terminal.OpenCodeTerminalVirtualFile
import com.zhucanle.opencodev2.ide.terminal.TerminalBackend
import com.zhucanle.opencodev2.ide.terminal.TerminalPreference
import com.zhucanle.opencodev2.ide.diagnostics.OpenCodeDiagnostics

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory

import com.jediterm.terminal.TtyConnector
import org.jetbrains.plugins.terminal.JBTerminalSystemSettingsProvider
import org.jetbrains.plugins.terminal.ShellTerminalWidget

import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Verifies the v2 `@`-reference injection path.
 *
 * opencode v2 removed `POST /tui/append-prompt`, so the plugin must inject `@path#Lx-y` references
 * by writing them to the terminal TTY and report whether the write landed.
 */
class TerminalPasteTest : BasePlatformTestCase() {
    fun testSplitHasIndependentHostsAndRestoresTheSessionOnClose() {
        val backend = object : TerminalBackend {
            override val status = TerminalStatus(CLASSIC, CLASSIC)
            override val component = JPanel()
            override val preferredFocusableComponent = component
            override fun launch(command: String) = Unit
            override fun installLinks(project: Project, directory: String) = true
            override fun write(text: String) = true
            var disposed = 0
            override fun dispose() { disposed++ }
        }
        val file = OpenCodeTerminalVirtualFile()
        val provider = OpenCodeTerminalFileEditorProvider()
        OpenCodeTerminalFileEditorProvider.registerWidget(file, backend, project)
        try {
            val first = provider.createEditor(project, file)
            val second = provider.createEditor(project, file)
            assertNotSame(first.component, second.component)
            second.selectNotify()
            assertTrue(SwingUtilities.isDescendingFrom(backend.component, second.component))
            val switch = first.preferredFocusedComponent as JButton
            assertTrue(SwingUtilities.isDescendingFrom(switch, first.component))
            switch.doClick(0)
            assertTrue(SwingUtilities.isDescendingFrom(backend.component, first.component))
            second.selectNotify()
            Disposer.dispose(second)
            assertSame(backend.component, first.preferredFocusedComponent)
            assertTrue(SwingUtilities.isDescendingFrom(backend.component, first.component))
            Disposer.dispose(first)
            assertNull(backend.component.parent)
            assertEquals(0, backend.disposed)
        } finally {
            OpenCodeTerminalFileEditorProvider.disposeWidget(file, project, false)
        }
        assertEquals(1, backend.disposed)
    }

    enum class Engine { CLASSIC, REWORKED }

    object Options {
        @JvmStatic fun getInstance() = this
        var terminalEngine = Engine.REWORKED
    }

    private fun runtime(options: Class<*> = Options::class.java, tabs: Class<*> = Tabs::class.java) =
        object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> = when (name) {
                "org.jetbrains.plugins.terminal.TerminalOptionsProvider" -> options
                "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager" -> tabs
                else -> super.loadClass(name)
            }
        }

    private var classicOpens = 0

    private fun open(loader: ClassLoader): TerminalBackend =
        TerminalBackend.create(project, "/work", "test", loader) {
            classicOpens++
            ShellTerminalWidget(project, JBTerminalSystemSettingsProvider(), testRootDisposable).asNewWidget()
        }.also { Disposer.register(testRootDisposable, it) }

    override fun tearDown() {
        Options.terminalEngine = Engine.REWORKED
        Tabs.current = null
        super.tearDown()
    }

    fun testImplicitReworkedPreference() {
        val loader = runtime()
        Tabs.current = Tabs()
        val backend = open(loader)
        assertEquals(REWORKED, backend.status.actual)
        assertEquals(0, classicOpens)
        Options.terminalEngine = Engine.CLASSIC
        assertEquals(TerminalStatus(CLASSIC, CLASSIC), open(loader).status)
        assertEquals(1, classicOpens)
        assertEquals(TerminalStatus(REWORKED, REWORKED), backend.status)
        assertEquals(listOf("/work", "test", "detach"), Tabs.current?.events)
    }

    fun testMissingPreferenceOrTabMethodsUseClassic() {
        assertEquals(TerminalStatus(UNAVAILABLE, CLASSIC, TerminalFallback.PREFERENCE_UNAVAILABLE),
            open(runtime(options = Tabs::class.java)).status)
        assertEquals(TerminalStatus(REWORKED, CLASSIC, TerminalFallback.API_UNAVAILABLE),
            open(runtime(tabs = Options::class.java)).status)
        assertEquals(2, classicOpens)
    }

    fun testMissingRuntimeProviderClassUsesClassic() {
        val backend = open(object : ClassLoader(null) {})
        assertEquals(TerminalStatus(UNAVAILABLE, CLASSIC, TerminalFallback.PREFERENCE_UNAVAILABLE), backend.status)
        assertEquals(1, classicOpens)
    }

    fun testFailedCreationClosesTabOnceBeforeClassicFallback() {
        val tabs = Tabs(failView = true)
        Tabs.current = tabs
        assertEquals(TerminalStatus(REWORKED, CLASSIC, TerminalFallback.CREATION_FAILED), open(runtime()).status)
        assertEquals(listOf("/work", "test", "close"), tabs.events)
        assertEquals(1, classicOpens)
    }

    fun testUnsupportedBackendSelectsClassicAndForwardsLaunchPasteAndClose() {
        val tty = FakeTtyConnector()
        val commands = mutableListOf<String>()
        var closed = false
        val backend = TerminalBackend.create(project, "/work", "test", runtime(tabs = Any::class.java)) {
            object : ShellTerminalWidget(project, JBTerminalSystemSettingsProvider(), testRootDisposable) {
                override fun executeCommand(command: String) { commands.add(command) }
                override fun getTtyConnector(): TtyConnector = tty
                override fun dispose() {
                    closed = true
                    super.dispose()
                }
            }.asNewWidget()
        }
        try {
            backend.launch("'/work/my cli' --continue")
            assertEquals(listOf("'/work/my cli' --continue"), commands)
            assertTrue(backend.write("@src/名字.kt#L2-3 "))
            assertEquals("@src/名字.kt#L2-3 ", tty.writtenText)
        } finally {
            backend.dispose()
        }
        assertTrue(closed)
    }

    fun testDiagnosticsReadsCurrentPreferenceForRunningTerminal() {
        val service = project.getService(OpenCodeService::class.java)
        Options.terminalEngine = if (TerminalPreference.current() == CLASSIC) Engine.REWORKED else Engine.CLASSIC
        Tabs.current = Tabs()
        val running = open(runtime())
        val field = OpenCodeService::class.java.getDeclaredField("terminalBackend").apply { isAccessible = true }
        val previous = field.get(service)
        try {
            field.set(service, running)
            val text = OpenCodeDiagnostics(project).snapshot().render()
            assertTrue("Configured engine: ${TerminalPreference.current()}" in text)
            assertTrue("Actual engine: ${running.status.actual}" in text)
        } finally {
            field.set(service, previous)
        }
    }

    fun testConversionFailureDisposesTheUnconvertedWidget() {
        var disposed = 0
        val raw = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(TerminalWidget::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "dispose" -> { disposed++; null }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.first()
                "toString" -> "incompatible widget"
                else -> null
            }
        } as TerminalWidget
        Options.terminalEngine = Engine.CLASSIC
        val result = runCatching { TerminalBackend.create(project, "/work", "test", runtime()) { raw } }
        assertTrue(result.isFailure)
        assertEquals(1, disposed)
    }

    /** Public contract double; the adapter still performs its real lookup, detach and send sequence. */
    class Tabs(private val failView: Boolean = false) {
        companion object {
            var current: Tabs? = null
            @JvmStatic fun getInstance(project: Project): Tabs = checkNotNull(current)
        }
        val panel = JPanel()
        val events = mutableListOf<String>()
        val content: Content = ContentFactory.getInstance().createContent(panel, "test", false)
        fun createTabBuilder() = this
        fun workingDirectory(value: String) = apply { events.add(value) }
        fun tabName(value: String) = apply { events.add(value) }
        fun requestFocus(value: Boolean) = apply { check(!value) }
        fun deferSessionStartUntilUiShown(value: Boolean) = apply { check(value) }
        fun createTab() = this
        fun detachTab(tab: Tabs) { events.add("detach") }
        fun closeTab(tab: Tabs) {
            events.add("close")
            Disposer.dispose(tab.content)
        }
        fun getView() = apply { check(!failView) }
        fun getPreferredFocusableComponent() = panel
        fun createSendTextBuilder() = this
        fun shouldExecute() = apply { events.add("execute") }
        fun useBracketedPasteMode() = apply { events.add("paste") }
        fun send(value: String) { events.add(value) }
        fun trySend(value: String): Boolean { events.add(value); return false }
    }

    fun testReworkedDetachesLaunchesAndPreservesRejectedPasteAndDisposesContent() {
        val tabs = Tabs()
        Tabs.current = tabs
        Disposer.register(tabs.content) { tabs.events.add("disposed") }
        val backend = TerminalBackend.create(project, "/work", "test", runtime()) { error("Unexpected Classic") }
        try {
            assertSame(tabs.panel, backend.component)
            assertFalse(backend.installLinks(project, "/work"))
            backend.launch("opencode --continue")
            assertFalse(backend.write("@a.kt "))
        } finally {
            backend.dispose()
        }
        assertEquals(listOf("/work", "test", "detach", "execute", "opencode --continue", "paste", "@a.kt ", "disposed"),
            tabs.events)
    }

    /** Fake TTY that records every byte the plugin writes to the terminal. */
    private class FakeTtyConnector : TtyConnector {
        private val writtenBytes = ByteArrayOutputStream()

        val writtenText: String
            get() = writtenBytes.toString(Charsets.UTF_8.name())

        override fun read(buf: CharArray, offset: Int, length: Int): Int = -1

        override fun write(bytes: ByteArray) {
            writtenBytes.write(bytes)
        }

        override fun write(str: String) {
            writtenBytes.write(str.toByteArray(Charsets.UTF_8))
        }

        override fun isConnected(): Boolean = true

        override fun waitFor(): Int = 0

        override fun ready(): Boolean = true

        override fun getName(): String = "fake-tty"

        override fun close() {}
    }

    /** TTY that rejects writes, standing in for a terminal that died mid-write. */
    private class FailingTtyConnector : TtyConnector {
        override fun read(buf: CharArray, offset: Int, length: Int): Int = -1

        override fun write(bytes: ByteArray) {
            throw java.io.IOException("tty closed")
        }

        override fun write(str: String) {
            throw java.io.IOException("tty closed")
        }

        override fun isConnected(): Boolean = false

        override fun waitFor(): Int = 0

        override fun ready(): Boolean = false

        override fun getName(): String = "failing-tty"

        override fun close() {}
    }

    fun testPasteWritesReferenceVerbatimToTerminalTty() {
        val tty = FakeTtyConnector()
        val service = OpenCodeService(project, ConnectionAdapters(writer = { TtyTerminalTextWriter(tty) }))

        assertTrue("paste must report success once the TTY accepted the text", service.pasteToTerminal("@a.kt "))

        assertEquals("@a.kt ", tty.writtenText)
    }

    fun testPastePreservesEditorSelectionReference() {
        val tty = FakeTtyConnector()
        val service = OpenCodeService(project, ConnectionAdapters(writer = { TtyTerminalTextWriter(tty) }))

        assertTrue(service.pasteToTerminal("@src/A.kt#L3-9 "))

        assertEquals("@src/A.kt#L3-9 ", tty.writtenText)
    }

    fun testPasteReturnsFalseWithoutTerminal() {
        val service = OpenCodeService(project)

        assertFalse("paste without a live terminal must fail so the caller can retry", service.pasteToTerminal("@a.kt "))
    }

    fun testPasteReturnsFalseForBlankText() {
        val tty = FakeTtyConnector()
        val service = OpenCodeService(project, ConnectionAdapters(writer = { TtyTerminalTextWriter(tty) }))

        assertFalse(service.pasteToTerminal("   "))
        assertEquals("", tty.writtenText)
    }

    fun testWriterReturnsFalseWhenConnectorIsMissing() {
        assertFalse(TtyTerminalTextWriter(null).write("@a.kt "))
    }

    fun testWriterSwallowsTtyFailures() {
        assertFalse(TtyTerminalTextWriter(FailingTtyConnector()).write("@a.kt "))
    }
}
