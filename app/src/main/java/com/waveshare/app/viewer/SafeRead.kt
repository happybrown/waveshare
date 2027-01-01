package com.waveshare.app.viewer

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset

/**
 * Byte and character limits that keep untrusted archives (zip bombs) and oversized documents
 * from exhausting memory. Pure Kotlin so the limits are covered by JVM unit tests.
 */
object SafeRead {

    /** Per-entry cap for XML/HTML/SVG text read from an archive (4 MB). */
    const val MAX_ENTRY_BYTES = 4 * 1024 * 1024

    /** Cumulative cap over all entries read from one EPUB/Office archive (24 MB). */
    const val MAX_TOTAL_BYTES = 24L * 1024 * 1024

    /** Cap on the extracted readable text kept in memory per document (2M chars). */
    const val MAX_TEXT_CHARS = 2_000_000

    const val TRUNCATION_NOTICE = "\n\n… 파일이 커서 일부만 표시합니다."

    data class TextResult(val text: String, val bytes: Int, val truncated: Boolean)

    /**
     * Reads at most [maxBytes] bytes from [input] and decodes them with [charset].
     * [TextResult.truncated] is true when the stream still had more bytes after the cap,
     * so callers can either fail safely (XML parsers) or show what fits (plain text).
     */
    fun readTextLimited(
        input: InputStream,
        maxBytes: Int,
        charset: Charset = Charsets.UTF_8
    ): TextResult {
        require(maxBytes >= 0) { "maxBytes must be >= 0" }
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val allowed = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, allowed)
            if (n < 0) break
            if (n == 0) continue
            out.write(buf, 0, n)
            total += n
        }
        var truncated = false
        if (total >= maxBytes) {
            // Probe one more byte to tell "exactly at the limit" from "more data follows".
            if (input.read() >= 0) truncated = true
        }
        return TextResult(String(out.toByteArray(), charset), total, truncated)
    }

    /**
     * Reads at most [maxBytes] raw bytes from [input]. Returns null when the stream holds
     * more than [maxBytes] (an oversized entry is rejected outright instead of returning a
     * truncated, unusable fragment).
     */
    fun readBytesLimited(input: InputStream, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val allowed = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, allowed)
            if (n < 0) break
            if (n == 0) continue
            out.write(buf, 0, n)
            total += n
        }
        if (total >= maxBytes && input.read() >= 0) return null
        return out.toByteArray()
    }

    /** Running byte budget shared across the entries of one archive. */
    class ByteBudget(private val maxBytes: Long) {
        var used: Long = 0L
            private set

        val remaining: Long get() = (maxBytes - used).coerceAtLeast(0L)

        fun canConsume(bytes: Long): Boolean = bytes >= 0 && used + bytes <= maxBytes

        fun consume(bytes: Long) {
            used += bytes
        }
    }

    /** Cuts [text] at [maxChars], appending [notice] when anything was dropped. */
    fun capText(text: String, maxChars: Int, notice: String = TRUNCATION_NOTICE): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 0) return notice.trim()
        return text.substring(0, maxChars).trimEnd() + notice
    }
}
