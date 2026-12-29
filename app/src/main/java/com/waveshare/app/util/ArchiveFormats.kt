package com.waveshare.app.util

import java.io.InputStream

/** One item inside an archive. Sizes are -1 when the format does not report them. */
data class ArchiveItemInfo(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val compressedSize: Long = -1L,
    val modified: Long = 0L
)

enum class ArchiveKind { ZIP, TAR, TAR_GZ, GZ, NONE }

enum class CompressLevel(val deflateLevel: Int) {
    FAST(1), NORMAL(6), MAX(9)
}

object ArchiveFormats {

    fun kindOf(name: String): ArchiveKind {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveKind.TAR_GZ
            lower.endsWith(".tar") -> ArchiveKind.TAR
            lower.endsWith(".gz") -> ArchiveKind.GZ
            FileNames.extensionOf(lower) in setOf("zip", "jar", "apk") -> ArchiveKind.ZIP
            else -> ArchiveKind.NONE
        }
    }

    /** Inner file name for a single-file .gz (photo.jpg.gz -> photo.jpg). */
    fun gzipInnerName(name: String): String =
        name.removeSuffix(".gz").removeSuffix(".GZ").ifEmpty { "file" }

    /** Percent of space saved by compression, or null when sizes are unknown. */
    fun savedPercent(size: Long, compressedSize: Long): Int? {
        if (size <= 0L || compressedSize < 0L) return null
        val saved = (size - compressedSize).coerceAtLeast(0L)
        return ((saved * 100) / size).toInt()
    }

    /** True when [path] is one of [selected] or lives under a selected folder. */
    fun matchesSelection(path: String, selected: Set<String>): Boolean =
        selected.any { sel ->
            val folder = sel.trimEnd('/')
            path == sel || path == folder || path.startsWith("$folder/")
        }

    /**
     * Path an item gets on disk when extracted. A single selected file lands
     * by its leaf name; folders and multi-selections keep their structure.
     */
    fun extractRelativePath(path: String, selected: Set<String>?): String {
        if (selected != null && selected.size == 1) {
            val only = selected.first()
            if (only == path && !path.endsWith("/")) return path.substringAfterLast('/')
        }
        return path.trimEnd('/')
    }
}

/** Folder-tree view over a flat archive listing. */
object ArchiveTree {

    data class Node(
        val path: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
        val compressedSize: Long,
        val modified: Long,
        val childCount: Int
    )

    /**
     * Direct children of [prefix] ("" = archive root, otherwise "a/b/"),
     * synthesizing folders that have no explicit entry. Folder sizes are
     * aggregated from everything beneath them. When [query] is non-blank,
     * returns every item whose name or path matches, flattened.
     */
    fun children(
        items: List<ArchiveItemInfo>,
        prefix: String,
        query: String = ""
    ): List<Node> {
        val safe = items.filter { FileNames.safeZipEntrySegments(it.path) != null }
        if (query.isNotBlank()) {
            return safe
                .filter {
                    it.path.substringAfterLast('/').contains(query, ignoreCase = true) ||
                        it.path.contains(query, ignoreCase = true)
                }
                .map { item ->
                    Node(
                        path = item.path.trimEnd('/'),
                        name = item.path.trimEnd('/').substringAfterLast('/'),
                        isDirectory = item.isDirectory,
                        size = item.size,
                        compressedSize = item.compressedSize,
                        modified = item.modified,
                        childCount = if (item.isDirectory) {
                            safe.count {
                                it.path.startsWith(item.path.trimEnd('/') + "/") &&
                                    it.path.trimEnd('/') != item.path.trimEnd('/')
                            }
                        } else 0
                    )
                }
        }
        val folders = LinkedHashMap<String, MutableList<ArchiveItemInfo>>()
        val files = mutableListOf<ArchiveItemInfo>()
        for (item in safe) {
            val path = item.path.trimEnd('/')
            if (!path.startsWith(prefix)) continue
            val rest = path.removePrefix(prefix)
            if (rest.isEmpty()) continue
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                folders.getOrPut(rest.substring(0, slash)) { mutableListOf() } += item
            } else if (item.isDirectory) {
                folders.getOrPut(rest) { mutableListOf() }
            } else {
                files += item
            }
        }
        val folderNodes = folders.map { (name, under) ->
            Node(
                path = prefix + name,
                name = name,
                isDirectory = true,
                size = under.filter { !it.isDirectory && it.size > 0 }.sumOf { it.size },
                compressedSize = under
                    .filter { !it.isDirectory && it.compressedSize > 0 }
                    .sumOf { it.compressedSize }
                    .takeIf { it > 0 } ?: -1L,
                modified = under.maxOfOrNull { it.modified } ?: 0L,
                childCount = under.count { it.path.trimEnd('/') != prefix + name }
            )
        }
        val fileNodes = files.map { item ->
            Node(
                path = item.path.trimEnd('/'),
                name = item.path.trimEnd('/').substringAfterLast('/'),
                isDirectory = false,
                size = item.size,
                compressedSize = item.compressedSize,
                modified = item.modified,
                childCount = 0
            )
        }
        return folderNodes + fileNodes
    }
}

