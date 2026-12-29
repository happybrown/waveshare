package com.waveshare.app.util

import java.util.Locale

/** Pure file-manager logic: name collision, zip-slip defense, sorting, sizes. */
object FileNames {

    /**
     * Returns [desired] if free, otherwise "name (1).ext", "name (2).ext", ...
     * Comparison is case-insensitive, matching common SAF providers.
     */
    fun uniqueName(existing: Collection<String>, desired: String): String {
        val taken = existing.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        if (desired.lowercase(Locale.ROOT) !in taken) return desired
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "$base ($i)$ext"
            if (candidate.lowercase(Locale.ROOT) !in taken) return candidate
            i++
        }
    }

    /**
     * Splits a ZIP entry name into safe path segments, or null when the entry
     * would escape the destination (zip-slip): absolute paths, drive letters,
     * ".." segments, backslashes and NUL are all rejected.
     */
    fun safeZipEntrySegments(entryName: String): List<String>? {
        if (entryName.isEmpty() || entryName.contains('\u0000')) return null
        val normalized = entryName.replace('\\', '/')
        if (normalized.startsWith("/")) return null
        if (normalized.length >= 2 && normalized[1] == ':') return null
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return null
        if (segments.any { it == ".." }) return null
        return segments
    }

    /** Strips characters that are unsafe in a new file/folder name. */
    fun sanitizeNewName(raw: String): String =
        raw.trim().replace(Regex("[/\\\\:*?\"<>|\\u0000-\\u001F]"), "_").take(180)

    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "-"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(Locale.US, "%.1f %s", value, units[unit])
    }
}

enum class FileSort { NAME, SIZE, DATE }

data class FileEntryInfo(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long
)

/** Folders always first; then the chosen key. Name sort is case-insensitive. */
fun sortFileEntries(entries: List<FileEntryInfo>, sort: FileSort): List<FileEntryInfo> {
    val byName = compareBy<FileEntryInfo> { it.name.lowercase(Locale.ROOT) }
    val comparator = when (sort) {
        FileSort.NAME -> byName
        FileSort.SIZE -> compareByDescending<FileEntryInfo> { it.size }.then(byName)
        FileSort.DATE -> compareByDescending<FileEntryInfo> { it.lastModified }.then(byName)
    }
    return entries.sortedWith(compareByDescending<FileEntryInfo> { it.isDirectory }.then(comparator))
}
