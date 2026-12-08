package com.zhucanle.opencodev2.ide.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `directory` parameter of the OpenCode HTTP/SSE API is interpreted by the *server*, which may
 * run in a container or on another operating system (docker on Windows, remote hosts). The path
 * must therefore never follow the IDE host's separator convention: a POSIX container path that is
 * rewritten to `\workspace` cannot be resolved by the server.
 */
class PathUtilServerPathTest {

    private fun <T> withWindowsHost(body: () -> T): T {
        val original = System.getProperty("os.name")
        System.setProperty("os.name", "Windows 11")
        try {
            return body()
        } finally {
            System.setProperty("os.name", original)
        }
    }

    @Test
    fun windowsHostKeepsPosixServerPathsUnchanged() {
        val converted = withWindowsHost { PathUtil.toOpenCodeServerPath("/workspace/mos") }
        assertEquals("server paths keep forward slashes regardless of the IDE host", "/workspace/mos", converted)
    }

    @Test
    fun windowsHostUsesForwardSlashesForWindowsStyleInput() {
        val converted = withWindowsHost { PathUtil.toOpenCodeServerPath("C:\\Users\\dev\\mos") }
        assertEquals("C:/Users/dev/mos", converted)
    }

    @Test
    fun posixHostKeepsPosixServerPathsUnchanged() {
        assertEquals("/workspace/mos", PathUtil.toOpenCodeServerPath("/workspace/mos"))
    }
}
