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
        val crc = CRC32().apply { update(payload) }.value.toInt()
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
        val actualCrc = CRC32().apply { update(payload) }.value.toInt()
        require(actualCrc == expectedCrc) { "CRC32 mismatch on seq=$seq" }
        return WireFrame(type = type, seq = seq, payload = payload)
    }

    /**
     * Prevents path traversal (../, absolute paths, control chars) on incoming filenames.
     */
    fun sanitizeFileName(rawName: String): String {
        val base = rawName
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(Regex("[\\x00-\\x1F\\x7F]"), "")
            .replace(Regex("[:*?\"<>|]"), "_")
            .trim()
        if (base.isEmpty() || base == "." || base == "..") {
            return "file_${System.currentTimeMillis()}"
        }
        return base.take(180)
    }

    fun isPotentiallyDangerousFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in DANGEROUS_EXTENSIONS
    }
}
