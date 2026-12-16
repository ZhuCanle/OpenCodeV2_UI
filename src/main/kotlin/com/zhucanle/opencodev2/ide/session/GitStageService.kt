package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.util.PathUtil

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class GitStageService(private val stillCurrent: () -> Boolean = { true }) {
    fun stage(root: File, relative: String): Boolean {
        return try {
            val target = PathUtil.checkedPath(listOf(root.path), relative) ?: return false
            val name = PathUtil.toSystemIndependentPath(root.toPath().toRealPath().relativize(target).toString())
            if (name != relative) return false
            val exists = target.toFile().exists()
            // A literal add can remove an indexed ancestor or an entire subtree. Inspect both directions.
            val safe = git(root, "ls-files", "-z", "--", name.substringBefore('/')) {
                hasSafeIndex(it, name, exists)
            }
            if (!safe || PathUtil.checkedPath(listOf(root.path), name) != target ||
                target.toFile().exists() != exists || !stillCurrent()) return false
            git(root, "add", "--", name)
        } catch (_: IOException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    // Drain every NUL-delimited record, retaining at most the target name and one separator.
    private fun hasSafeIndex(input: InputStream, name: String, exists: Boolean): Boolean {
        val target = name.toByteArray()
        val prefix = ByteArray(target.size + 1)
        var size = 0
        var exact = false
        var conflict = false
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            for (i in 0 until count) {
                if (buffer[i] != 0.toByte()) {
                    if (size < prefix.size) prefix[size++] = buffer[i]
                    continue
                }
                val common = minOf(size, target.size)
                if (java.util.Arrays.equals(prefix, 0, common, target, 0, common)) {
                    when {
                        size == target.size -> {
                            if (exact) conflict = true
                            exact = true
                        }
                        size < target.size && target[size] == '/'.code.toByte() -> conflict = true
                        size > target.size && prefix[target.size] == '/'.code.toByte() -> conflict = true
                    }
                }
                size = 0
            }
        }
        return size == 0 && !conflict && (exists || exact)
    }

    private fun git(root: File, vararg args: String, inspect: ((InputStream) -> Boolean)? = null): Boolean {
        val builder = ProcessBuilder("git", "--literal-pathspecs", *args)
            .directory(root)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        if (inspect == null) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeAll(setOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"))
        val process = builder.start()
        try {
            process.outputStream.close()
            val reader = inspect?.let { check ->
                FutureTask { check(process.inputStream) }.also { Thread.startVirtualThread(it) }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) return false
            return reader?.get(1, TimeUnit.SECONDS) ?: true
        } catch (_: ExecutionException) {
            return false
        } catch (_: TimeoutException) {
            return false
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
