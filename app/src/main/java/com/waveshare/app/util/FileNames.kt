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

    /** Lowercase extension without dot, or "" when none / dotfile. */
    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) name.substring(dot + 1).lowercase(Locale.ROOT) else ""
    }

    fun baseNameOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    fun isHiddenName(name: String): Boolean = name.startsWith(".")

    /**
     * Batch-rename pattern expansion. Tokens: {name} original base,
     * {n} 1-based index (zero-padded to [pad] when > 0), {ext} extension
     * without dot. The original extension is appended when the pattern
     * does not mention {ext}.
     */
    fun batchRenameName(pattern: String, original: String, index: Int, pad: Int = 0): String {
        val ext = extensionOf(original)
        val num = if (pad > 0) index.toString().padStart(pad, '0') else index.toString()
        var out = pattern
            .replace("{name}", baseNameOf(original))
            .replace("{n}", num)
            .replace("{ext}", ext)
        out = sanitizeNewName(out)
        if (ext.isNotEmpty() && !pattern.contains("{ext}") &&
            !out.lowercase(Locale.ROOT).endsWith(".$ext")
        ) {
            out = "$out.$ext"
        }
        return out
    }

    /** Category key for a file by mime first, then extension. */
    fun categoryOf(name: String, mime: String?): String {
        val m = mime?.lowercase(Locale.ROOT).orEmpty()
        return when {
            m.startsWith("image/") -> "image"
            m.startsWith("video/") -> "video"
            m.startsWith("audio/") -> "audio"
            m == "application/pdf" || m.startsWith("text/") ||
                m.contains("document") || m.contains("spreadsheet") ||
                m.contains("presentation") -> "document"
            extensionOf(name) in IMAGE_EXTS -> "image"
            extensionOf(name) in VIDEO_EXTS -> "video"
            extensionOf(name) in AUDIO_EXTS -> "audio"
            extensionOf(name) in DOC_EXTS -> "document"
            extensionOf(name) in ARCHIVE_EXTS -> "archive"
            else -> "other"
        }
    }

    fun isArchiveName(name: String): Boolean = extensionOf(name) in ARCHIVE_EXTS

    /** 0..100 used percentage, safe for zero/negative totals. */
    fun usedPercent(used: Long, total: Long): Int =
        if (total <= 0) 0 else ((used.coerceIn(0, total) * 100) / total).toInt()

    /**
     * Date-group bucket key relative to [nowMillis]: today / week / month / older.
     * Pure arithmetic on day boundaries in UTC-free terms is intentionally
     * approximate (24h windows) so it stays unit-testable without calendars.
     */
    fun dateGroupKey(modifiedMillis: Long, nowMillis: Long): String {
        if (modifiedMillis <= 0) return "older"
        val age = nowMillis - modifiedMillis
        return when {
            age < DAY_MS -> "today"
            age < 7 * DAY_MS -> "week"
            age < 30 * DAY_MS -> "month"
            else -> "older"
        }
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "ts")
    private val AUDIO_EXTS = setOf("mp3", "wav", "flac", "ogg", "m4a", "aac", "opus")
    private val DOC_EXTS = setOf(
        "pdf", "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "hwp", "hwpx", "csv", "rtf", "odt", "epub"
    )
    private val ARCHIVE_EXTS = setOf("zip", "jar", "apk", "tar", "gz", "tgz")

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

/**
 * Folders always first; then the chosen key. Name sort is case-insensitive.
 * SIZE/DATE default to descending (largest/newest first); [ascending]
 * flips the primary key direction.
 */
fun sortFileEntries(
    entries: List<FileEntryInfo>,
    sort: FileSort,
    ascending: Boolean = sort == FileSort.NAME
): List<FileEntryInfo> {
    val byName = compareBy<FileEntryInfo> { it.name.lowercase(Locale.ROOT) }
    val comparator = when (sort) {
        FileSort.NAME -> if (ascending) byName else byName.reversed()
        FileSort.SIZE ->
            if (ascending) compareBy<FileEntryInfo> { it.size }.then(byName)
            else compareByDescending<FileEntryInfo> { it.size }.then(byName)
        FileSort.DATE ->
            if (ascending) compareBy<FileEntryInfo> { it.lastModified }.then(byName)
            else compareByDescending<FileEntryInfo> { it.lastModified }.then(byName)
    }
    return entries.sortedWith(compareByDescending<FileEntryInfo> { it.isDirectory }.then(comparator))
}

enum class ConflictPolicy { OVERWRITE, SKIP, RENAME }

/**
 * Resolves a paste/copy target name under [policy].
 * Returns null for SKIP when the name is taken.
 */
fun resolveConflictName(
    existing: Collection<String>,
    desired: String,
    policy: ConflictPolicy
): String? {
    val taken = existing.any { it.equals(desired, ignoreCase = true) }
    if (!taken) return desired
    return when (policy) {
        ConflictPolicy.OVERWRITE -> desired
        ConflictPolicy.SKIP -> null
        ConflictPolicy.RENAME -> FileNames.uniqueName(existing, desired)
    }
}
