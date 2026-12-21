package com.zhucanle.opencodev2.ide.session

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

internal sealed interface FileState {
    data object Absent : FileState
    data object Unknown : FileState
    data class Text(val content: String) : FileState
}

internal data class CacheStats(val count: Int, val estimatedBytes: Long, val limitBytes: Long)

/** A project-local fallback. Published turn snapshots retain their own immutable view. */
internal class FileSnapshotStore {
    private val contents = LinkedHashMap<String, String>()
    private var weight = 0L

    // Charge UTF-16 storage and a per-entry allowance, including for empty files.
    private fun cost(path: String, text: String) = 128L + 2L * (path.length + text.length)

    @Synchronized
    fun update(path: String, state: FileState) {
        contents.remove(path)?.let { weight -= cost(path, it) }
        if (state !is FileState.Text) return
        contents[path] = state.content
        weight += cost(path, state.content)
        val iterator = contents.iterator()
        while (weight > MAX_CACHE_WEIGHT) {
            val (key, value) = iterator.next()
            weight -= cost(key, value)
            iterator.remove()
        }
    }

    @Synchronized
    fun invalidateMatching(matches: (String) -> Boolean) {
        contents.entries.removeIf { (path, text) ->
            if (!matches(path)) return@removeIf false
            weight -= cost(path, text)
            true
        }
    }

    @Synchronized
    fun snapshot(): Map<String, String> = contents.toMap()

    @Synchronized
    fun stats() = CacheStats(contents.size, weight, MAX_CACHE_WEIGHT.toLong())

    @Synchronized
    fun clear() {
        contents.clear()
        weight = 0
    }

    companion object {
        const val MAX_SNAPSHOT_BYTES = 1024 * 1024
        private const val MAX_CACHE_WEIGHT = 16 * 1024 * 1024

        fun read(file: File): FileState {
            val path = file.toPath()
            return try {
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!attrs.isRegularFile || attrs.size() > MAX_SNAPSHOT_BYTES) return FileState.Unknown
                Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                    readUtf8(input)?.takeUnless { '\u0000' in it }?.let(FileState::Text) ?: FileState.Unknown
                }
            } catch (_: NoSuchFileException) {
                FileState.Absent
            } catch (_: IOException) {
                FileState.Unknown
            } catch (_: SecurityException) {
                FileState.Unknown
            }
        }

        // Git's -z listings contain NUL delimiters, so check for binary content at the caller.
        fun readUtf8(input: InputStream): String? = decode(input.readNBytes(MAX_SNAPSHOT_BYTES + 1))

        fun decode(bytes: ByteArray): String? {
            if (bytes.size > MAX_SNAPSHOT_BYTES) return null
            return try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) {
                null
            }
        }

        fun validText(text: String): Boolean = text.length <= MAX_SNAPSHOT_BYTES &&
            '\u0000' !in text && text.toByteArray().size <= MAX_SNAPSHOT_BYTES
    }
}
