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
    @Test
    fun serviceFileUnifiesDotSegmentsWithoutInterpretingLiteralNames() {
        val local = WorkspacePaths("/repo")
        val mapped = WorkspacePaths("/repo", "/srv/repo")
        val posixOnly = listOf("\"x\"", "a#1:[x]")
        for (name in listOf("a.txt", " file.txt ", ".hidden", "a#1[x]") + posixOnly) {
            val expectedLocal = if (java.io.File.separatorChar == '\\' && name in posixOnly) null else name
            assertEquals(expectedLocal, local.serviceFile("./$name"))
            assertEquals(expectedLocal, local.serviceFile("/repo/./$name"))
            assertEquals(name, mapped.serviceFile("/srv/repo/./$name"))
            assertEquals("dir/$name", mapped.serviceFile("./dir/./$name"))
        }
        assertEquals(null, mapped.serviceFile("./../escape"))
        assertEquals(null, mapped.serviceFile("./C:/escape"))
        assertEquals("a.txt", WorkspacePaths("D:/repo").serviceFile("D:\\repo\\.\\a.txt"))
    }

    @Test
    fun literalPosixBackslashCannotClaimAnotherFile() {
        val paths = WorkspacePaths("D:/repo", "/srv/repo")
        assertEquals(null, paths.serviceFile("a\\b.kt"))
        assertEquals(null, paths.serviceFile("/srv/repo/a\\b.kt"))
        assertEquals(false, WorkspacePaths.absolute("/srv/a\\b"))
        assertEquals(false, WorkspacePaths.sameServiceDirectory("/srv/a\\b", "/srv/a/b"))
        assertEquals("a/b.kt", WorkspacePaths("/repo", "C:/repo").serviceFile("C:\\repo\\a\\b.kt"))
    }
    @Test
    fun explicitMappingOnlyAcceptsDescendants() {
        val paths = WorkspacePaths("D:\\中文 A&B", "/srv/repo")
        assertEquals("src/Test.kt", paths.serviceFile("/srv/repo/src/Test.kt"))
        assertEquals(null, paths.serviceFile("/srv/repo2/Test.kt"))
        assertEquals(null, paths.serviceFile("/srv/repo/../other/Test.kt"))
        assertEquals(null, paths.serviceFile("D:/中文 A&B/foo"))
        assertEquals("/mnt/d/中文 A&B", paths.terminalRoot(OpenCodeCommand.Shell.WSL))
        assertEquals("D:/中文 A&B/src/a", paths.localLink("/mnt/d/中文 A&B/src/a"))
        assertEquals("D:/中文 A&B/src/a", paths.localLink("/cygdrive/d/中文 A&B/src/a"))
        assertEquals("D:/中文 A&B/src/a", paths.localLink("/d/中文 A&B/src/a"))
        for (root in listOf("//wsl.localhost/Ubuntu/home/u", "\\\\wsl$\\Ubuntu\\home\\u", "//server/share")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                WorkspacePaths(root).terminalRoot(OpenCodeCommand.Shell.WSL)
            }
        }
    }

    @Test
    fun localSseAllowsAliasesButRemoteSseDoesNotUseHostFilesystem() {
        val real = java.nio.file.Files.createTempDirectory("service-path")
        try {
            val alias = real.resolve("sub/..").toString()
            assertEquals(true, WorkspacePaths.sameServiceDirectory(alias, real.toString(), true))
            assertEquals(false, WorkspacePaths.sameServiceDirectory(alias, real.toString(), false))
        } finally {
            java.nio.file.Files.delete(real)
        }
    }
    @Test
    fun serviceNamespaceDeterminesCase() {
        fun matches(root: String, location: String) =
            com.zhucanle.opencodev2.ide.api.SseEventListener.isScopedTo(
                """{"location":{"directory":"$location"}}""", root)
        assertEquals(true, matches("C:\\work", "c:/WORK/"))
        assertEquals(true, matches("\\\\server\\share", "//SERVER/share"))
        withWindowsHost { assertEquals(false, matches("/workspace", "/Workspace")) }
    }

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
