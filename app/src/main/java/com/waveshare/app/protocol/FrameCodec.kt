package com.waveshare.app.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Locale
import java.util.zip.CRC32

/**
 * Framed binary wire protocol:
 * [MAGIC 2B][VERSION 1B][TYPE 1B][SEQ 8B][LENGTH 4B][CRC32 4B][PAYLOAD N B]
 */
object FrameCodec {
    private const val MAGIC: Short = 0x5753 // "WS"
    const val VERSION: Byte = 0x02

    const val TYPE_HELLO: Byte = 0x01
    const val TYPE_PAIR_REQ: Byte = 0x02
    const val TYPE_PAIR_ACCEPT: Byte = 0x03
    const val TYPE_PAIR_REJECT: Byte = 0x04
    const val TYPE_FILE_META: Byte = 0x10
    const val TYPE_FILE_READY: Byte = 0x11
    const val TYPE_FILE_CHUNK: Byte = 0x12
    const val TYPE_FILE_ACK: Byte = 0x13
    const val TYPE_TEXT_SHARE: Byte = 0x20
    const val TYPE_SESSION_DONE: Byte = 0x30
    const val TYPE_PING: Byte = 0x7E
    const val TYPE_ERROR: Byte = 0x7F

    private const val MAX_FRAME_BYTES = 2 * 1024 * 1024 // 2 MB hard safety cap

    private val DANGEROUS_EXTENSIONS = setOf(
        "apk", "apks", "xapk", "sh", "bat", "cmd", "exe", "msi", "js", "jar", "dex"
    )

    data class WireFrame(
        val type: Byte,
        val seq: Long,
        val payload: ByteArray
    )

    fun writeFrame(out: DataOutputStream, type: Byte, seq: Long, payload: ByteArray) {
        require(payload.size <= MAX_FRAME_BYTES) { "Frame payload too large: ${payload.size}" }
        val crc = headerCrc(type, seq, payload)
        out.writeShort(MAGIC.toInt())
        out.writeByte(VERSION.toInt())
        out.writeByte(type.toInt())
        out.writeLong(seq)
        out.writeInt(payload.size)
        out.writeInt(crc)
        out.write(payload)
        out.flush()
    }

    fun readFrame(input: DataInputStream): WireFrame {
        val magic = input.readShort()
        require(magic == MAGIC) { "Invalid frame magic: 0x${magic.toString(16)}" }
        val version = input.readByte()
        require(version == VERSION) { "Unsupported protocol version: $version" }
        val type = input.readByte()
        val seq = input.readLong()
        val len = input.readInt()
        require(len in 0..MAX_FRAME_BYTES) { "Invalid frame length: $len" }
        val expectedCrc = input.readInt()
        val payload = ByteArray(len)
        input.readFully(payload)
        val actualCrc = headerCrc(type, seq, payload)
        require(actualCrc == expectedCrc) { "CRC32 mismatch on seq=$seq" }
        return WireFrame(type = type, seq = seq, payload = payload)
    }

    /** CRC covers the header too, so type/seq/length tampering is caught pre-decryption. */
    private fun headerCrc(type: Byte, seq: Long, payload: ByteArray): Int {
        val crc = CRC32()
        crc.update(MAGIC.toInt() ushr 8); crc.update(MAGIC.toInt())
        crc.update(VERSION.toInt()); crc.update(type.toInt())
        for (shift in 56 downTo 0 step 8) crc.update((seq ushr shift).toInt())
        for (shift in 24 downTo 0 step 8) crc.update(payload.size ushr shift)
        crc.update(payload)
        return crc.value.toInt()
    }

    /**
     * Cap on a sanitized name in UTF-8 bytes. Filesystems limit one name to 255 bytes, and
     * the receiver wraps the name further (`.<name>.<sha-tag>.part.meta`, `name (999).ext`
     * on collision), so the name itself stays well under the limit. Counting characters
     * instead would let a 180-character Korean name reach 540 bytes and fail to save.
     */
    internal const val MAX_NAME_BYTES = 200

    /**
     * Prevents path traversal (../, absolute paths, control chars) on incoming filenames.
     * Also strips bidi/format controls that can disguise the real extension, drops trailing
     * dots/spaces (some filesystems and SAF providers mangle them), and truncates by UTF-8
     * bytes -- never splitting a multi-byte character -- keeping a short extension.
     */
    fun sanitizeFileName(rawName: String): String {
        val base = rawName
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(
                Regex(
                    "[\\x00-\\x1F\\x7F\\u00AD\\u061C\\u180E\\u200B-\\u200F" +
                        "\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]"
                ),
                ""
            )
            .replace(Regex("[:*?\"<>|]"), "_")
            .trim()
        val cleaned = base.trimStart('.', ' ').trimEnd('.', ' ')
        if (cleaned.isEmpty()) {
            return "file_${System.currentTimeMillis()}"
        }
        if (cleaned.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return cleaned
        val dot = cleaned.lastIndexOf('.')
        val ext = if (dot > 0) {
            cleaned.substring(dot).takeIf {
                it.length > 1 && it.toByteArray(Charsets.UTF_8).size <= 16
            } ?: ""
        } else ""
        val stem = if (ext.isEmpty()) cleaned else cleaned.substring(0, dot)
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        return truncateUtf8(stem, MAX_NAME_BYTES - extBytes).trimEnd('.', ' ') + ext
    }

    /** [value] cut to at most [maxBytes] UTF-8 bytes, never splitting a code point. */
    internal fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val cpBytes = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (used + cpBytes > maxBytes) break
            out.appendCodePoint(cp)
            used += cpBytes
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    fun isPotentiallyDangerousFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in DANGEROUS_EXTENSIONS
    }
}
