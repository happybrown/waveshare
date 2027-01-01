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
