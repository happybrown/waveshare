package com.waveshare.app.viewer

import com.waveshare.app.util.ArchiveFormats
import com.waveshare.app.util.ArchiveKind
import java.util.Locale

/**
 * Pure routing rules for the built-in viewers. No Android types so it runs on the JVM in unit tests.
 */
object ViewerKind {

    enum class Kind { IMAGE, TEXT, PDF, EPUB, OFFICE, HEX, FONT, APK, VIDEO, AUDIO, NONE }

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "svg")
    private val TEXT_EXTS = setOf(
        "txt", "md", "csv", "tsv", "log", "json", "xml", "srt", "ini", "yml", "yaml",
        "conf", "cfg", "properties", "html", "htm", "css", "js", "ts", "java", "kt",
        "py", "sh", "c", "cpp", "h", "go", "rs", "sql", "bat", "gradle"
    )
    private val OFFICE_EXTS = setOf("docx", "xlsx", "pptx")
    private val FONT_EXTS = setOf("ttf", "otf")
    // ".ts" is TypeScript source far more often than MPEG-TS video; video/mp2t MIME still routes to VIDEO.
    private val VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v")
    private val AUDIO_EXTS = setOf("mp3", "wav", "flac", "ogg", "m4a", "aac", "opus")
    private val NONE_EXTS = setOf("hwp", "hwpx", "rar", "7z", "tar", "gz", "tgz", "zip", "jar")

    private val HANDLED_KINDS = setOf(
        Kind.IMAGE, Kind.TEXT, Kind.HEX, Kind.PDF, Kind.EPUB, Kind.OFFICE,
        Kind.VIDEO, Kind.AUDIO, Kind.FONT, Kind.APK
    )

    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) name.substring(dot + 1).lowercase(Locale.ROOT) else ""
    }

    /**
     * Extension for a MIME type, used when a file handed over by another app
     * (VIEW intent) has no usable name/extension. Only types the built-in
     * viewers actually handle are listed; anything else returns "".
     */
    fun extensionForMime(mime: String?): String {
        val m = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return MIME_EXTENSIONS[m] ?: when {
            m.startsWith("image/") -> m.removePrefix("image/").substringBefore('+')
            m.startsWith("video/") -> m.removePrefix("video/").substringBefore('+')
            m.startsWith("audio/") -> m.removePrefix("audio/").substringBefore('+')
            m == "text/plain" -> "txt"
            m.startsWith("text/") -> m.removePrefix("text/").substringBefore('+')
            else -> ""
        }.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() } }.orEmpty()
    }

    private val MIME_EXTENSIONS = mapOf(
        "application/pdf" to "pdf",
        "application/epub+zip" to "epub",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "application/x-zip-compressed" to "zip",
        "application/x-tar" to "tar",
        "application/gzip" to "gz",
        "application/x-gzip" to "gz",
        "application/json" to "json",
        "application/xml" to "xml",
        "font/ttf" to "ttf",
        "font/otf" to "otf",
        "application/x-font-ttf" to "ttf",
        "application/x-font-otf" to "otf",
        "application/font-sfnt" to "ttf",
        "image/jpeg" to "jpg",
        "image/svg+xml" to "svg",
        "video/mp2t" to "ts",
        "video/x-matroska" to "mkv",
        "audio/mpeg" to "mp3",
        "audio/x-wav" to "wav",
        "audio/mp4" to "m4a"
    )

    /**
     * Display name for a file received from another app: the provider's
     * DISPLAY_NAME first, then the URI's last path segment, with the
     * extension filled in from the MIME type when the name has none.
     * Path separators and control/bidi characters are stripped because the
     * name is peer-controlled text that ends up in titles and cache files.
     */
    fun resolveDisplayName(displayName: String?, lastPathSegment: String?, mime: String?): String {
        val raw = listOf(displayName, lastPathSegment)
            .firstOrNull { !it.isNullOrBlank() }
            .orEmpty()
        val cleaned = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(
                Regex("[\\x00-\\x1F\\x7F\\u00AD\\u061C\\u180E\\u200B-\\u200F\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]"),
                ""
            )
            .trim()
            .trimStart('.', ' ')
            .take(180)
        val ext = extensionForMime(mime)
        return when {
            cleaned.isEmpty() -> if (ext.isEmpty()) "file" else "file.$ext"
            extensionOf(cleaned).isEmpty() && ext.isNotEmpty() -> "$cleaned.$ext"
            else -> cleaned
        }
    }

    /**
     * True when the file association entry should route to the file manager's
     * archive browser instead of a viewer. APK/EPUB/Office files are ZIP
     * containers too, but their dedicated viewers win.
     */
    fun isArchiveAssociation(name: String, mime: String?): Boolean {
        val kind = kindOf(name, mime)
        if (kind == Kind.APK || kind == Kind.EPUB || kind == Kind.OFFICE) return false
        val m = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (m in ARCHIVE_MIMES) return true
        return ArchiveFormats.kindOf(name) != ArchiveKind.NONE
    }

    private val ARCHIVE_MIMES = setOf(
        "application/zip", "application/x-zip-compressed", "application/x-tar",
        "application/gzip", "application/x-gzip", "application/java-archive"
    )

    fun kindOf(name: String, mime: String?): Kind {
        val m = mime?.lowercase(Locale.ROOT).orEmpty()
        val ext = extensionOf(name)
        return when {
            m.startsWith("image/") -> Kind.IMAGE
            m.startsWith("video/") -> Kind.VIDEO
            m.startsWith("audio/") -> Kind.AUDIO
            m == "application/pdf" -> Kind.PDF
            m == "application/epub+zip" -> Kind.EPUB
            m.startsWith("text/") -> Kind.TEXT
            ext in IMAGE_EXTS -> Kind.IMAGE
            ext in VIDEO_EXTS -> Kind.VIDEO
            ext in AUDIO_EXTS -> Kind.AUDIO
            ext == "pdf" -> Kind.PDF
            ext == "epub" -> Kind.EPUB
            ext in OFFICE_EXTS -> Kind.OFFICE
            ext in FONT_EXTS -> Kind.FONT
            ext == "apk" -> Kind.APK
            ext in TEXT_EXTS -> Kind.TEXT
            ext in NONE_EXTS -> Kind.NONE
            else -> Kind.HEX
        }
    }

    /** True when a built-in viewer handles files of this kind. */
    fun hasViewer(name: String, mime: String?): Boolean = kindOf(name, mime) in HANDLED_KINDS

    /**
     * True when the built-in viewers can open this entry. Entries listed from an archive can
     * only be read out of ZIP-based archives (ZIP/JAR/APK); tar/tar.gz/gz entries keep the
     * file manager's existing path.
     */
    fun canViewArchiveEntry(name: String, mime: String?, zipEntry: String?, archiveName: String?): Boolean {
        if (!hasViewer(name, mime)) return false
        if (zipEntry == null) return true
        return ArchiveFormats.kindOf(archiveName.orEmpty()) == ArchiveKind.ZIP
    }
}
