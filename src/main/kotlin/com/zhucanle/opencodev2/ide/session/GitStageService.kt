package com.zhucanle.opencodev2.ide.session

import com.zhucanle.opencodev2.ide.util.PathUtil

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class GitStageService(private val validate: () -> StageResult) {
    fun stage(root: File, relative: String): StageResult {
        return try {
            val target = PathUtil.checkedPath(listOf(root.path), relative) ?: return StageResult.UNSAFE
            val name = PathUtil.toSystemIndependentPath(root.toPath().toRealPath().relativize(target).toString())
            if (name != relative) return StageResult.UNSAFE
            val exists = target.toFile().exists()
            val initial = validate()
            if (initial != StageResult.SUCCESS) return initial
            // A literal add can remove an indexed ancestor or an entire subtree. Inspect both directions.
            val index = git(root, "ls-files", "-t", "-z", "--", name.substringBefore('/')) {
                hasSafeIndex(it, name, exists)
            }
            if (index != StageResult.SUCCESS) return index
            if (PathUtil.checkedPath(listOf(root.path), name) != target) return StageResult.UNSAFE
            if (target.toFile().exists() != exists) return StageResult.CHANGED
            val checked = validate()
            if (checked != StageResult.SUCCESS) return checked
            git(root, "add", "--", name)
        } catch (_: IOException) {
            StageResult.UNKNOWN
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            StageResult.UNKNOWN
        }
    }

    // Retain only the two-byte status, target name and one separator per NUL-delimited record.
    private fun hasSafeIndex(input: InputStream, name: String, exists: Boolean): Boolean {
        val target = name.toByteArray()
        val prefix = ByteArray(target.size + 3)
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
                val length = size - 2
                val common = minOf(length, target.size)
                if (length <= 0 || prefix[1] != ' '.code.toByte()) {
                    conflict = true
                } else if (java.util.Arrays.equals(prefix, 2, 2 + common, target, 0, common)) {
                    when {
                        length == target.size -> {
                            // H is an ordinary cached file. Refuse even a single unmerged stage.
                            if (exact || prefix[0] != 'H'.code.toByte()) conflict = true
                            exact = true
                        }
                        length < target.size && target[length] == '/'.code.toByte() -> conflict = true
                        length > target.size && prefix[2 + target.size] == '/'.code.toByte() -> conflict = true
                    }
                }
                size = 0
            }
        }
        return size == 0 && !conflict && (exists || exact)
    }

    private fun git(root: File, vararg args: String, inspect: ((InputStream) -> Boolean)? = null): StageResult {
        val builder = ProcessBuilder("git", "--literal-pathspecs", *args)
            .directory(root)
        if (inspect == null) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeAll(setOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"))
        builder.environment()["LC_ALL"] = "C"
        builder.environment()["LANGUAGE"] = "C"
        val process = builder.start()
        try {
            process.outputStream.close()
            val errors = FutureTask { classify(process.errorStream) }.also { Thread.startVirtualThread(it) }
            val reader = inspect?.let { check ->
                FutureTask { check(process.inputStream) }.also { Thread.startVirtualThread(it) }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) return StageResult.TIMEOUT
            val failure = errors.get(1, TimeUnit.SECONDS)
            if (process.exitValue() != 0) return failure
            return if (reader?.get(1, TimeUnit.SECONDS) == false) StageResult.INDEX_CONFLICT else StageResult.SUCCESS
        } catch (_: ExecutionException) {
            return StageResult.UNKNOWN
        } catch (_: TimeoutException) {
            return StageResult.TIMEOUT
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
            process.errorStream.close()
        }
    }

    private fun classify(stderr: InputStream): StageResult {
        val prefix = stderr.readNBytes(DEFAULT_BUFFER_SIZE).toString(Charsets.UTF_8)
        stderr.transferTo(java.io.OutputStream.nullOutputStream())
        return when {
            "fatal: not a git repository" in prefix -> StageResult.NO_REPOSITORY
            "The following paths are ignored by one of your .gitignore files:" in prefix -> StageResult.IGNORED
            "index.lock" in prefix && "File exists" in prefix -> StageResult.LOCKED
            else -> StageResult.UNKNOWN
        }
    }
}
