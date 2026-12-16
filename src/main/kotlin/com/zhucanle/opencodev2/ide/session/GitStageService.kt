package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.util.PathUtil

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class GitStageService {
    fun stage(root: File, relative: String): Boolean {
        return try {
            val target = PathUtil.checkedPath(listOf(root.path), relative) ?: return false
            val name = PathUtil.toSystemIndependentPath(root.toPath().toRealPath().relativize(target).toString())
            if (name != relative) return false
            // Even a literal pathspec can match an entire deleted directory. Require one exact index entry.
            if (!target.toFile().exists()) {
                val expected = "$name\u0000".toByteArray()
                if (!git(root, "ls-files", "-z", "--", name, expected = expected)) return false
                if (PathUtil.checkedPath(listOf(root.path), name) != target || target.toFile().exists()) return false
            }
            git(root, "add", "--", name)
        } catch (_: IOException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun git(root: File, vararg args: String, expected: ByteArray? = null): Boolean {
        val builder = ProcessBuilder("git", "--literal-pathspecs", *args)
            .directory(root)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        if (expected == null) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeAll(setOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"))
        val process = builder.start()
        try {
            process.outputStream.close()
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) return false
            return expected == null || process.inputStream.readNBytes(expected.size + 1).contentEquals(expected)
        } finally {
            if (process.isAlive) {
                val children = process.descendants().toList()
                // Give Git a chance to release its own index lock before forcing termination.
                process.destroy()
                children.asReversed().forEach { it.destroyForcibly() }
                try {
                    process.waitFor(500, TimeUnit.MILLISECONDS)
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
            process.inputStream.close()
        }
    }
}
