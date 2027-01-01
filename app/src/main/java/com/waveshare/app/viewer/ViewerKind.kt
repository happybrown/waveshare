package com.waveshare.app.viewer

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
    private val VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "ts", "m4v")
    private val AUDIO_EXTS = setOf("mp3", "wav", "flac", "ogg", "m4a", "aac", "opus")
    private val NONE_EXTS = setOf("hwp", "hwpx", "rar", "7z", "tar", "gz", "tgz", "zip", "jar")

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
}
