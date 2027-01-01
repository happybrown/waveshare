package com.waveshare.app.viewer

import com.waveshare.app.util.TextPreviewDecoder
import java.nio.charset.Charset
import java.util.Locale

/**
 * Text viewer rules: size caps, encoding choice, page slicing and line numbers.
 * Pure Kotlin so everything runs in JVM unit tests.
 */
object TextChunker {

    const val MAX_BYTES = 2 * 1024 * 1024
    const val PAGE_CHARS = 20_000

    val CHARSETS = listOf("UTF-8", "CP949", "EUC-KR", "UTF-16LE", "UTF-16BE", "Shift_JIS", "ISO-8859-1")

    data class Decoded(val text: String, val encoding: String, val truncated: Boolean)

    data class Stats(val chars: Int, val words: Int, val lines: Int)

    /** Decodes [bytes] with [charset], or auto-detects when null. */
    fun decodeWith(bytes: ByteArray, charset: String?, truncated: Boolean): Decoded {
        if (charset != null && Charset.isSupported(charset)) {
            val text = String(bytes, Charset.forName(charset)).removePrefix("\uFEFF")
            return Decoded(text, charset, truncated)
        }
        val d = TextPreviewDecoder.decode(bytes, truncated)
        return Decoded(d.text, d.encoding, d.truncated)
    }

    fun pageCount(length: Int, pageChars: Int = PAGE_CHARS): Int =
        if (length <= 0) 1 else (length + pageChars - 1) / pageChars

    fun page(text: String, index: Int, pageChars: Int = PAGE_CHARS): String {
        if (text.isEmpty()) return ""
        val count = pageCount(text.length, pageChars)
        val i = index.coerceIn(0, count - 1)
        val start = i * pageChars
        val end = minOf(text.length, start + pageChars)
        return text.substring(start, end)
    }

    fun lineNumbers(text: String, startLine: Int = 1): String {
        val sb = StringBuilder(text.length + text.length / 6)
        var line = startLine
        text.split('\n').forEachIndexed { i, l ->
            if (i > 0) sb.append('\n')
            sb.append(String.format(Locale.US, "%5d  %s", line++, l))
        }
        return sb.toString()
    }

    fun stats(text: String): Stats = Stats(
        chars = text.length,
        words = text.split(Regex("\\s+")).count { it.isNotBlank() },
        lines = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1
    )

    /** Returns page index that contains character [pos]. */
    fun pageOf(pos: Int, pageChars: Int = PAGE_CHARS): Int =
        if (pos <= 0) 0 else pos / pageChars
}
