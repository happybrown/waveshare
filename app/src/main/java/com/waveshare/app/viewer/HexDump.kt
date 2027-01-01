package com.waveshare.app.viewer

import java.util.Locale

/**
 * Hex viewer rules: 16-byte rows, offset formatting, byte search. Pure Kotlin.
 */
object HexDump {

    const val ROW_BYTES = 16
    private const val HEX = "0123456789ABCDEF"

    data class Row(val offset: Long, val hex: String, val ascii: String)

    fun row(offset: Long, data: ByteArray, start: Int, count: Int, group: Int = 1): Row {
        val g = group.coerceAtLeast(1)
        val sb = StringBuilder(ROW_BYTES * 4)
        val asc = StringBuilder(ROW_BYTES)
        for (i in 0 until ROW_BYTES) {
            if (i < count) {
                val b = data[start + i].toInt() and 0xFF
                sb.append(HEX[b shr 4]).append(HEX[b and 0xF])
                asc.append(if (b in 32..126) b.toChar() else '.')
            } else {
                sb.append("  ")
                asc.append(' ')
            }
            if (i < ROW_BYTES - 1 && (i + 1) % g == 0) {
                sb.append(if (g > 1) "  " else " ")
            }
        }
        return Row(offset, sb.toString().trimEnd(), asc.toString().trimEnd())
    }

    fun offsetLabel(offset: Long): String = String.format(Locale.US, "%08X", offset)

    /** Parses a search pattern: hex bytes ("89 50 4E 47" or "89504E47"), or plain text when not hex. */
    fun parsePattern(input: String, asHex: Boolean): ByteArray? {
        if (!asHex) return input.toByteArray(Charsets.UTF_8).takeIf { it.isNotEmpty() }
        val clean = input.replace(" ", "").replace("0x", "", ignoreCase = true)
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun find(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val last = haystack.size - needle.size
        var i = from.coerceAtLeast(0)
        outer@ while (i <= last) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    i++
                    continue@outer
                }
            }
            return i
        }
        return -1
    }
}
