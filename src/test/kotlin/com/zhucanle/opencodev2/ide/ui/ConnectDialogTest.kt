package com.zhucanle.opencodev2.ide.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.impl.LaterInvocator
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JComponent
import javax.swing.JRadioButton

/**
 * Smoke test for [OpenCodeConnectDialog].
 *
 * A fresh dialog must open in "Local service" mode, and constructing it must build the whole center
 * panel without exceptions. This also guards the local-first entry point: the dialog used to scan
 * for a free port before it opened, which is exactly the kind of blocking work that breaks here.
 */
class ConnectDialogTest : BasePlatformTestCase() {
    fun testSavedPasswordArrivesDuringFirstRemoteModal() = withSavedMode("remote") {
        val props = PropertiesComponent.getInstance()
        val key = "opencode.remoteAddress"
        val previous = props.getValue(key)
        val address = "modal-${java.util.UUID.randomUUID()}.example:4096"
        val attributes = CredentialAttributes("OpenCodeV2/serverPassword/$address")
        fun store(value: String?) {
            ApplicationManager.getApplication().executeOnPooledThread(Runnable {
                PasswordSafe.instance.setPassword(attributes, value)
            }).get(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            props.setValue(key, address)
            store("modal-fixture")
            val dialog = OpenCodeConnectDialog(project)
            val panel = dialog.contentPane ?: invoke(dialog, "createCenterPanel") as JComponent
            // Headless DialogWrapper has no native peer. Enter the IDE modal loop after
            // construction, as showAndGet does, without rebuilding the panel or toggling mode.
            LaterInvocator.enterModal(dialog)
            try {
                val field = panel.descendants().filterIsInstance<javax.swing.JPasswordField>().single()
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
                while (field.password.isEmpty() && System.nanoTime() < deadline) {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    Thread.sleep(10)
                }
                assertTrue("Saved password must arrive before closing", field.password.concatToString() == "modal-fixture")
            } finally {
                LaterInvocator.leaveModal(dialog)
                Disposer.dispose(dialog.disposable)
            }
        } finally {
            props.setValue(key, previous)
            store(null)
        }
    }

    fun testCredentialMigrationOnlyMatchesKnownEndpointAndKeepsPasswordsSeparate() {
        val data = mutableMapOf("OpenCodeV2/serverPassword" to "old")
        val store = EndpointPasswords({ data[it] }, { key, value ->
            if (value == null) data.remove(key) else data[key] = value
        })
        assertNull(store.load("two:42", "one:42", null))
        assertNull(store.load("one:43", "one:42", null))
        assertNull(store.load("one:42", null, null))
        assertEquals("old", store.load("one:42", "one:42", null))
        assertFalse(data.containsKey("OpenCodeV2/serverPassword"))
        store.save("two:42", "second")
        assertEquals("second", store.load("two:42", null, null))
        assertEquals("old", store.load("one:42", null, null))
    }

    fun testChangingAddressClearsTypedPassword() {
        val dialog = OpenCodeConnectDialog(project)
        try {
            val panel = invoke(dialog, "createCenterPanel") as JComponent
            radio(panel, "Remote server").isSelected = true
            val fields = panel.descendants()
            val address = fields.filterIsInstance<com.intellij.ui.components.JBTextField>().first()
            val password = fields.filterIsInstance<javax.swing.JPasswordField>().first()
            address.text = "one.example:1234"
            password.text = "first"
            address.text = "two.example:1234"
            assertEquals(0, password.password.size)
        } finally {
            Disposer.dispose(dialog.disposable)
        }
    }

    fun testProjectPathOverridesGlobalAndMissingLocalDirectoryIsRejected() {
        val key = "opencode.customBasePath"
        val local = PropertiesComponent.getInstance(project)
        val otherProject = com.intellij.openapi.project.ProjectManager.getInstance().defaultProject
        val other = PropertiesComponent.getInstance(otherProject)
        val global = PropertiesComponent.getInstance()
        val previous = global.getValue(key)
        val previousLocal = local.getValue(key)
        val previousOther = other.getValue(key)
        global.setValue(key, "/other-project")
        local.setValue(key, "/missing-opencode-directory")
        other.setValue(key, "/second-project")
        val dialog = OpenCodeConnectDialog(project)
        try {
            val panel = invoke(dialog, "createCenterPanel") as JComponent
            val path = panel.descendants().filterIsInstance<javax.swing.JComboBox<*>>().first()
            assertEquals("/missing-opencode-directory", path.editor.item)
            assertFalse(OpenCodeConnectDialog.isLocalDirectory(path.editor.item.toString()))
            assertTrue(OpenCodeConnectDialog.isLocalDirectory(System.getProperty("java.io.tmpdir")))
            val second = OpenCodeConnectDialog(otherProject)
            try {
                val secondPanel = invoke(second, "createCenterPanel") as JComponent
                val secondPath = secondPanel.descendants().filterIsInstance<javax.swing.JComboBox<*>>().first()
                assertEquals("/second-project", secondPath.editor.item)
            } finally {
                Disposer.dispose(second.disposable)
            }
        } finally {
            local.setValue(key, previousLocal)
            other.setValue(key, previousOther)
            global.setValue(key, previous)
            Disposer.dispose(dialog.disposable)
        }
    }

    fun testDialogOpensInLocalMode() {
        ApplicationManager.getApplication().invokeAndWait {
            val dialog = OpenCodeConnectDialog(project)
            try {
                assertTrue("A fresh dialog must default to the local service", dialog.local)
            } finally {
                Disposer.dispose(dialog.disposable)
            }
        }
    }

    /** The mode lives in the application-level options, so a new dialog must reopen in it. */
    fun testSavedRemoteModeIsRestored() {
        withSavedMode("remote") {
            ApplicationManager.getApplication().invokeAndWait {
                val dialog = OpenCodeConnectDialog(project)
                try {
                    assertTrue(
                        "A saved remote choice must be restored",
                        radio(dialog, "Remote server").isSelected
                    )
                    assertFalse(
                        "The two modes are exclusive",
                        radio(dialog, "Local service").isSelected
                    )
                } finally {
                    Disposer.dispose(dialog.disposable)
                }
            }
        }
    }

    /** Pressing Connect persists the current choice, not the mode the dialog opened in. */
    fun testConnectSavesTheChosenMode() {
        withSavedMode("local") {
            ApplicationManager.getApplication().invokeAndWait {
                val dialog = OpenCodeConnectDialog(project)
                try {
                    radio(dialog, "Remote server").isSelected = true
                    pressConnect(dialog)
                } finally {
                    Disposer.dispose(dialog.disposable)
                }
            }
            assertEquals("remote", PropertiesComponent.getInstance().getValue(MODE_KEY))
        }
    }

    /**
     * The address and password rows must give their space back in local mode.
     *
     * The window itself is sized by `pack()` and is not part of a headless test, but the layout it
     * measures is: a dialog that only ever grows is either keeping the rows or measuring them in.
     */
    fun testSwitchingBackToLocalReclaimsTheRemoteRows() {
        ApplicationManager.getApplication().invokeAndWait {
            val dialog = OpenCodeConnectDialog(project)
            try {
                val panel = invoke(dialog, "createCenterPanel") as JComponent
                val localHeight = panel.preferredSize.height
                radio(panel, "Remote server").doClick()
                val remoteHeight = panel.preferredSize.height
                radio(panel, "Local service").doClick()
                assertTrue(
                    "Remote mode must add the address and password rows",
                    remoteHeight > localHeight
                )
                assertEquals(
                    "Switching back to a local session must collapse the remote rows",
                    localHeight,
                    panel.preferredSize.height
                )
            } finally {
                Disposer.dispose(dialog.disposable)
            }
        }
    }

    /** Runs [body] with the saved mode set to [mode], then restores the option. */
    private fun withSavedMode(mode: String, body: () -> Unit) {
        val props = PropertiesComponent.getInstance()
        val previous = props.getValue(MODE_KEY)
        props.setValue(MODE_KEY, mode)
        try {
            body()
        } finally {
            if (previous == null) props.unsetValue(MODE_KEY) else props.setValue(MODE_KEY, previous)
        }
    }

    private fun radio(dialog: OpenCodeConnectDialog, text: String): JRadioButton =
        radio(invoke(dialog, "createCenterPanel") as JComponent, text)

    private fun radio(root: Component, text: String): JRadioButton =
        root.descendants().filterIsInstance<JRadioButton>().first { it.text == text }

    /** Presses Connect. */
    private fun pressConnect(dialog: OpenCodeConnectDialog) {
        invoke(dialog, "doOKAction")
    }

    /**
     * Calls a protected [DialogWrapper] hook. The dialog is built lazily, so the tests have to ask
     * for the panel (and press Connect) the same way the framework does; reflecting the two hooks is
     * cheaper than a test-only seam in the production dialog.
     */
    private fun invoke(dialog: OpenCodeConnectDialog, name: String): Any? {
        val method = OpenCodeConnectDialog::class.java.getDeclaredMethod(name)
        method.isAccessible = true
        return method.invoke(dialog)
    }

    private fun Component.descendants(): List<Component> =
        listOf(this) + ((this as? Container)?.components?.flatMap { it.descendants() } ?: emptyList())

    private companion object {
        /** The same key as `OpenCodeConnectDialog.PROP_CONNECTION_MODE`, which is private there. */
        const val MODE_KEY = "opencode.connectionMode"
    }
}
