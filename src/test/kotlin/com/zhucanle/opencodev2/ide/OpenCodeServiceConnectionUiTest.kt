package com.zhucanle.opencodev2.ide

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.zhucanle.opencodev2.ide.connection.ConnectionManager
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import org.junit.Assert.assertEquals

/**
 * Pins which UI a connection opens, the decision behind [OpenCodeService.startLocalSession].
 *
 * Regression: a web-mode connection used to create the terminal TUI before the web tab, so every
 * web session left a second, unused terminal tab behind (and the launch shortcut focused that
 * terminal instead of the web tab). The terminal is only a fallback for the case where the web tab
 * cannot be opened at all.
 */
class OpenCodeServiceConnectionUiTest {

    @Test
    fun switchingToRemoteWebDropsQueuedDiscoveryPasteAndCloseCallbacks() {
        val ui = ArrayDeque<Runnable>()
        val jobs = ArrayDeque<Runnable>()
        val manager = ConnectionManager(ConnectionAdapters(ui = ui::addLast, schedule = { _, task ->
            jobs.addLast(task)
        })) { false }
        val effects = mutableListOf<String>()
        val local = manager.begin(local = true, web = false, directory = "/local")
        manager.worker(local) {
            manager.ui(local) { effects.add("discovered") }
        }
        jobs.removeFirst().run()
        manager.worker(local, 100) { effects.add("pasted") }
        manager.ui(local) { effects.add("closed") }
        val endpoint = ServiceEndpoint("remote", 42, "secret")
        val remote = manager.begin(false, true, "/remote", endpoint)
        jobs.removeFirst().run()
        ui.forEach { it.run() }
        ui.clear()
        assertTrue(effects.isEmpty())
        val restored = manager.restart(remote)
        assertEquals(endpoint, restored.endpoint)
        assertEquals("/remote", restored.directory)
        assertTrue(restored.web && !restored.local)
        manager.ui(restored) { effects.add("opened") }
        manager.worker(restored) { effects.add("reconnected") }
        manager.dispose()
        jobs.removeFirst().run()
        ui.removeFirst().run()
        assertTrue(effects.isEmpty())
    }

    @Test
    fun webModeDoesNotOpenTheTerminal() {
        assertFalse(OpenCodeService.opensTerminalTui(web = true, webTabOpened = true))
    }

    @Test
    fun webModeFallsBackToTheTerminalWhenTheTabCannotOpen() {
        assertTrue(OpenCodeService.opensTerminalTui(web = true, webTabOpened = false))
    }

    @Test
    fun terminalModeOpensTheTerminal() {
        assertTrue(OpenCodeService.opensTerminalTui(web = false, webTabOpened = false))
    }
}