/**
 * Minimal streaming ustar reader (pure Kotlin, no library): regular files
 * and directories, GNU long names ('L') and pax path records ('x').
 * Call [next] to advance; [read] drains the current entry's data.
 */
class TarReader(private val input: InputStream) {

    private var remaining: Long = 0
    private var pendingLongName: String? = null
    private var finished = false

    fun next(): ArchiveItemInfo? {
        if (finished) return null
        skipRemaining()
        while (true) {
            val header = ByteArray(BLOCK)
            if (!readFully(header)) {
                finished = true
                return null
            }
            if (header.all { it == 0.toByte() }) {
                finished = true
                return null
            }
            val size = parseNumber(header, 124, 12)
            val modifiedSec = parseNumber(header, 136, 12)
            val type = header[156].toInt().toChar()
            remaining = size
            entrySize = size
            when (type) {
                'L' -> {
                    pendingLongName = readEntryText(size)
                    continue
                }
                'x', 'g' -> {
                    val text = readEntryText(size)
                    parsePaxPath(text)?.let { pendingLongName = it }
                    continue
                }
            }
            val rawName = pendingLongName ?: run {
                val name = cString(header, 0, 100)
                val prefix = cString(header, 345, 155)
                if (prefix.isNotEmpty()) "$prefix/$name" else name
            }
            pendingLongName = null
            val isDir = type == '5' || rawName.endsWith("/")
            return ArchiveItemInfo(
                path = rawName,
                isDirectory = isDir,
                size = if (isDir) 0L else size,
                compressedSize = -1L,
                modified = if (modifiedSec > 0) modifiedSec * 1000 else 0L
            )
        }
    }

    /** Reads current entry data; returns -1 at end of entry. */
    fun read(buffer: ByteArray): Int {
        if (remaining <= 0) return -1
        val want = minOf(buffer.size.toLong(), remaining).toInt()
        val read = input.read(buffer, 0, want)
        if (read < 0) {
            remaining = 0
            return -1
        }
        remaining -= read
        if (remaining == 0L) skipPadding()
        return read
    }

    private fun readEntryText(size: Long): String {
        val bytes = ByteArray(size.coerceIn(0, 1_000_000).toInt())
        var offset = 0
        while (offset < bytes.size && remaining > 0) {
            val want = minOf(bytes.size - offset, remaining.toInt())
            val read = input.read(bytes, offset, want)
            if (read < 0) {
                remaining = 0
                break
            }
            offset += read
            remaining -= read
        }
        if (remaining == 0L) skipPadding()
        return String(bytes, 0, offset, Charsets.UTF_8).trimEnd('\u0000', '\n')
    }

    private fun parsePaxPath(text: String): String? {
        // Records look like "30 path=some/name\n"
        for (record in text.split('\n')) {
            val eq = record.indexOf('=')
            if (eq > 0 && record.substring(0, eq).trim().endsWith("path")) {
                return record.substring(eq + 1)
            }
        }
        return null
    }

    private fun skipRemaining() {
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            if (read(buffer) < 0) break
        }
    }

    private fun skipPadding() {
        // Entry data is padded to a 512-byte boundary.
        val pad = ((BLOCK - (entrySize % BLOCK)) % BLOCK).toInt()
        var left = pad
        val buffer = ByteArray(BLOCK)
        while (left > 0) {
            val read = input.read(buffer, 0, left)
            if (read < 0) break
            left -= read
        }
    }

    private var entrySize: Long = 0

    private fun readFully(buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) return offset > 0 && buffer.all { it == 0.toByte() }
            offset += read
        }
        return true
    }

    private fun cString(bytes: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && bytes[end] != 0.toByte()) end++
        return String(bytes, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun parseNumber(bytes: ByteArray, offset: Int, length: Int): Long {
        // GNU base-256 encoding sets the high bit of the first byte.
        if (bytes[offset].toInt() and 0x80 != 0) {
            var value = (bytes[offset].toInt() and 0x7f).toLong()
            for (i in offset + 1 until offset + length) {
                value = (value shl 8) or (bytes[i].toInt() and 0xff).toLong()
            }
            return value
        }
        val text = cString(bytes, offset, length).trim()
        return text.toLongOrNull(8) ?: 0L
    }

    companion object {
        private const val BLOCK = 512
    }
}
