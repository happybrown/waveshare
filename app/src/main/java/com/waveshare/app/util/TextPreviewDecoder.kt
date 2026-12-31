package com.waveshare.app.util

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Reads the head of a text file for the in-app preview and decodes it without assuming the
 * encoding is UTF-8.
 *
 * - UTF-8 is tried first with strict error reporting. When the bytes are not valid UTF-8
 *   (Windows/legacy Korean `.txt` files are usually CP949/EUC-KR) the same bytes are decoded
 *   as CP949, then EUC-KR.
 * - A multibyte character cut in half by the 64 KB boundary does not make a UTF-8 file look
 *   like CP949: up to three trailing bytes are dropped before retrying strict UTF-8.
 * - [Head.truncated] tells the caller the file continues past the preview window.
 *
 * Pure Kotlin (no Android types) so every rule can be unit-tested on the JVM.
 */
object TextPreviewDecoder {

    const val PREVIEW_LIMIT_BYTES = 64 * 1024

    /** Charsets tried after strict UTF-8 fails, in order. */
    val FALLBACK_CHARSETS: List<String> = listOf("CP949", "EUC-KR")

    data class Head(val bytes: ByteArray, val truncated: Boolean)

    data class Decoded(val text: String, val encoding: String, val truncated: Boolean)

    /** Reads at most [limit] bytes; [Head.truncated] is true when the stream had more. */
    fun readHead(input: InputStream, limit: Int = PREVIEW_LIMIT_BYTES): Head {
        require(limit > 0) { "limit must be positive" }
        val buffer = ByteArray(limit + 1)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        val truncated = total > limit
        val kept = if (truncated) limit else total
        return Head(buffer.copyOf(kept), truncated)
    }

    /** Decodes [bytes] as UTF-8 when valid, otherwise CP949 / EUC-KR. */
    fun decode(bytes: ByteArray, truncated: Boolean = false): Decoded {
        decodeUtf8(bytes, truncated)?.let { return Decoded(it, "UTF-8", truncated) }
        for (name in FALLBACK_CHARSETS) {
            if (!Charset.isSupported(name)) continue
            val charset = Charset.forName(name)
            return Decoded(decodeLenient(bytes, charset, truncated), name, truncated)
        }
        return Decoded(String(bytes, 0, bytes.size, Charsets.UTF_8), "UTF-8", truncated)
    }

    private fun decodeUtf8(bytes: ByteArray, truncated: Boolean): String? {
        // A 64 KB cut can land inside a 2-4 byte UTF-8 sequence: drop up to 3 trailing bytes.
        val maxTrim = if (truncated) 3 else 0
        for (trim in 0..maxTrim) {
            val end = bytes.size - trim
            if (end < 0) break
            val text = decodeStrict(bytes, end, Charsets.UTF_8)
            if (text != null) return text.removePrefix("\uFEFF")
        }
        return null
    }

    private fun decodeStrict(bytes: ByteArray, length: Int, charset: Charset): String? {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString() }.getOrNull()
    }

    private fun decodeLenient(bytes: ByteArray, charset: Charset, truncated: Boolean): String {
        // CP949/EUC-KR use 1-2 byte sequences: a split double-byte at the boundary would end
        // in U+FFFD, so drop one trailing byte when that happens.
        val maxTrim = if (truncated) 1 else 0
        for (trim in 0..maxTrim) {
            val end = bytes.size - trim
            if (end < 0) break
            val text = String(bytes, 0, end, charset)
            if (!truncated || text.isEmpty() || text.last() != '\uFFFD') {
                return text.removePrefix("\uFEFF")
            }
        }
        return String(bytes, 0, bytes.size, charset).removePrefix("\uFEFF")
    }
}
